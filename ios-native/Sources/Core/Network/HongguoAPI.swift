// SPDX-License-Identifier: GPL-3.0-only
// Unified Hongguo Short Drama API client ported from ContentRepository.kt / RecommendationFeed.kt / DiscoveryFilters.kt / TimedComments.kt
import Foundation

enum HongguoAPIError: LocalizedError {
    case message(String)
    var errorDescription: String? {
        switch self { case .message(let s): return s }
    }
}

final class HongguoAPI {
    static let shared = HongguoAPI()

    private let siteBase = "https://hongguoduanju.com"
    private let feedHosts = [
        "https://api5-normal-sinfonlinea.fqnovel.com",
        "https://api5-normal-hl.fqnovel.com",
        "https://api5-normal-lf.fqnovel.com",
    ]
    private let playbackHosts = [
        "reading.snssdk.com",
        "api5-normal-sinfonlinea.fqnovel.com",
        "api5-normal-sinfonlineb.fqnovel.com",
    ]

    let session: URLSession
    private let noCookieSession: URLSession
    private let signer = HongguoSigner()
    private let suggestionWebId = UUID().uuidString.lowercased()

    // Feed pagination state per channel
    private var feedSessionId = ""
    private var feedOffset = 0
    private var feedCellFlow: (cellId: String, planId: String, versionTag: String)?
    private var feedSeenIds = Set<String>()

    init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 18
        cfg.timeoutIntervalForResource = 35
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        self.session = URLSession(configuration: cfg)

        let nc = URLSessionConfiguration.ephemeral
        nc.timeoutIntervalForRequest = 18
        nc.timeoutIntervalForResource = 35
        nc.httpShouldSetCookies = false
        nc.httpCookieAcceptPolicy = .never
        self.noCookieSession = URLSession(configuration: nc)
    }

    // MARK: - Recommendation Feed

    func resetFeedCursor() {
        feedSessionId = ""
        feedOffset = 0
        feedCellFlow = nil
        feedSeenIds.removeAll()
    }

    func fetchFeed(channel: FeedChannel, account: AccountCredentials?, reset: Bool) async throws -> (items: [Series], hasMore: Bool) {
        if reset { resetFeedCursor() }

        if channel != .recommend {
            return try await fetchCategoryFeed(channel: channel, account: account)
        }

        let profile = try? await DeviceSessionManager.shared.obtainProfile(session: noCookieSession)
        var lastError: Error = HongguoAPIError.message("推荐暂不可用，请下拉刷新重试")

        for attempt in 0..<3 {
            let host = feedHosts[attempt % feedHosts.count]
            let flow = feedCellFlow
            let signedMode = (profile != nil)
            let reqVer = signedMode ? "74332" : "73532"
            let reqVerName = signedMode ? "7.4.3.32" : "7.3.5.32"
            var params: [(String, String)] = [
                ("aid", "8662"), ("app_name", "novelread"), ("channel", "update_64"),
                ("device_platform", "android"), ("os", "android"), ("ssmix", "a"),
                ("device_type", "25053RT47C"), ("device_brand", "Redmi"), ("language", "zh"),
                ("os_api", "36"), ("os_version", "16"), ("resolution", "1280*2772"),
                ("dpi", "520"), ("ac", "wifi"),
                ("version_code", reqVer), ("version_name", reqVerName),
                ("manifest_version_code", reqVer), ("update_version_code", reqVer),
                ("tab_type", "16"), ("bottom_tab_type", "7"), ("landing_bottom_tab_type", "7"),
                ("offset", String(feedOffset)),
                ("client_req_type", feedOffset == 0 ? "1" : "2"),
                ("_rticket", String(Int64(Date().timeIntervalSince1970 * 1000))),
            ]
            if !feedSessionId.isEmpty { params.append(("session_id", feedSessionId)) }
            let path: String
            if let f = flow {
                path = "/reading/bookapi/bookmall/cell/change/v1/"
                params.append(contentsOf: [
                    ("cell_id", f.cellId), ("plan_id", f.planId), ("version_tag", f.versionTag),
                    ("client_template", "7"), ("change_type", "0"), ("client_req_type", "2"),
                    ("filter_ids", Array(feedSeenIds.prefix(120)).joined(separator: ",")),
                ])
            } else {
                path = "/reading/bookapi/bookmall/tab/v1/"
            }

            var urlStr = "\(host)\(path)?\(HongguoSigner.encode(params))"
            var headers: [String: String] = [
                "User-Agent": "com.dragon.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C)",
                "Accept": "application/json",
                "X-XS-From-Web": "0",
                "Sdk-Version": "2",
            ]
            if let p = profile {
                let merged = VendorConstants.mergeOrdered(p.orderedValues, params + [("pv_player", "74332")])
                let recSigner = DeviceSessionManager.shared.signerForRecommendation(values: merged)
                let signed = recSigner.signPlayback(base: "\(host)\(path)", values: merged)
                urlStr = signed.url
                for (k, v) in signed.headers { headers[k] = v }
                headers["User-Agent"] = "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
                let ck = (account?.cookie.isEmpty == false) ? account!.cookie : p.cookie
                if !ck.isEmpty { headers["Cookie"] = ck }
            } else if let ck = account?.cookie, !ck.isEmpty {
                headers["Cookie"] = ck
            }

            do {
                let root = try await fetchJSON(url: urlStr, headers: headers, body: nil, useCookies: false)
                let code = Self.intVal(root["code"]) ?? -1
                if code != 0 {
                    feedSessionId = ""
                    feedOffset = 0
                    feedCellFlow = nil
                    lastError = HongguoAPIError.message("推荐暂不可用（错误码 \(code)）")
                    continue
                }
                let parsed = parseFeedRoot(root, isCell: flow != nil)
                if !parsed.session.isEmpty { feedSessionId = parsed.session }
                if let cf = parsed.cellFlow, flow == nil {
                    feedCellFlow = cf
                    feedOffset = 0
                } else if let nextOff = parsed.nextOffset {
                    feedOffset = nextOff
                } else {
                    feedOffset += max(1, parsed.items.count)
                }
                let fresh = parsed.items.filter { !feedSeenIds.contains($0.id) }
                for item in parsed.items { feedSeenIds.insert(item.id) }
                if !fresh.isEmpty { return (fresh, true) }
            } catch {
                lastError = error
            }
        }
        // Fallback to category landpage default feed if tab feed returns empty
        if let fallback = try? await fetchDiscovery(selection: [:], cursor: nil), !fallback.items.isEmpty {
            return (fallback.items, fallback.next != nil)
        }
        throw lastError
    }

    private func fetchCategoryFeed(channel: FeedChannel, account: AccountCredentials?) async throws -> (items: [Series], hasMore: Bool) {
        let genre: String
        switch channel {
        case .comic: genre = "comic_series"
        case .ai: genre = "ai_series"
        default: genre = "short_play"
        }
        let cursor = feedOffset > 0 && !feedSessionId.isEmpty ? DiscoveryCursor(offset: feedOffset, session: feedSessionId, page: 2) : nil
        let page = try await fetchDiscovery(selection: ["genre": genre], cursor: cursor)
        if let next = page.next {
            feedOffset = next.offset
            feedSessionId = next.session
        }
        let fresh = page.items.filter { !feedSeenIds.contains($0.id) }
        for item in page.items { feedSeenIds.insert(item.id) }
        return (fresh.isEmpty ? page.items : fresh, page.next != nil)
    }

    private func parseFeedRoot(_ root: [String: Any], isCell: Bool) -> (items: [Series], session: String, cellFlow: (String, String, String)?, nextOffset: Int?) {
        guard let data = root["data"] as? [String: Any] else { return ([], "", nil, nil) }
        var tabs: [[String: Any]] = []
        var nextOffset: Int?
        var session = Self.str(data["session_id"])

        if isCell, let view = data["cell_view"] as? [String: Any] {
            nextOffset = Self.intVal(data["next_offset"])
            let cell = view["cell_data"] != nil ? view : ["cell_data": [view]]
            tabs = [["tab_type": 16, "session_id": session, "cell_data": [cell]]]
        } else if let arr = data["tab_item"] as? [[String: Any]] {
            tabs = arr
        }

        let tab = tabs.first { Self.str($0["tab_type"]) == "16" } ?? tabs.first
        guard let t = tab else { return ([], session, nil, nextOffset) }
        let tabSession = Self.str(t["session_id"])
        if !tabSession.isEmpty { session = tabSession }

        var cellFlow: (String, String, String)?
        if !isCell,
           (t["bottom_unlimited"] as? Bool) == true,
           Self.intVal(t["client_template"]) == 7,
           let cells = t["cell_data"] as? [[String: Any]],
           let firstCell = cells.first {
            let cid = Self.str(firstCell["cell_id_str"]).isEmpty ? Self.str(firstCell["cell_id"]) : Self.str(firstCell["cell_id_str"])
            let pid = Self.str(t["bookstore_id"])
            let vtag = Self.str(t["version_tag"])
            if !cid.isEmpty && !pid.isEmpty { cellFlow = (cid, pid, vtag) }
        }

        var items = [Series]()
        var seen = Set<String>()
        for cell in (t["cell_data"] as? [[String: Any]]) ?? [] {
            for card in (cell["cell_data"] as? [[String: Any]]) ?? [] {
                for rawVideo in (card["video_data"] as? [[String: Any]]) ?? [] {
                    let row = (rawVideo["video_detail"] as? [String: Any]) ?? rawVideo
                    if let s = parseSeriesCard(row), seen.insert(s.id).inserted {
                        items.append(s)
                    }
                }
            }
        }
        return (items, session, cellFlow, nextOffset)
    }

    // MARK: - Discovery (8-Dim Filter + Long Drama)

    func fetchDiscovery(selection: [String: String], cursor: DiscoveryCursor?) async throws -> FilteredDiscoveryPage {
        let allKeys = ["genre", "category_dim_theme", "category_dim_role", "category_dim_epoch", "sort", "gender", "online_time", "creation_status"]
        var selectItems = [String: [String]]()
        for k in allKeys {
            if let v = selection[k], !v.isEmpty { selectItems[k] = [v] } else { selectItems[k] = [] }
        }
        let genreVal = selection["genre"] ?? ""
        let reqScene = (genreVal == "comic_series" || genreVal == "ai_series") ? genreVal : "default"
        let bodyDict: [String: Any] = [
            "offset": cursor?.offset ?? 0,
            "limit": 24,
            "need_selector_panel": cursor == nil,
            "select_items": selectItems,
            "session_id": cursor?.session ?? "",
            "req_type": cursor == nil ? "default" : "only_content",
            "client_req_type": 3,
            "filter_ids": "",
            "req_scene": reqScene,
        ]
        let bodyBytes = [UInt8](try JSONSerialization.data(withJSONObject: bodyDict))
        let values = VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [
            ("version_code", "73532"), ("manifest_version_code", "73532"),
            ("update_version_code", "73532"), ("pv_player", "73532"),
            ("version_name", "7.3.5.32"),
        ])
        let signed = signer.sign(
            base: "https://api5-normal-sinfonlineb.fqnovel.com/reading/distribution/category/landpage/v/",
            values: values,
            body: bodyBytes
        )
        let root = try await fetchJSON(url: signed.url, headers: signed.headers, body: bodyBytes, useCookies: true)
        guard Self.intVal(root["code"]) == 0, let data = root["data"] as? [String: Any] else {
            throw HongguoAPIError.message("分类服务暂不可用，请重试")
        }
        let rows = (data["video_data"] as? [[String: Any]]) ?? []
        var items = [Series]()
        var seen = Set<String>()
        for video in rows {
            if let s = parseSeriesCard(video), seen.insert(s.id).inserted {
                items.append(s)
            }
        }
        let labels: [String: String] = [
            "genre": "类型", "category_dim_theme": "主题", "category_dim_role": "设定",
            "category_dim_epoch": "背景", "sort": "推荐", "gender": "受众",
            "online_time": "时间", "creation_status": "状态",
        ]
        var groups = [DiscoveryGroup]()
        for row in (data["selector_rows"] as? [[String: Any]]) ?? [] {
            let type = Self.str(row["type"])
            guard let label = labels[type] else { continue }
            var opts = [DiscoveryFilter]()
            var seenOpt = Set<String>()
            for o in (row["items"] as? [[String: Any]]) ?? [] {
                let oid = Self.str(o["selector_item_id"])
                let name = Self.str(o["show_name"])
                if !oid.isEmpty && !name.isEmpty && seenOpt.insert(oid).inserted {
                    opts.append(DiscoveryFilter(id: oid, label: name))
                }
            }
            if !opts.isEmpty { groups.append(DiscoveryGroup(type: type, label: label, options: opts)) }
        }
        let hasMore = (data["has_more"] as? Bool) ?? false
        let nextOffset = Self.intVal(data["next_offset"]) ?? 0
        let nextSession = Self.str(data["session_id"]).isEmpty ? (cursor?.session ?? "") : Self.str(data["session_id"])
        let page = cursor?.page ?? 1
        let nextCursor: DiscoveryCursor? = (hasMore && page < 100 && nextOffset > (cursor?.offset ?? 0) && !nextSession.isEmpty)
            ? DiscoveryCursor(offset: nextOffset, session: nextSession, page: page + 1)
            : nil
        return FilteredDiscoveryPage(items: items, groups: groups, next: nextCursor)
    }

    // MARK: - Rankings (4 Official Boards)

    func fetchRank(board: RankBoard, page: Int = 1) async throws -> (items: [Series], hasMore: Bool) {
        let url = "\(siteBase)/rank/\(board.route)?page=\(page)"
        let html = try await fetchText(url: url, headers: [
            "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1",
            "Accept": "text/html,application/xhtml+xml",
        ], body: nil, useCookies: true)
        guard let router = Self.extractRouterData(html: html),
              let loaderData = router["loaderData"] as? [String: Any]
        else { throw HongguoAPIError.message("榜单数据暂时不可用，请重试") }

        let section = (loaderData[board.loaderKey] as? [String: Any])
            ?? (loaderData.values.compactMap { $0 as? [String: Any] }.first { $0["rankList"] != nil || $0["bookList"] != nil })
        guard let sec = section else { throw HongguoAPIError.message("榜单格式已变化") }

        let list = (sec["rankList"] as? [[String: Any]])
            ?? (sec["bookList"] as? [[String: Any]])
            ?? ((sec["rankData"] as? [String: Any])?["rankList"] as? [[String: Any]])
            ?? []
        var items = [Series]()
        var seen = Set<String>()
        for row in list {
            let v = (row["video_data"] as? [String: Any]) ?? row
            if let s = parseSeriesCard(v), seen.insert(s.id).inserted {
                items.append(s)
            }
        }
        let totalPages = Self.intVal((sec["pagination"] as? [String: Any])?["totalPages"]) ?? 5
        return (items, !items.isEmpty && page < min(totalPages, 5))
    }

    // MARK: - Search & Suggestions

    func fetchSearchSuggestions(keyword: String) async throws -> [String] {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty { return [] }
        let url = "\(siteBase)/incent_resource/suggestion?app_id=8662&web_id=\(suggestionWebId)&query=\(HongguoSigner.encode(clean))&count=8"
        let root = try await fetchJSON(url: url, headers: ["User-Agent": VendorConstants.appUA], body: nil, useCookies: true)
        let rows = (root["suggest_list"] as? [[String: Any]]) ?? []
        var out = [String]()
        for r in rows {
            let name = Self.str(r["name"])
            if !name.isEmpty && !out.contains(name) { out.append(name) }
        }
        return Array(out.prefix(8))
    }

    func search(keyword: String, page: Int = 1, tabType: Int = 11) async throws -> (items: [Series], hasMore: Bool) {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return ([], false) }
        // Try registered App search first, fallback to website search
        if let appRes = try? await appTabSearch(keyword: clean, page: page, tabType: tabType), !appRes.items.isEmpty {
            return appRes
        }
        let url = "\(siteBase)/api/search/result?query=\(HongguoSigner.encode(clean))&page=\(page)"
        let root = try await fetchJSON(url: url, headers: ["User-Agent": VendorConstants.appUA], body: nil, useCookies: true)
        let rows = (root["searchList"] as? [[String: Any]]) ?? []
        var items = [Series]()
        var seen = Set<String>()
        for row in rows {
            let v = (row["video_data"] as? [String: Any]) ?? row
            if let s = parseSeriesCard(v), seen.insert(s.id).inserted { items.append(s) }
        }
        let hasMore = (root["hasMore"] as? Bool) ?? (rows.count >= 10 && page < 20)
        return (items, hasMore)
    }

    private func appTabSearch(keyword: String, page: Int, tabType: Int) async throws -> (items: [Series], hasMore: Bool) {
        let profile = try await DeviceSessionManager.shared.obtainProfile(session: noCookieSession)
        let values = VendorConstants.mergeOrdered(profile.orderedValues, [
            ("version_code", "72232"), ("manifest_version_code", "72232"),
            ("update_version_code", "72232"), ("pv_player", "72232"),
            ("version_name", "7.2.2.32"),
            ("query", keyword), ("count", "20"),
            ("offset", String((page - 1) * 20)),
            ("tab_type", String(tabType)),
            ("bookshelf_search_plan", "4"),
            ("use_correct", "true"),
            ("user_is_login", "0"),
        ])
        let s = HongguoSigner(device: values)
        let signed = s.sign(base: "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v", values: values, identity: values)
        var headers = signed.headers
        if !profile.cookie.isEmpty { headers["Cookie"] = profile.cookie }
        let root = try await fetchJSON(url: signed.url, headers: headers, body: nil, useCookies: false)
        guard Self.intVal(root["code"]) == 0 else { return ([], false) }
        let tabs = (root["search_tabs"] as? [[String: Any]]) ?? ((root["data"] as? [String: Any])?["search_tabs"] as? [[String: Any]]) ?? []
        guard let tab = tabs.first(where: { Self.intVal($0["tab_type"]) == tabType }) ?? tabs.first else { return ([], false) }
        var items = [Series]()
        var seen = Set<String>()
        for cell in (tab["data"] as? [[String: Any]]) ?? [] {
            var subCells = [cell]
            if let lynx = cell["lynx_data"] as? [String: Any], let cd = lynx["cell_data"] as? [[String: Any]] {
                subCells.append(contentsOf: cd)
            } else if let lynxStr = cell["lynx_data"] as? String,
                      let d = lynxStr.data(using: .utf8),
                      let lynx = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any],
                      let cd = lynx["cell_data"] as? [[String: Any]] {
                subCells.append(contentsOf: cd)
            }
            for row in subCells {
                var videos = [[String: Any]]()
                if let arr = row["video_data"] as? [[String: Any]] { videos = arr }
                else if let obj = row["video_data"] as? [String: Any] { videos = [obj] }
                for v in videos {
                    if let s = parseSeriesCard(v, fallbackRow: row), seen.insert(s.id).inserted {
                        items.append(s)
                    }
                }
            }
        }
        let moreVal = tab["has_more"]
        let hasMore = (moreVal as? Bool) ?? ((moreVal as? Int ?? 0) != 0)
        return (items, hasMore)
    }

    // MARK: - Detail, Episodes & Related Seasons

    func fetchDetail(series: Series) async throws -> DramaDetail {
        let episodes = try await fetchDirectoryEpisodes(bookId: series.id)
        return DramaDetail(series: series, episodes: episodes)
    }

    func fetchDirectoryEpisodes(bookId: String) async throws -> [String] {
        var lastErr: Error = HongguoAPIError.message("完整分集暂不可用，请重试")
        for host in ["api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com"] {
            let values = VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [
                ("book_id", bookId), ("need_version", "true"),
            ])
            let signed = signer.sign(base: "https://\(host)/reading/bookapi/directory/all_items/v/", values: values)
            do {
                let root = try await fetchJSON(url: signed.url, headers: signed.headers, body: nil, useCookies: true)
                let code = Self.intVal(root["code"]) ?? Self.intVal(root["Code"]) ?? -1
                if code == 101104 {
                    throw HongguoAPIError.message("该剧暂不支持获取完整分集（101104），请先观看其他剧集")
                }
                if code == 0,
                   let data = root["data"] as? [String: Any],
                   let rows = data["item_data_list"] as? [[String: Any]] {
                    let ids = rows.compactMap { row -> String? in
                        let id = Self.str(row["item_id"])
                        return id.isEmpty ? nil : id
                    }
                    if !ids.isEmpty { return ids }
                }
            } catch {
                lastErr = error
            }
        }
        throw lastErr
    }

    func fetchRelated(seriesId: String) async throws -> [RelatedWork] {
        let values = VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [
            ("version_code", "72232"), ("manifest_version_code", "72232"),
            ("update_version_code", "72232"), ("pv_player", "72232"),
            ("version_name", "7.2.2.32"),
            ("scene", "10"), ("from", "detail_page_more_related"),
            ("book_id", seriesId), ("new_search_middle_page", "false"),
            ("bookstore_tab_type", "0"), ("query_history_removed", "false"),
            ("user_is_login", "0"), ("bookstore_tab", "0"),
            ("search_middle_page_version", "0"), ("pad_column_detail", "0"),
            ("hot_word_exchange", "false"), ("device_level", "3"),
            ("limit", "0"), ("offset", "0"), ("is_horizontal_screen", "false"),
            ("reader_single_col_from_ip_strategy", "false"),
        ])
        for host in ["api5-normal-sinfonlinec.fqnovel.com", "api5-normal-hl.fqnovel.com", "api5-normal-lf.fqnovel.com"] {
            let signed = signer.sign(base: "https://\(host)/reading/bookapi/plan/v:version/", values: values)
            guard let root = try? await fetchJSON(url: signed.url, headers: signed.headers, body: nil, useCookies: true),
                  Self.intVal(root["code"]) == 0,
                  let cells = root["data"] as? [[String: Any]]
            else { continue }
            var out = [RelatedWork]()
            var seen = Set<String>()
            for cell in cells {
                let showType = Self.intVal(cell["show_type"]) ?? 0
                let cellName = Self.str(cell["cell_name"])
                guard showType == 547 || cellName == "相关作品" else { continue }
                for row in (cell["video_data"] as? [[String: Any]]) ?? [] {
                    let id = Self.str(row["series_id"])
                    let title = Self.str(row["title"])
                    let contentType = Self.intVal(row["content_type"]) ?? 0
                    guard !id.isEmpty, id != seriesId, !title.isEmpty, contentType == 1004 || contentType == 1007 else { continue }
                    let upcoming = contentType == 1007
                    if !upcoming && ((row["disable_play"] as? Bool) == true || (Self.intVal(row["episode_cnt"]) ?? 0) <= 0) { continue }
                    guard seen.insert(id).inserted else { continue }
                    let rawTag = Self.str((row["tag_info"] as? [String: Any])?["text"])
                    let seasonIndex = Self.intVal(row["season_index"]) ?? 0
                    let season = !rawTag.isEmpty ? rawTag : (seasonIndex > 0 ? "第\(seasonIndex)季" : "")
                    let epCnt = Self.intVal(row["episode_cnt"]) ?? 0
                    let s = Series(
                        id: id,
                        title: title,
                        cover: URLSanitizer.normalizeCover(Self.str(row["cover"])),
                        description: Self.str(row["video_desc"]),
                        badge: epCnt > 0 ? "全 \(epCnt) 集" : ""
                    )
                    out.append(RelatedWork(series: s, season: season, upcoming: upcoming, seasonIndex: seasonIndex, rawTag: rawTag))
                }
            }
            return out
        }
        return []
    }

    // MARK: - Playback Stream Resolution (V5 Primary + VideoTab Fallback + Device Rotation)

    func fetchStreamLadder(episodeId: String) async throws -> [Rendition] {
        var profile = try await DeviceSessionManager.shared.obtainProfile(session: noCookieSession)
        for rotationAttempt in 0...1 {
            if rotationAttempt == 1 {
                profile = try await DeviceSessionManager.shared.obtainProfile(session: noCookieSession, forceRotate: true)
            }
            // Route 1: V5 single video_model (reading.snssdk.com + fqnovel hosts)
            for host in playbackHosts {
                if let list = try? await fetchV5VideoModel(episodeId: episodeId, profile: profile, host: host), !list.isEmpty {
                    return list
                }
            }
            // Route 2: V5 GET video_tab/multi_video_model
            for host in ["api5-normal-sinfonlineb.fqnovel.com", "api5-normal-sinfonlinea.fqnovel.com"] {
                if let list = try? await fetchVideoTabModel(episodeId: episodeId, profile: profile, host: host), !list.isEmpty {
                    return list
                }
            }
        }
        throw HongguoAPIError.message("播放地址获取失败，请切换网络或稍后重试")
    }

    func selectRendition(from list: [Rendition], maxQuality: Int) -> Rendition? {
        let avc = Set(["h264", "avc", "avc1", "avc3"])
        // iOS AVPlayer natively hardware-decodes both H.264 and HEVC (h265/hevc/bytevc1), reject only bytevc2
        let sorted = list.sorted { a, b in
            if a.quality != b.quality { return a.quality > b.quality }
            let aAvc = avc.contains(a.codec) ? 1 : 0
            let bAvc = avc.contains(b.codec) ? 1 : 0
            return aAvc > bAvc
        }
        return sorted.first(where: { $0.quality > 0 && $0.quality <= maxQuality })
            ?? sorted.first(where: { $0.quality <= 0 })
            ?? sorted.last
    }

    private func fetchV5VideoModel(episodeId: String, profile: DeviceSessionManager.RegisteredProfile, host: String) async throws -> [Rendition] {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let query: [(String, String)] = [
            ("aid", "8662"), ("app_name", "novelread"),
            ("version_code", "74732"), ("version_name", "7.4.7.32"),
            ("update_version_code", "74732"), ("manifest_version_code", "74732"),
            ("os", "android"), ("ssmix", "a"), ("channel", "update_64"),
            ("device_platform", "android"), ("device_type", "25053RT47C"),
            ("device_brand", "Redmi"), ("os_version", "16"), ("os_api", "36"),
            ("ac", "wifi"), ("language", "zh"), ("host_abi", "arm64-v8a"),
            ("iid", profile.installId), ("cdid", profile.cdid), ("device_id", profile.deviceId),
        ]
        let payload: [String: Any] = [
            "video_id": episodeId,
            "video_id_type": 0,
            "device_level": 4,
            "need_all_video_definition": true,
            "need_mp4_align": false,
            "use_os_player": false,
            "video_platform": 1024,
            "source": 4,
            "from_video_id": "",
        ]
        let jsonData = try JSONSerialization.data(withJSONObject: payload)
        let gzBytes = ByteUtils.gzip([UInt8](jsonData))
        let v5 = DeviceSessionManager.shared.signerForV5()
        let signed = v5.signPlayback(
            base: "https://\(host)/novel/player/video_model/v1/",
            values: query,
            body: gzBytes,
            now: now
        )
        var headers = signed.headers
        headers["User-Agent"] = "okhttp/4.12.0"
        headers["Accept"] = "application/json"
        headers["Content-Encoding"] = "gzip"
        headers["Content-Type"] = "application/json; charset=utf-8"
        if !profile.cookie.isEmpty { headers["Cookie"] = profile.cookie }

        let root = try await fetchJSON(url: signed.url, headers: headers, body: gzBytes, useCookies: false)
        return try await parsePlaybackRoot(root, episodeId: episodeId)
    }

    private func fetchVideoTabModel(episodeId: String, profile: DeviceSessionManager.RegisteredProfile, host: String) async throws -> [Rendition] {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let query: [(String, String)] = [
            ("aid", "8662"), ("app_name", "novelread"),
            ("version_code", "74732"), ("version_name", "7.4.7.32"),
            ("update_version_code", "74732"), ("manifest_version_code", "74732"),
            ("os", "android"), ("ssmix", "a"), ("channel", "update_64"),
            ("device_platform", "android"), ("device_type", "25053RT47C"),
            ("device_brand", "Redmi"), ("os_version", "16"), ("os_api", "36"),
            ("ac", "wifi"), ("language", "zh"), ("host_abi", "arm64-v8a"),
            ("iid", profile.installId), ("cdid", profile.cdid), ("device_id", profile.deviceId),
            ("video_id", episodeId), ("video_id_type", "0"), ("device_level", "1"),
            ("need_all_video_definition", "1"), ("need_mp4_align", "0"), ("use_os_player", "0"),
            ("video_platform", "1024"), ("source", "0"), ("from_video_id", ""),
        ]
        let v5 = DeviceSessionManager.shared.signerForV5()
        let signed = v5.signPlayback(
            base: "https://\(host)/reading/bookapi/video_tab/multi_video_model/v1/",
            values: query,
            body: [],
            now: now
        )
        var headers = signed.headers
        headers.removeValue(forKey: "x-ss-stub")
        headers.removeValue(forKey: "Content-Type")
        headers["User-Agent"] = "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
        headers["Accept"] = "application/json; charset=utf-8"
        if !profile.cookie.isEmpty { headers["Cookie"] = profile.cookie }

        let root = try await fetchJSON(url: signed.url, headers: headers, body: nil, useCookies: false)
        return try await parsePlaybackRoot(root, episodeId: episodeId)
    }

    private func parsePlaybackRoot(_ root: [String: Any], episodeId: String) async throws -> [Rendition] {
        let code = Self.intVal(root["code"]) ?? Self.intVal(root["Code"]) ?? -1
        guard code == 0, let data = root["data"] as? [String: Any] else { return [] }

        let container = (data["video_model_data"] as? [String: Any]) ?? data
        let entry: [String: Any]?
        if let direct = container[episodeId] as? [String: Any] {
            entry = direct
        } else if container["video_model"] != nil {
            entry = container
        } else {
            entry = container.values.compactMap { $0 as? [String: Any] }.first
        }
        guard let e = entry else { return [] }

        let model: [String: Any]?
        if let obj = e["video_model"] as? [String: Any] {
            model = obj
        } else if let str = e["video_model"] as? String,
                  let d = str.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] {
            model = obj
        } else {
            model = e
        }
        guard let m = model else { return [] }

        var renditions = parseInlineRenditions(m)
        if !renditions.isEmpty { return renditions }

        // Legacy fallback_api path
        var fallbackUrl = ""
        if let fbObj = m["fallback_api"] as? [String: Any] {
            fallbackUrl = Self.str(fbObj["fallback_api"])
        } else if let fbArr = m["fallback_api"] as? [String], let first = fbArr.first {
            fallbackUrl = first
        } else if let fbStr = m["fallback_api"] as? String {
            fallbackUrl = fbStr
        }
        if fallbackUrl.hasPrefix("https://") {
            let fbRoot = try await fetchJSON(url: fallbackUrl, headers: ["User-Agent": VendorConstants.videoUA], body: nil, useCookies: true)
            if let vInfo = (fbRoot["video_info"] as? [String: Any])?["data"] as? [String: Any] {
                renditions = parseLegacyVideoList(vInfo)
            }
        }
        return renditions
    }

    private func parseInlineRenditions(_ model: [String: Any]) -> [Rendition] {
        guard let list = model["video_list"] as? [[String: Any]] else { return [] }
        var out = [Rendition]()
        for row in list {
            guard let meta = row["video_meta"] as? [String: Any] else { continue }
            let codec = Self.str(meta["codec_type"]).lowercased()
            if codec.isEmpty || codec == "bytevc2" || codec == "bvc2" { continue }
            let url = URLSanitizer.clean(Self.str(row["main_url"]))
            if !url.hasPrefix("https://") && !url.hasPrefix("http://") { continue }
            let enc = (row["encrypt_info"] as? [String: Any]) ?? [:]
            let spade = Self.str(enc["spade_a"])
            let key = spade.isEmpty ? nil : (try? MediaCrypto.deriveKey(spade))
            let isEncrypted = (enc["encrypt"] as? Bool) ?? ((Self.intVal(enc["encrypt"]) ?? 0) != 0)
            if key == nil && isEncrypted { continue }
            let q = Self.qualityNumber(Self.str(meta["definition"]).isEmpty ? Self.str(meta["vheight"]) : Self.str(meta["definition"]))
            let w = Self.intVal(meta["vwidth"]) ?? Self.intVal(meta["width"])
            let h = Self.intVal(meta["vheight"]) ?? Self.intVal(meta["height"])
            out.append(Rendition(quality: q, codec: codec, width: w, height: h, url: url, key: key))
        }
        return out
    }

    private func parseLegacyVideoList(_ info: [String: Any]) -> [Rendition] {
        guard let vlist = info["video_list"] as? [String: Any] else { return [] }
        let seedStr = Self.str(info["key_seed"])
        let seedBytes = seedStr.isEmpty ? nil : ByteUtils.decodeBase64(seedStr)
        var out = [Rendition]()
        for (k, val) in vlist {
            guard let o = val as? [String: Any] else { continue }
            let codec = Self.str(o["codec_type"]).lowercased()
            if codec == "bytevc2" || codec == "bvc2" { continue }
            var url = URLSanitizer.clean(Self.str(o["main_url"]))
            if let seed = seedBytes, !url.hasPrefix("http") {
                url = (try? MediaCrypto.decryptUrl(url, seed: seed)) ?? ""
            }
            if !url.hasPrefix("https://") && !url.hasPrefix("http://") { continue }
            let spade = Self.str(o["spade_a"])
            let key = spade.isEmpty ? nil : (try? MediaCrypto.deriveKey(spade))
            let qText = [Self.str(o["quality_desc"]), Self.str(o["vheight"]), Self.str(o["height"]), k].first(where: { !$0.isEmpty }) ?? k
            out.append(Rendition(
                quality: Self.qualityNumber(qText),
                codec: codec,
                width: Self.intVal(o["vwidth"]) ?? Self.intVal(o["width"]),
                height: Self.intVal(o["vheight"]) ?? Self.intVal(o["height"]),
                url: url,
                key: key
            ))
        }
        return out
    }

    // MARK: - Timed Comments (Danmaku) & Public Comments

    func fetchDanmaku(seriesId: String, episodeId: String, durationMs: Int64) async -> [DanmakuItem] {
        let dur = max(durationMs, 60_000)
        guard let profile = try? await DeviceSessionManager.shared.obtainProfile(session: noCookieSession) else { return [] }
        let payload: [String: Any] = [
            "comment_source": 601,
            "server_channel": 1000,
            "group_id": episodeId,
            "group_type": 30,
            "comment_type": 20,
            "sort": 1,
            "count": 90,
            "cursor": "",
            "aid": 8662,
            "compliance_status": 0,
            "business_param": [
                "book_id": seriesId,
                "start_offset_time": 0,
                "playlet_item_duration": dur,
                "need_danmaku_guide_type": [1, 3, 4, 2],
            ],
        ]
        guard let bodyData = try? JSONSerialization.data(withJSONObject: payload) else { return [] }
        let bodyBytes = [UInt8](bodyData)
        let values = VendorConstants.mergeOrdered(profile.orderedValues, [
            ("aid", "8662"), ("version_code", "74332"), ("version_name", "7.4.3.32"),
            ("manifest_version_code", "74332"), ("update_version_code", "74332"), ("pv_player", "74332"),
        ])
        let recSigner = DeviceSessionManager.shared.signerForRecommendation(values: values)
        let signed = recSigner.signPlayback(
            base: "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/\(episodeId)/v1/",
            values: values,
            body: bodyBytes
        )
        var headers = signed.headers
        headers["User-Agent"] = "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
        headers["Accept"] = "application/json"
        headers["Comment-Source"] = "601"
        headers["Server-Channel"] = "1000"
        if !profile.cookie.isEmpty { headers["Cookie"] = profile.cookie }

        guard let root = try? await fetchJSON(url: signed.url, headers: headers, body: bodyBytes, useCookies: false),
              Self.intVal(root["code"]) == 0,
              let data = root["data"] as? [String: Any],
              let rows = data["data_list"] as? [[String: Any]]
        else { return [] }

        var items = [DanmakuItem]()
        var seen = Set<String>()
        for (idx, row) in rows.enumerated() {
            guard let comment = row["comment"] as? [String: Any],
                  let common = comment["common"] as? [String: Any],
                  let expand = comment["expand"] as? [String: Any],
                  Self.intVal(common["status"]) == 1
            else { continue }
            let id = Self.str(comment["comment_id"])
            let text = Self.str((common["content"] as? [String: Any])?["text"])
            let offset = Self.int64Val(expand["offset_time"]) ?? -1
            if id.isEmpty || text.isEmpty || offset < 0 || !seen.insert(id).inserted { continue }
            items.append(DanmakuItem(id: id, text: String(text.prefix(120)), timeMs: offset, track: idx % 4))
        }
        return items.sorted { $0.timeMs < $1.timeMs }
    }

    func fetchPublicComments(seriesId: String, episodeId: String) async -> [PublicCommentItem] {
        guard let profile = try? await DeviceSessionManager.shared.obtainProfile(session: noCookieSession) else { return [] }
        let payload: [String: Any] = [
            "comment_source": 300,
            "server_channel": 1000,
            "group_id": episodeId,
            "group_type": 30,
            "comment_type": 0,
            "sort": 0,
            "count": 30,
            "cursor": "",
            "aid": 8662,
            "business_param": ["book_id": seriesId],
        ]
        guard let bodyData = try? JSONSerialization.data(withJSONObject: payload) else { return [] }
        let bodyBytes = [UInt8](bodyData)
        let values = VendorConstants.mergeOrdered(profile.orderedValues, [
            ("aid", "8662"), ("version_code", "74332"), ("version_name", "7.4.3.32"),
            ("manifest_version_code", "74332"), ("update_version_code", "74332"), ("pv_player", "74332"),
        ])
        let recSigner = DeviceSessionManager.shared.signerForRecommendation(values: values)
        let signed = recSigner.signPlayback(
            base: "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/\(episodeId)/v1/",
            values: values,
            body: bodyBytes
        )
        var headers = signed.headers
        headers["User-Agent"] = "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C)"
        headers["Comment-Source"] = "300"
        headers["Server-Channel"] = "1000"
        if !profile.cookie.isEmpty { headers["Cookie"] = profile.cookie }

        guard let root = try? await fetchJSON(url: signed.url, headers: headers, body: bodyBytes, useCookies: false),
              Self.intVal(root["code"]) == 0,
              let data = root["data"] as? [String: Any],
              let rows = data["data_list"] as? [[String: Any]]
        else { return [] }

        return rows.compactMap { row in
            guard let comment = row["comment"] as? [String: Any],
                  let common = comment["common"] as? [String: Any]
            else { return nil }
            let id = Self.str(comment["comment_id"])
            let text = Self.str((common["content"] as? [String: Any])?["text"])
            guard !id.isEmpty, !text.isEmpty else { return nil }
            let author = Self.str((common["user_info"] as? [String: Any])?["user_name"])
            let likes = Self.intVal((common["stat"] as? [String: Any])?["digg_count"]) ?? 0
            return PublicCommentItem(id: id, author: author.isEmpty ? "剧友" : author, content: text, likes: likes)
        }
    }

    // MARK: - HTTP Helpers & Parsers

    func fetchJSON(url: String, headers: [String: String], body: [UInt8]?, useCookies: Bool) async throws -> [String: Any] {
        let text = try await fetchText(url: url, headers: headers, body: body, useCookies: useCookies)
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = clean.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { throw HongguoAPIError.message("接口返回数据格式异常") }
        return obj
    }

    func fetchText(url: String, headers: [String: String], body: [UInt8]?, useCookies: Bool) async throws -> String {
        guard let u = URL(string: url) else { throw HongguoAPIError.message("无效请求地址") }
        var req = URLRequest(url: u)
        req.httpMethod = body != nil ? "POST" : "GET"
        if let b = body { req.httpBody = Data(b) }
        req.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        req.httpShouldHandleCookies = useCookies
        let client = useCookies ? session : noCookieSession
        let (data, resp) = try await client.data(for: req)
        if let http = resp as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            throw HongguoAPIError.message("请求失败（HTTP \(http.statusCode)）")
        }
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func parseSeriesCard(_ o: [String: Any], fallbackRow: [String: Any]? = nil) -> Series? {
        let id = [Self.str(o["series_id"]), Self.str(o["book_id"]), Self.str(fallbackRow?["book_id"]), Self.str(fallbackRow?["search_result_id"])]
            .first(where: { !$0.isEmpty }) ?? ""
        let title = [Self.str(o["series_name"]), Self.str(o["series_title"]), Self.str(o["book_name"]), Self.str(o["title"]), Self.str(fallbackRow?["cell_name"])]
            .first(where: { !$0.isEmpty }) ?? ""
        guard !id.isEmpty, id.allSatisfy({ $0.isASCII && $0.isNumber }), !title.isEmpty else { return nil }
        let cover = [Self.str(o["series_cover"]), Self.str(o["cover"]), Self.str(o["cover_url"]), Self.str(o["thumb_url"])]
            .first(where: { !$0.isEmpty }) ?? ""
        let desc = [Self.str(o["series_intro"]), Self.str(o["video_desc"]), Self.str(o["abstract"])]
            .first(where: { !$0.isEmpty }) ?? ""
        let epCnt = Self.intVal(o["episode_cnt"]) ?? Self.intVal((o["series_episode_info"] as? [String: Any])?["episode_cnt"]) ?? 0
        let rightText = Self.str(o["episode_right_text"])
        let badge = !rightText.isEmpty ? rightText : (epCnt > 0 ? "全 \(epCnt) 集" : Self.str(o["rec_text"]))
        var tagParts = [String]()
        if let arr = (o["tags"] as? [Any]) ?? (o["category_list"] as? [Any]) {
            for item in arr.prefix(5) {
                if let s = item as? String, !s.isEmpty { tagParts.append(s) }
                else if let d = item as? [String: Any], !Self.str(d["name"]).isEmpty { tagParts.append(Self.str(d["name"])) }
            }
        } else if let schemaStr = o["category_schema"] as? String,
                  let d = schemaStr.data(using: .utf8),
                  let arr = (try? JSONSerialization.jsonObject(with: d)) as? [[String: Any]] {
            tagParts = arr.prefix(5).map { Self.str($0["name"]) }.filter { !$0.isEmpty }
        }
        return Series(
            id: id,
            title: title,
            cover: URLSanitizer.normalizeCover(cover),
            description: desc,
            badge: badge,
            tags: tagParts.joined(separator: " · ")
        )
    }

    static func extractRouterData(html: String) -> [String: Any]? {
        guard let marker = html.range(of: "_ROUTER_DATA"),
              let openBrace = html[marker.upperBound...].firstIndex(of: "{")
        else { return nil }
        var depth = 0
        var inString = false
        var escaped = false
        var idx = openBrace
        while idx < html.endIndex {
            let ch = html[idx]
            if inString {
                if escaped { escaped = false }
                else if ch == "\\" { escaped = true }
                else if ch == "\"" { inString = false }
            } else {
                if ch == "\"" { inString = true }
                else if ch == "{" || ch == "[" { depth += 1 }
                else if ch == "}" || ch == "]" {
                    depth -= 1
                    if depth == 0 {
                        let jsonSlice = String(html[openBrace...idx])
                        if let data = jsonSlice.data(using: .utf8) {
                            return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
                        }
                        return nil
                    }
                }
            }
            idx = html.index(after: idx)
        }
        return nil
    }

    static func qualityNumber(_ value: String) -> Int {
        for q in [2160, 1440, 1080, 720, 576, 540, 480, 360] {
            if value.contains(String(q)) { return q }
        }
        let map = ["1920": 1080, "1280": 720, "1024": 576, "854": 480, "640": 360]
        return map[value] ?? Int(value) ?? 0
    }

    static func str(_ any: Any?) -> String {
        if let s = any as? String { return s.trimmingCharacters(in: .whitespacesAndNewlines) }
        if let n = any as? NSNumber { return n.stringValue }
        return ""
    }

    static func intVal(_ any: Any?) -> Int? {
        if let i = any as? Int { return i }
        if let n = any as? NSNumber { return n.intValue }
        if let s = any as? String { return Int(s) }
        return nil
    }

    static func int64Val(_ any: Any?) -> Int64? {
        if let i = any as? Int64 { return i }
        if let n = any as? NSNumber { return n.int64Value }
        if let s = any as? String { return Int64(s) }
        return nil
    }
}
