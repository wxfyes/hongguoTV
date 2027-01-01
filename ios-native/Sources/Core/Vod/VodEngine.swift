// SPDX-License-Identifier: GPL-3.0-only
// Native MacCMS VOD engine, TVBox JSON / router gateway importer, skip-intro/outro policy & persistence
import Foundation

struct VodSite: Identifiable, Codable, Hashable {
    var id: String { key }
    let key: String
    let name: String
    let api: String
    let isCustom: Bool

    init(key: String, name: String, api: String, isCustom: Bool = false) {
        self.key = key
        self.name = name
        self.api = api
        self.isCustom = isCustom
    }
}

struct VodCategory: Identifiable, Hashable {
    let id: String
    let name: String
}

struct VodItem: Identifiable, Codable, Hashable {
    let id: String
    let title: String
    let cover: String
    let remarks: String
    let siteKey: String
    let siteName: String

    var uniqueKey: String { "\(siteKey)::\(id)" }
}

struct VodEpisode: Identifiable, Hashable {
    var id: String { "\(name)|\(url)" }
    let name: String
    let url: String
}

struct VodRoute: Identifiable, Hashable {
    var id: String { flag }
    let flag: String
    let episodes: [VodEpisode]
}

struct VodDetail: Hashable {
    let id: String
    let title: String
    let cover: String
    let remarks: String
    let year: String
    let area: String
    let typeName: String
    let actor: String
    let director: String
    let content: String
    let routes: [VodRoute]
}

struct VodPage {
    let categories: [VodCategory]
    let items: [VodItem]
    let page: Int
    let pageCount: Int
    var hasMore: Bool { page < pageCount && !items.isEmpty }
}

struct VodHistoryEntry: Identifiable, Codable, Hashable {
    var id: String { "\(siteKey)::\(vodId)" }
    let siteKey: String
    let siteName: String
    let vodId: String
    let title: String
    let cover: String
    let routeFlag: String
    let episodeName: String
    let episodeIndex: Int
    let positionMs: Int64
    let durationMs: Int64
    let updatedAt: Int64
}

struct VodFavoriteEntry: Identifiable, Codable, Hashable {
    var id: String { "\(siteKey)::\(vodId)" }
    let siteKey: String
    let siteName: String
    let vodId: String
    let title: String
    let cover: String
    let remarks: String
    let savedAt: Int64
}

struct VodSkipConfig: Codable, Hashable {
    var introMs: Int64 = 0
    var outroMs: Int64 = 0
    var hasAny: Bool { introMs > 0 || outroMs > 0 }
}

enum VodSkipPolicy {
    private static let minSkipMs: Int64 = 3_000
    private static let minBodyMs: Int64 = 60_000

    static func introSeekTargetMs(
        skip: VodSkipConfig,
        episodeCount: Int,
        durationMs: Int64,
        currentPosMs: Int64,
        pendingResumeMs: Int64
    ) -> Int64? {
        guard episodeCount > 1, skip.introMs >= minSkipMs else { return nil }
        guard pendingResumeMs <= minSkipMs else { return nil }
        guard durationMs > skip.introMs + skip.outroMs + minBodyMs else { return nil }
        guard currentPosMs < skip.introMs - 2_000 else { return nil }
        return skip.introMs
    }

    static func shouldSkipOutroToNext(
        skip: VodSkipConfig,
        episodeIndex: Int,
        episodeCount: Int,
        durationMs: Int64,
        currentPosMs: Int64
    ) -> Bool {
        guard episodeCount > 1, episodeIndex + 1 < episodeCount else { return false }
        guard skip.outroMs >= minSkipMs else { return false }
        guard durationMs > skip.introMs + skip.outroMs + minBodyMs else { return false }
        return currentPosMs > skip.introMs && (durationMs - currentPosMs) <= skip.outroMs
    }
}

final class VodStore {
    static let shared = VodStore()
    private let defaults = UserDefaults.standard

    private let customSitesKey = "hongguo.ios.vod.custom_sites.v1"
    private let historyKey = "hongguo.ios.vod.history.v1"
    private let favoritesKey = "hongguo.ios.vod.favorites.v1"
    private let skipMapKey = "hongguo.ios.vod.skip_map.v1"

    static let defaultSites: [VodSite] = [
        VodSite(key: "zuidapi", name: "最大影视 · 极速", api: "https://api.zuidapi.com/api.php/provide/vod/"),
        VodSite(key: "guangsu", name: "光速影视 · 蓝光", api: "https://api.guangsuapi.com/api.php/provide/vod/"),
        VodSite(key: "hongniu", name: "红牛影视 · 高清", api: "https://www.hongniuzy2.com/api.php/provide/vod/"),
        VodSite(key: "zy360", name: "360影视 · 全库", api: "https://360zy.com/api.php/provide/vod/"),
        VodSite(key: "huya", name: "虎牙影视 · 多线", api: "https://www.huyaapi.com/api.php/provide/vod/"),
        VodSite(key: "jinying", name: "金鹰影视 · 剧集", api: "https://jyzyapi.com/provide/vod/"),
        VodSite(key: "wujin", name: "无尽影视 · 动漫", api: "https://api.wujinapi.me/api.php/provide/vod/"),
        VodSite(key: "niuniu", name: "牛牛影视 · 备用", api: "https://api.niuniuzy.me/api.php/provide/vod/"),
    ]

    func loadAllSites() -> [VodSite] {
        let custom = loadCustomSites()
        return custom + Self.defaultSites
    }

    func loadCustomSites() -> [VodSite] {
        guard let data = defaults.data(forKey: customSitesKey),
              let list = try? JSONDecoder().decode([VodSite].self, from: data)
        else { return [] }
        return list
    }

    func addCustomSites(_ sites: [VodSite]) {
        var existing = loadCustomSites()
        let existingApis = Set(existing.map(\.api))
        let fresh = sites.filter { !existingApis.contains($0.api) }
        existing = fresh + existing
        if existing.count > 60 { existing = Array(existing.prefix(60)) }
        if let data = try? JSONEncoder().encode(existing) {
            defaults.set(data, forKey: customSitesKey)
        }
    }

    func removeCustomSite(key: String) {
        let next = loadCustomSites().filter { $0.key != key }
        if let data = try? JSONEncoder().encode(next) {
            defaults.set(data, forKey: customSitesKey)
        }
    }

    func loadHistory() -> [VodHistoryEntry] {
        guard let data = defaults.data(forKey: historyKey),
              let list = try? JSONDecoder().decode([VodHistoryEntry].self, from: data)
        else { return [] }
        return list.sorted { $0.updatedAt > $1.updatedAt }
    }

    func saveHistory(_ entry: VodHistoryEntry) {
        var list = loadHistory().filter { !($0.siteKey == entry.siteKey && $0.vodId == entry.vodId) }
        list.insert(entry, at: 0)
        if list.count > 100 { list = Array(list.prefix(100)) }
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: historyKey)
        }
    }

    func historyFor(siteKey: String, vodId: String) -> VodHistoryEntry? {
        loadHistory().first { $0.siteKey == siteKey && $0.vodId == vodId }
    }

    func loadFavorites() -> [VodFavoriteEntry] {
        guard let data = defaults.data(forKey: favoritesKey),
              let list = try? JSONDecoder().decode([VodFavoriteEntry].self, from: data)
        else { return [] }
        return list.sorted { $0.savedAt > $1.savedAt }
    }

    func isFavorite(siteKey: String, vodId: String) -> Bool {
        loadFavorites().contains { $0.siteKey == siteKey && $0.vodId == vodId }
    }

    @discardableResult
    func toggleFavorite(_ entry: VodFavoriteEntry) -> Bool {
        var list = loadFavorites()
        if let idx = list.firstIndex(where: { $0.siteKey == entry.siteKey && $0.vodId == entry.vodId }) {
            list.remove(at: idx)
            if let data = try? JSONEncoder().encode(list) { defaults.set(data, forKey: favoritesKey) }
            return false
        }
        list.insert(entry, at: 0)
        if list.count > 200 { list = Array(list.prefix(200)) }
        if let data = try? JSONEncoder().encode(list) { defaults.set(data, forKey: favoritesKey) }
        return true
    }

    private func skipKey(siteKey: String, vodId: String, title: String) -> String {
        let norm = title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return norm.isEmpty ? "\(siteKey)::\(vodId)" : "title::\(norm)"
    }

    func loadSkipConfig(siteKey: String, vodId: String, title: String) -> VodSkipConfig {
        guard let data = defaults.data(forKey: skipMapKey),
              let map = try? JSONDecoder().decode([String: VodSkipConfig].self, from: data)
        else { return VodSkipConfig() }
        return map[skipKey(siteKey: siteKey, vodId: vodId, title: title)] ?? VodSkipConfig()
    }

    func saveSkipConfig(siteKey: String, vodId: String, title: String, config: VodSkipConfig) {
        var map = [String: VodSkipConfig]()
        if let data = defaults.data(forKey: skipMapKey),
           let decoded = try? JSONDecoder().decode([String: VodSkipConfig].self, from: data) {
            map = decoded
        }
        let k = skipKey(siteKey: siteKey, vodId: vodId, title: title)
        if config.hasAny { map[k] = config } else { map.removeValue(forKey: k) }
        if let data = try? JSONEncoder().encode(map) {
            defaults.set(data, forKey: skipMapKey)
        }
    }
}

final class MacCmsClient {
    static let shared = MacCmsClient()

    private let session: URLSession
    private static let hiddenKeywords = ["伦理", "福利", "成人", "里番", "情色", "写真", "三级", "AV", "午夜", "主播"]
    private static let ua = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15"

    init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 10
        cfg.timeoutIntervalForResource = 14
        cfg.httpMaximumConnectionsPerHost = 6
        self.session = URLSession(configuration: cfg)
    }

    func fetchHome(site: VodSite) async throws -> VodPage {
        let sep = site.api.contains("?") ? "&" : "?"
        async let listText = httpGet("\(site.api)\(sep)ac=list")
        async let detailText = httpGet("\(site.api)\(sep)ac=detail&pg=1")
        let lBody = try await listText
        let dBody = try await detailText

        let lRoot = safeJson(lBody)
        let categories = parseCategories(lRoot["class"] as? [[String: Any]])
        let dRoot = safeJson(dBody)
        let items = parseItems(dRoot["list"] as? [[String: Any]], site: site)
        let pageCount = max(1, intVal(dRoot["pagecount"]) ?? (items.isEmpty ? 1 : 2))
        return VodPage(categories: categories, items: items, page: 1, pageCount: pageCount)
    }

    func fetchCategory(site: VodSite, tid: String, page: Int) async throws -> VodPage {
        let sep = site.api.contains("?") ? "&" : "?"
        let q = tid.isEmpty ? "ac=detail&pg=\(page)" : "ac=detail&t=\(tid)&pg=\(page)"
        let body = try await httpGet("\(site.api)\(sep)\(q)")
        let root = safeJson(body)
        let items = parseItems(root["list"] as? [[String: Any]], site: site)
        let pageCount = max(page, intVal(root["pagecount"]) ?? page)
        return VodPage(categories: [], items: items, page: page, pageCount: pageCount)
    }

    func searchSite(site: VodSite, keyword: String, page: Int = 1) async throws -> [VodItem] {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return [] }
        let sep = site.api.contains("?") ? "&" : "?"
        let enc = clean.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? clean
        let body = try await httpGet("\(site.api)\(sep)ac=detail&wd=\(enc)&pg=\(page)")
        return parseItems(safeJson(body)["list"] as? [[String: Any]], site: site)
    }

    func aggregateSearch(sites: [VodSite], keyword: String, maxSites: Int = 6) async -> [VodItem] {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, !sites.isEmpty else { return [] }
        let targets = Array(sites.prefix(maxSites))
        return await withTaskGroup(of: [VodItem].self) { group in
            for site in targets {
                group.addTask {
                    (try? await self.searchSite(site: site, keyword: clean, page: 1)) ?? []
                }
            }
            var merged = [VodItem]()
            for await part in group {
                merged.append(contentsOf: part)
            }
            return merged
        }
    }

    func fetchDetail(site: VodSite, vodId: String) async throws -> VodDetail {
        let sep = site.api.contains("?") ? "&" : "?"
        let body = try await httpGet("\(site.api)\(sep)ac=detail&ids=\(vodId)")
        let root = safeJson(body)
        guard let list = root["list"] as? [[String: Any]], let obj = list.first else {
            throw HongguoAPIError.message("未获取到影片详情")
        }
        let playFrom = str(obj["vod_play_from"])
        let playUrl = str(obj["vod_play_url"])
        let rawContent = str(obj["vod_content"]).replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
        return VodDetail(
            id: str(obj["vod_id"]).isEmpty ? vodId : str(obj["vod_id"]),
            title: str(obj["vod_name"]),
            cover: str(obj["vod_pic"]),
            remarks: str(obj["vod_remarks"]),
            year: str(obj["vod_year"]),
            area: str(obj["vod_area"]),
            typeName: str(obj["type_name"]),
            actor: str(obj["vod_actor"]),
            director: str(obj["vod_director"]),
            content: rawContent.trimmingCharacters(in: .whitespacesAndNewlines),
            routes: Self.parseRoutes(playFrom: playFrom, playUrl: playUrl)
        )
    }

    func fetchSuggestions(query: String) async -> [String] {
        let clean = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return [] }
        let enc = clean.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? clean
        if let body = try? await httpGet("https://tip.soku.com/searches/soku/kubox/v1/by_keyword.json?query=\(enc)&site=14"),
           let arr = safeJson(body)["r"] as? [[String: Any]] {
            let list = arr.compactMap { str($0["w"]) }.filter { !$0.isEmpty }
            if !list.isEmpty { return Array(list.prefix(12)) }
        }
        if let body = try? await httpGet("https://suggest.video.iqiyi.com/?if=mobile&key=\(enc)"),
           let arr = safeJson(body)["data"] as? [[String: Any]] {
            let list = arr.compactMap { str($0["name"]) }.filter { !$0.isEmpty }
            if !list.isEmpty { return Array(list.prefix(12)) }
        }
        return []
    }

    /// Smart importer: accepts a single MacCMS URL, TVBox JSON config (including `**` Base64 stego), or LAN router gateway URL.
    func importSource(rawUrl: String, fallbackName: String = "自定义影视站") async throws -> (sites: [VodSite], skipped: Int) {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.lowercased().hasPrefix("http://") || trimmed.lowercased().hasPrefix("https://") else {
            throw HongguoAPIError.message("请输入有效的 http:// 或 https:// 地址")
        }
        let lower = trimmed.lowercased()
        if lower.contains("/provide/vod") || lower.contains("apijson.php") {
            let key = "custom_\(abs(trimmed.hashValue))"
            let name = fallbackName.trimmingCharacters(in: .whitespacesAndNewlines)
            return ([VodSite(key: key, name: name.isEmpty ? "自定义影视站" : name, api: trimmed, isCustom: true)], 0)
        }
        let rawData = try await httpGetData(trimmed)
        let text = Self.decodeTvBoxPayload(rawData)
        let root = safeJson(Self.stripJsonComments(text))
        guard let sitesArr = root["sites"] as? [[String: Any]] else {
            throw HongguoAPIError.message("未识别到有效的 MacCMS / TVBox 站点配置")
        }
        var out = [VodSite]()
        var skipped = 0
        for s in sitesArr {
            let type = intVal(s["type"]) ?? 0
            let api = str(s["api"])
            let name = str(s["name"]).isEmpty ? str(s["key"]) : str(s["name"])
            if (type == 0 || type == 1) && (api.lowercased().hasPrefix("http://") || api.lowercased().hasPrefix("https://")) {
                let key = str(s["key"]).isEmpty ? "custom_\(abs(api.hashValue))" : "imp_\(str(s["key"]))"
                out.append(VodSite(key: key, name: name.isEmpty ? "导入站" : name, api: api, isCustom: true))
            } else {
                skipped += 1
            }
        }
        if out.isEmpty {
            throw HongguoAPIError.message("该配置中无可直连的 JSON 影视站（跳过了 \(skipped) 个 JAR/PY 站；可搭配软路由网关转换后导入）")
        }
        return (out, skipped)
    }

    static func parseRoutes(playFrom: String, playUrl: String) -> [VodRoute] {
        guard !playUrl.isEmpty else { return [] }
        let froms = playFrom.components(separatedBy: "$$$")
        let groups = playUrl.components(separatedBy: "$$$")
        var routes = [VodRoute]()
        for (i, group) in groups.enumerated() {
            let flagRaw = i < froms.count ? froms[i].trimmingCharacters(in: .whitespacesAndNewlines) : ""
            let flag = flagRaw.isEmpty ? "线路\(i + 1)" : flagRaw
            let eps: [VodEpisode] = group.split(separator: "#").enumerated().compactMap { epIdx, raw in
                let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                if clean.isEmpty { return nil }
                if let dollar = clean.firstIndex(of: "$") {
                    let name = String(clean[..<dollar]).trimmingCharacters(in: .whitespacesAndNewlines)
                    let url = String(clean[clean.index(after: dollar)...]).trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !url.isEmpty else { return nil }
                    return VodEpisode(name: name.isEmpty ? "第\(epIdx + 1)集" : name, url: url)
                }
                return VodEpisode(name: "第\(epIdx + 1)集", url: clean)
            }
            if !eps.isEmpty { routes.append(VodRoute(flag: flag, episodes: eps)) }
        }
        return routes.sorted { a, b in
            routeRank(a) < routeRank(b)
        }
    }

    private static func routeRank(_ r: VodRoute) -> Int {
        let f = r.flag.lowercased()
        let u = (r.episodes.first?.url ?? "").lowercased()
        if u.contains(".m3u8") || f.contains("m3u8") { return 0 }
        if u.contains(".mp4") { return 1 }
        return 2
    }

    private static func decodeTvBoxPayload(_ data: Data) -> String {
        let text = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if text.hasPrefix("{") { return text }
        let bytes = [UInt8](data)
        if bytes.count > 4 {
            for i in 0..<(bytes.count - 2) {
                if bytes[i] == 0x2a && bytes[i + 1] == 0x2a {
                    let tail = String(decoding: bytes[(i + 2)...], as: UTF8.self)
                    if let dec = ByteUtils.decodeBase64(tail),
                       let s = String(bytes: dec, encoding: .utf8), s.contains("{") {
                        return s
                    }
                }
            }
        }
        return text
    }

    private static func stripJsonComments(_ text: String) -> String {
        let lines = text.components(separatedBy: .newlines).filter {
            !$0.trimmingCharacters(in: .whitespaces).hasPrefix("//")
        }
        return lines.joined(separator: "\n")
    }

    private func httpGet(_ rawUrl: String) async throws -> String {
        let data = try await httpGetData(rawUrl)
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func httpGetData(_ rawUrl: String) async throws -> Data {
        guard let url = URL(string: rawUrl) ?? URL(string: rawUrl.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? "") else {
            throw HongguoAPIError.message("影视接口地址无效")
        }
        var req = URLRequest(url: url)
        req.setValue(Self.ua, forHTTPHeaderField: "User-Agent")
        req.setValue("application/json,*/*", forHTTPHeaderField: "Accept")
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw HongguoAPIError.message("影视站点请求失败（HTTP \(code)）")
        }
        return data
    }

    private func safeJson(_ raw: String) -> [String: Any] {
        let trimmed = raw.replacingOccurrences(of: "\u{FEFF}", with: "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard let s = trimmed.firstIndex(of: "{"), let e = trimmed.lastIndex(of: "}"), e > s else { return [:] }
        let slice = String(trimmed[s...e])
        guard let data = slice.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return [:] }
        return obj
    }

    private func parseCategories(_ arr: [[String: Any]]?) -> [VodCategory] {
        guard let arr = arr else { return [] }
        return arr.compactMap { o in
            let id = str(o["type_id"])
            let name = str(o["type_name"])
            guard !id.isEmpty, !name.isEmpty else { return nil }
            if Self.hiddenKeywords.contains(where: { name.localizedCaseInsensitiveContains($0) }) { return nil }
            return VodCategory(id: id, name: name)
        }
    }

    private func parseItems(_ arr: [[String: Any]]?, site: VodSite) -> [VodItem] {
        guard let arr = arr else { return [] }
        return arr.compactMap { o in
            let id = str(o["vod_id"])
            let title = str(o["vod_name"])
            let typeName = str(o["type_name"])
            guard !id.isEmpty, !title.isEmpty else { return nil }
            if Self.hiddenKeywords.contains(where: { typeName.localizedCaseInsensitiveContains($0) }) { return nil }
            return VodItem(
                id: id,
                title: title,
                cover: str(o["vod_pic"]),
                remarks: str(o["vod_remarks"]),
                siteKey: site.key,
                siteName: site.name
            )
        }
    }

    private func str(_ v: Any?) -> String {
        if let s = v as? String { return s.trimmingCharacters(in: .whitespacesAndNewlines) }
        if let n = v as? NSNumber { return n.stringValue }
        return ""
    }

    private func intVal(_ v: Any?) -> Int? {
        if let i = v as? Int { return i }
        if let n = v as? NSNumber { return n.intValue }
        if let s = v as? String { return Int(s.trimmingCharacters(in: .whitespacesAndNewlines)) }
        return nil
    }
}
