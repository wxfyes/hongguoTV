// SPDX-License-Identifier: GPL-3.0-only
// Native 5-source aggregated IPTV parser, concurrent stream health racing & 51zmt live EPG
import Foundation

struct LiveSource: Identifiable, Hashable {
    var id: String { url }
    let name: String
    let url: String
}

struct LiveStream: Hashable {
    let url: String
    let headers: [String: String]
}

struct LiveChannel: Identifiable, Hashable {
    var id: String { "\(group)::\(name)" }
    let name: String
    let group: String
    let streams: [LiveStream]
}

struct LiveGroup: Identifiable, Hashable {
    var id: String { name }
    let name: String
    let channels: [LiveChannel]
}

struct LiveEpgProgram: Hashable {
    let start: String
    let end: String
    let title: String
    let startMinutes: Int
    let endMinutes: Int
}

struct LiveEpgNowNext: Hashable {
    let current: LiveEpgProgram?
    let next: LiveEpgProgram?

    var shortText: String {
        if let c = current, let n = next {
            return "正在播：\(c.start) \(c.title)  |  下档：\(n.start) \(n.title)"
        }
        if let c = current { return "正在播：\(c.start)-\(c.end) \(c.title)" }
        if let n = next { return "即将播：\(n.start) \(n.title)" }
        return ""
    }
}

enum StreamHealth {
    case unknown, alive, dead
}

final class LiveEngine {
    static let shared = LiveEngine()

    static let aggregateURL = "builtin://aggregate_ipv4"
    private static let zwcUrl = "https://gh-proxy.org/https://raw.githubusercontent.com/zwc456baby/iptv_alive/master/live.txt"
    private static let vbsUrl = "https://gh-proxy.org/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt"
    private static let jianUrl = "https://gh-proxy.org/https://raw.githubusercontent.com/jiandantv/IPTV2026/main/live_lite.txt"
    private static let guoUrl = "https://gh-proxy.org/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.txt"
    private static let zbdsUrl = "https://live.zbds.top/tv/iptv4.txt"
    private static let orgUrl = "https://gh-proxy.org/https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u"

    static let defaultSources: [LiveSource] = [
        LiveSource(name: "全网智能大聚合（央卫齐全·竞速秒播）", url: aggregateURL),
        LiveSource(name: "Zwc 官方直连超稳源", url: zwcUrl),
        LiveSource(name: "Vbskycn 国内 IPv4 全频道", url: vbsUrl),
        LiveSource(name: "IPTV2026 精简多线 IPv4", url: jianUrl),
        LiveSource(name: "Guovin 每日测活 IPv4", url: guoUrl),
        LiveSource(name: "Vbskycn 直连备用", url: zbdsUrl),
    ]

    private let session: URLSession
    private let probeSession: URLSession
    private let lock = NSLock()
    private var healthCache = [String: (status: StreamHealth, latencyMs: Int, at: TimeInterval)]()
    private var epgCache = [String: (date: String, programs: [LiveEpgProgram])]()

    init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 6
        cfg.timeoutIntervalForResource = 10
        self.session = URLSession(configuration: cfg)

        let pcfg = URLSessionConfiguration.ephemeral
        pcfg.timeoutIntervalForRequest = 2.0
        pcfg.timeoutIntervalForResource = 2.6
        self.probeSession = URLSession(configuration: pcfg)
    }

    func fetchGroups(source: LiveSource) async throws -> [LiveGroup] {
        if source.url == Self.aggregateURL {
            return try await fetchAggregated()
        }
        let text = try await fetchText(source.url)
        let groups = Self.parse(text)
        guard !groups.isEmpty else {
            throw HongguoAPIError.message("该直播源暂无有效频道，请切换其他直播源")
        }
        return groups
    }

    private func fetchAggregated() async throws -> [LiveGroup] {
        let urls = [Self.zwcUrl, Self.vbsUrl, Self.jianUrl, Self.guoUrl, Self.orgUrl]
        let parsedLists: [[LiveGroup]] = await withTaskGroup(of: [LiveGroup]?.self) { group in
            for u in urls {
                group.addTask {
                    guard let txt = try? await self.fetchText(u) else { return nil }
                    let g = Self.parse(txt)
                    return g.isEmpty ? nil : g
                }
            }
            var out = [[LiveGroup]]()
            for await item in group {
                if let g = item { out.append(g) }
            }
            return out
        }
        var lists = parsedLists
        if lists.isEmpty, let txt = try? await fetchText(Self.zbdsUrl) {
            let g = Self.parse(txt)
            if !g.isEmpty { lists.append(g) }
        }
        guard !lists.isEmpty else {
            throw HongguoAPIError.message("国内聚合直播源拉取失败，请检查网络或切换单源")
        }
        return Self.mergeAllSourcesSmart(lists)
    }

    private func fetchText(_ rawUrl: String) async throws -> String {
        guard let url = URL(string: rawUrl) else { throw HongguoAPIError.message("直播源地址无效") }
        var req = URLRequest(url: url)
        req.setValue("okhttp/3.15", forHTTPHeaderField: "User-Agent")
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw HongguoAPIError.message("直播源请求失败")
        }
        return String(data: data, encoding: .utf8) ?? String(data: data, encoding: .isoLatin1) ?? ""
    }

    // MARK: - Concurrent Health Racing

    func healthStatus(for channel: LiveChannel) -> StreamHealth {
        lock.lock()
        defer { lock.unlock() }
        let now = Date().timeIntervalSince1970
        var anyAlive = false
        var allChecked = true
        for s in channel.streams {
            if let entry = healthCache[s.url], now - entry.at < 900 {
                if entry.status == .alive { anyAlive = true }
            } else {
                allChecked = false
            }
        }
        if anyAlive { return .alive }
        if allChecked && !channel.streams.isEmpty { return .dead }
        return .unknown
    }

    func orderedStreams(for channel: LiveChannel) -> [LiveStream] {
        lock.lock()
        let snapshot = healthCache
        lock.unlock()
        let now = Date().timeIntervalSince1970
        return channel.streams.sorted { a, b in
            let ea = snapshot[a.url].flatMap { now - $0.at < 900 ? $0 : nil }
            let eb = snapshot[b.url].flatMap { now - $0.at < 900 ? $0 : nil }
            let ra = ea?.status == .alive ? 0 : (ea == nil ? 1 : 2)
            let rb = eb?.status == .alive ? 0 : (eb == nil ? 1 : 2)
            if ra != rb { return ra < rb }
            return (ea?.latencyMs ?? Int.max) < (eb?.latencyMs ?? Int.max)
        }
    }

    /// Race up to 6 streams concurrently and return the fastest verified playable stream.
    func raceBestStream(for channel: LiveChannel) async -> (stream: LiveStream, index: Int, verified: Bool)? {
        let ordered = orderedStreams(for: channel)
        guard let first = ordered.first else { return nil }
        if ordered.count == 1 { return (first, 0, false) }

        lock.lock()
        let firstEntry = healthCache[first.url]
        lock.unlock()
        if let e = firstEntry, Date().timeIntervalSince1970 - e.at < 900, e.status == .alive {
            return (first, 0, true)
        }

        let candidates = Array(ordered.prefix(6))
        let winner: LiveStream? = await withTaskGroup(of: (LiveStream, Bool).self) { group in
            for s in candidates {
                group.addTask {
                    let ok = await self.probeOne(s)
                    return (s, ok)
                }
            }
            for await (s, ok) in group {
                if ok {
                    group.cancelAll()
                    return s
                }
            }
            return nil
        }

        let fresh = orderedStreams(for: channel)
        if let w = winner {
            let idx = fresh.firstIndex(where: { $0.url == w.url }) ?? 0
            return (w, idx, true)
        }
        return (fresh.first ?? first, 0, false)
    }

    func probeOne(_ stream: LiveStream) async -> Bool {
        guard let url = URL(string: stream.url) else { return false }
        let start = Date().timeIntervalSince1970
        var req = URLRequest(url: url)
        req.setValue(stream.headers["User-Agent"] ?? "okhttp/3.15", forHTTPHeaderField: "User-Agent")
        for (k, v) in stream.headers where k.lowercased() != "user-agent" {
            req.setValue(v, forHTTPHeaderField: k)
        }
        req.setValue("bytes=0-2047", forHTTPHeaderField: "Range")
        var ok = false
        if let (data, resp) = try? await probeSession.data(for: req),
           let http = resp as? HTTPURLResponse,
           (200..<300).contains(http.statusCode) {
            let ct = (http.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
            if !ct.contains("text/html") && !ct.contains("application/json") && !ct.contains("text/xml") && !data.isEmpty {
                let head = String(data: data.prefix(256), encoding: .isoLatin1)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
                if !head.hasPrefix("<html") && !head.hasPrefix("<!doctype") && !head.hasPrefix("{") {
                    ok = true
                }
            }
        }
        let elapsed = Int((Date().timeIntervalSince1970 - start) * 1000)
        lock.lock()
        healthCache[stream.url] = (ok ? .alive : .dead, elapsed, Date().timeIntervalSince1970)
        lock.unlock()
        return ok
    }

    // MARK: - Live EPG (51zmt primary + 112114 fallback)

    func fetchEpgNowNext(channelName: String) async -> LiveEpgNowNext? {
        let key = Self.epgQueryName(channelName)
        guard !key.isEmpty else { return nil }
        let today = Self.todayString()
        lock.lock()
        let cached = epgCache[key]
        lock.unlock()
        if let c = cached, c.date == today {
            return Self.resolveNowNext(c.programs)
        }

        let enc = key.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? key
        let urls = [
            "http://epg.51zmt.top:8000/api/diyp/?ch=\(enc)&date=\(today)",
            "https://epg.112114.xyz/epginfo?ch=\(enc)&date=\(today)",
        ]
        var programs = [LiveEpgProgram]()
        for rawUrl in urls {
            if let text = try? await fetchText(rawUrl) {
                let parsed = Self.parseDiypJson(text)
                if !parsed.isEmpty { programs = parsed; break }
            }
        }
        lock.lock()
        epgCache[key] = (today, programs)
        lock.unlock()
        return Self.resolveNowNext(programs)
    }

    private static func parseDiypJson(_ raw: String) -> [LiveEpgProgram] {
        guard let data = raw.trimmingCharacters(in: .whitespacesAndNewlines).data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let arr = obj["epg_data"] as? [[String: Any]]
        else { return [] }
        return arr.compactMap { item in
            let start = (item["start"] as? String ?? "").trimmingCharacters(in: .whitespaces)
            let end = (item["end"] as? String ?? "").trimmingCharacters(in: .whitespaces)
            let rawTitle = (item["title"] as? String ?? "").trimmingCharacters(in: .whitespaces)
            let title = rawTitle.replacingOccurrences(of: #"\s*--.*$"#, with: "", options: .regularExpression)
            guard !start.isEmpty, !title.isEmpty else { return nil }
            let sMin = parseMinutes(start)
            var eMin = parseMinutes(end)
            if eMin <= sMin && eMin >= 0 { eMin += 24 * 60 }
            return LiveEpgProgram(start: start, end: end, title: title, startMinutes: sMin, endMinutes: eMin)
        }
    }

    private static func parseMinutes(_ hhmm: String) -> Int {
        let p = hhmm.split(separator: ":")
        guard p.count >= 2, let h = Int(p[0]), let m = Int(p[1]) else { return -1 }
        return h * 60 + m
    }

    private static func resolveNowNext(_ programs: [LiveEpgProgram]) -> LiveEpgNowNext? {
        guard !programs.isEmpty else { return nil }
        let comps = Calendar.current.dateComponents([.hour, .minute], from: Date())
        let nowMin = (comps.hour ?? 0) * 60 + (comps.minute ?? 0)
        for (i, p) in programs.enumerated() where p.startMinutes >= 0 {
            let endMin = p.endMinutes > p.startMinutes ? p.endMinutes : (p.startMinutes + 60)
            if nowMin >= p.startMinutes && nowMin < endMin {
                let next = (i + 1 < programs.count) ? programs[i + 1] : nil
                return LiveEpgNowNext(current: p, next: next)
            }
        }
        if let upcoming = programs.first(where: { $0.startMinutes > nowMin }) {
            return LiveEpgNowNext(current: nil, next: upcoming)
        }
        return nil
    }

    private static func epgQueryName(_ name: String) -> String {
        let norm = normalizeChannelKey(name)
        if norm.hasPrefix("CCTV") { return norm }
        return name
            .replacingOccurrences(of: "高清", with: "")
            .replacingOccurrences(of: "超清", with: "")
            .replacingOccurrences(of: "HD", with: "", options: .caseInsensitive)
            .replacingOccurrences(of: "4K", with: "", options: .caseInsensitive)
            .replacingOccurrences(of: " ", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func todayString() -> String {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "yyyy-MM-dd"
        return df.string(from: Date())
    }

    // MARK: - M3U / TXT Parsing & Smart Merge

    private static let cctvNames: [String: String] = [
        "CCTV1": "CCTV-1 综合", "CCTV2": "CCTV-2 财经", "CCTV3": "CCTV-3 综艺",
        "CCTV4": "CCTV-4 中文国际", "CCTV5": "CCTV-5 体育", "CCTV5+": "CCTV-5+ 体育赛事",
        "CCTV6": "CCTV-6 电影", "CCTV7": "CCTV-7 国防军事", "CCTV8": "CCTV-8 电视剧",
        "CCTV9": "CCTV-9 纪录", "CCTV10": "CCTV-10 科教", "CCTV11": "CCTV-11 戏曲",
        "CCTV12": "CCTV-12 社会与法", "CCTV13": "CCTV-13 新闻", "CCTV14": "CCTV-14 少儿",
        "CCTV15": "CCTV-15 音乐", "CCTV16": "CCTV-16 奥林匹克", "CCTV17": "CCTV-17 农业农村",
        "CCTV4K": "CCTV-4K 超高清", "CCTV8K": "CCTV-8K 超高清",
    ]

    private static let topWeishi = [
        "湖南卫视", "浙江卫视", "江苏卫视", "东方卫视", "北京卫视",
        "深圳卫视", "广东卫视", "山东卫视", "安徽卫视", "四川卫视",
        "天津卫视", "河南卫视", "湖北卫视", "辽宁卫视", "黑龙江卫视",
        "重庆卫视", "江西卫视", "东南卫视", "云南卫视", "贵州卫视",
    ]

    private static let hkKeywords = ["凤凰", "翡翠", "明珠", "澳视", "澳亚", "星空", "华娱", "香港", "澳门", "TVB", "Viu"]
    private static let movieKeywords = ["CHC", "NewTV", "iHOT", "轮播", "影院", "剧场", "电影", "少儿", "动漫", "求索", "纪实"]
    private static let skipGroups = ["更新时间", "关于", "公告", "说明", "免责"]

    static func parse(_ raw: String) -> [LiveGroup] {
        let text = raw.replacingOccurrences(of: "\u{FEFF}", with: "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return [] }
        if text.localizedCaseInsensitiveContains("#EXTM3U") || text.localizedCaseInsensitiveContains("#EXTINF:") {
            return parseM3u(text)
        }
        return parseTxt(text)
    }

    private static func parseM3u(_ text: String) -> [LiveGroup] {
        var groupOrder = [String]()
        var groupMap = [String: [String: [LiveStream]]]()
        var chOrder = [String: [String]]()

        var curName = ""
        var curGroup = "默认频道"
        var pendingHeaders = [String: String]()

        for rawLine in text.components(separatedBy: .newlines) {
            let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if line.isEmpty { continue }
            if line.uppercased().hasPrefix("#EXTINF:") {
                curGroup = extractAttr(line, key: "group-title") ?? "默认频道"
                if curGroup.isEmpty { curGroup = "默认频道" }
                let afterComma = line.split(separator: ",").last.map { String($0).trimmingCharacters(in: .whitespaces) } ?? ""
                curName = afterComma.isEmpty ? (extractAttr(line, key: "tvg-name") ?? "") : afterComma
                pendingHeaders = [:]
            } else if line.uppercased().hasPrefix("#EXTVLCOPT:") {
                let opt = String(line.dropFirst(11)).trimmingCharacters(in: .whitespaces)
                if opt.lowercased().hasPrefix("http-user-agent=") {
                    pendingHeaders["User-Agent"] = String(opt.dropFirst(16))
                } else if opt.lowercased().hasPrefix("http-referrer=") {
                    pendingHeaders["Referer"] = String(opt.dropFirst(14))
                }
            } else if !line.hasPrefix("#") {
                if !curName.isEmpty, let stream = parseStreamUrl(line, extraHeaders: pendingHeaders) {
                    appendStream(group: curGroup, name: curName, stream: stream, groupOrder: &groupOrder, groupMap: &groupMap, chOrder: &chOrder)
                }
                curName = ""
                pendingHeaders = [:]
            }
        }
        return buildGroups(groupOrder: groupOrder, groupMap: groupMap, chOrder: chOrder)
    }

    private static func parseTxt(_ text: String) -> [LiveGroup] {
        var groupOrder = [String]()
        var groupMap = [String: [String: [LiveStream]]]()
        var chOrder = [String: [String]]()
        var curGroup = "默认频道"

        for rawLine in text.components(separatedBy: .newlines) {
            let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if line.isEmpty || line.hasPrefix("#") || line.hasPrefix("//") { continue }
            guard let comma = line.firstIndex(of: ",") else { continue }
            let left = String(line[..<comma]).trimmingCharacters(in: .whitespaces)
            let right = String(line[line.index(after: comma)...]).trimmingCharacters(in: .whitespaces)
            guard !left.isEmpty, !right.isEmpty else { continue }
            if right.lowercased() == "#genre#" {
                curGroup = left
                continue
            }
            for cand in right.split(separator: "#") {
                if let stream = parseStreamUrl(String(cand).trimmingCharacters(in: .whitespaces), extraHeaders: [:]) {
                    appendStream(group: curGroup, name: left, stream: stream, groupOrder: &groupOrder, groupMap: &groupMap, chOrder: &chOrder)
                }
            }
        }
        return buildGroups(groupOrder: groupOrder, groupMap: groupMap, chOrder: chOrder)
    }

    private static func appendStream(
        group: String,
        name: String,
        stream: LiveStream,
        groupOrder: inout [String],
        groupMap: inout [String: [String: [LiveStream]]],
        chOrder: inout [String: [String]]
    ) {
        if groupMap[group] == nil {
            groupOrder.append(group)
            groupMap[group] = [:]
            chOrder[group] = []
        }
        if groupMap[group]?[name] == nil {
            chOrder[group]?.append(name)
            groupMap[group]?[name] = []
        }
        if !(groupMap[group]?[name]?.contains(where: { $0.url == stream.url }) ?? false) {
            groupMap[group]?[name]?.append(stream)
        }
    }

    private static func buildGroups(
        groupOrder: [String],
        groupMap: [String: [String: [LiveStream]]],
        chOrder: [String: [String]]
    ) -> [LiveGroup] {
        groupOrder.compactMap { gName in
            if skipGroups.contains(where: { gName.contains($0) }) { return nil }
            let names = chOrder[gName] ?? []
            let channels: [LiveChannel] = names.compactMap { cName in
                guard let streams = groupMap[gName]?[cName], !streams.isEmpty else { return nil }
                return LiveChannel(name: cName, group: gName, streams: sortStreamsPreferIpv4(streams))
            }
            return channels.isEmpty ? nil : LiveGroup(name: gName, channels: channels)
        }
    }

    private static func parseStreamUrl(_ raw: String, extraHeaders: [String: String]) -> LiveStream? {
        let clean = raw.split(separator: "$", maxSplits: 1).first.map { String($0).trimmingCharacters(in: .whitespaces) } ?? ""
        let parts = clean.split(separator: "|", maxSplits: 1)
        let url = String(parts.first ?? "").trimmingCharacters(in: .whitespaces)
        let lower = url.lowercased()
        guard lower.hasPrefix("http://") || lower.hasPrefix("https://") else { return nil }
        // Exclude private LAN streams that won't work outside local network
        if lower.hasPrefix("http://10.") || lower.hasPrefix("http://192.168.") || lower.hasPrefix("http://127.") { return nil }
        var headers = extraHeaders
        if parts.count > 1 {
            for pair in parts[1].split(separator: "&") {
                let kv = pair.split(separator: "=", maxSplits: 1)
                if kv.count == 2 {
                    headers[String(kv[0]).trimmingCharacters(in: .whitespaces)] = String(kv[1]).trimmingCharacters(in: .whitespaces)
                }
            }
        }
        return LiveStream(url: url, headers: headers)
    }

    private static func extractAttr(_ line: String, key: String) -> String? {
        let pattern = "\(key)\\s*=\\s*\"([^\"]*)\""
        guard let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive),
              let m = regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
              let r = Range(m.range(at: 1), in: line)
        else { return nil }
        return String(line[r]).trimmingCharacters(in: .whitespaces)
    }

    private static func sortStreamsPreferIpv4(_ streams: [LiveStream]) -> [LiveStream] {
        streams.sorted { a, b in
            rankStream(a.url) < rankStream(b.url)
        }
    }

    private static func rankStream(_ url: String) -> Int {
        let u = url.lowercased()
        let isV6 = u.contains("://[")
        let isM3u8 = u.contains(".m3u8")
        if !isV6 && isM3u8 { return 0 }
        if !isV6 { return 1 }
        if isM3u8 { return 2 }
        return 3
    }

    static func mergeAllSourcesSmart(_ sourceLists: [[LiveGroup]]) -> [LiveGroup] {
        final class Bucket {
            let norm: String
            var displayName: String
            var category: String
            var streams: [LiveStream] = []
            init(norm: String, displayName: String, category: String) {
                self.norm = norm; self.displayName = displayName; self.category = category
            }
        }

        var buckets = [String: Bucket]()
        for src in sourceLists {
            for g in src {
                for ch in g.channels {
                    let norm = normalizeChannelKey(ch.name)
                    guard !norm.isEmpty else { continue }
                    let cat = classifyChannel(norm: norm, rawName: ch.name, origGroup: g.name)
                    let display = cctvNames[norm] ?? ch.name.trimmingCharacters(in: .whitespaces)
                    if let existing = buckets[norm] {
                        if existing.category == "其他频道" && cat != "其他频道" { existing.category = cat }
                        if let canonical = cctvNames[norm] { existing.displayName = canonical }
                        for s in ch.streams.prefix(5) where existing.streams.count < 12 {
                            if !existing.streams.contains(where: { $0.url == s.url }) {
                                existing.streams.append(s)
                            }
                        }
                    } else {
                        let b = Bucket(norm: norm, displayName: display, category: cat)
                        for s in ch.streams.prefix(6) where b.streams.count < 12 {
                            if !b.streams.contains(where: { $0.url == s.url }) {
                                b.streams.append(s)
                            }
                        }
                        if !b.streams.isEmpty { buckets[norm] = b }
                    }
                }
            }
        }

        let order = ["央视频道", "卫视频道", "港澳国际", "影视轮播", "地方频道", "其他频道"]
        var byCat = [String: [Bucket]]()
        for o in order { byCat[o] = [] }
        for b in buckets.values { byCat[b.category, default: []].append(b) }

        var result = [LiveGroup]()
        for cat in order {
            guard let list = byCat[cat], !list.isEmpty else { continue }
            let sorted: [Bucket]
            if cat == "央视频道" {
                sorted = list.sorted { a, b in
                    let ra = cctvSortRank(a.norm), rb = cctvSortRank(b.norm)
                    return ra != rb ? ra < rb : a.displayName < b.displayName
                }
            } else if cat == "卫视频道" {
                sorted = list.sorted { a, b in
                    let ia = topWeishi.firstIndex(where: { a.displayName.contains($0) }) ?? 999
                    let ib = topWeishi.firstIndex(where: { b.displayName.contains($0) }) ?? 999
                    if ia != ib { return ia < ib }
                    return a.streams.count > b.streams.count
                }
            } else {
                sorted = list.sorted { $0.streams.count > $1.streams.count }
            }
            let channels = sorted.map { LiveChannel(name: $0.displayName, group: cat, streams: sortStreamsPreferIpv4($0.streams)) }
            result.append(LiveGroup(name: cat, channels: channels))
        }
        return result
    }

    static func normalizeChannelKey(_ name: String) -> String {
        var up = name.uppercased()
        for token in ["高清", "超清", "标清", "FHD", "HD", " ", "-", "_"] {
            up = up.replacingOccurrences(of: token, with: "")
        }
        if up.range(of: #"^CCTV0*5\+.*$"#, options: .regularExpression) != nil { return "CCTV5+" }
        if up.hasPrefix("CCTV4K") { return "CCTV4K" }
        if up.hasPrefix("CCTV8K") { return "CCTV8K" }
        if let regex = try? NSRegularExpression(pattern: #"^CCTV0*([1-9][0-9]?)(?:[^0-9+].*)?$"#),
           let m = regex.firstMatch(in: up, range: NSRange(up.startIndex..., in: up)),
           let r = Range(m.range(at: 1), in: up) {
            return "CCTV\(up[r])"
        }
        return up.replacingOccurrences(of: "4K", with: "").replacingOccurrences(of: "综合", with: "").trimmingCharacters(in: .whitespaces)
    }

    private static func classifyChannel(norm: String, rawName: String, origGroup: String) -> String {
        let up = rawName.uppercased()
        if norm.hasPrefix("CCTV") || up.contains("CGTN") || origGroup.contains("央视") { return "央视频道" }
        if rawName.contains("卫视") || norm.contains("卫视") { return "卫视频道" }
        if hkKeywords.contains(where: { rawName.localizedCaseInsensitiveContains($0) }) || origGroup.contains("港澳") || origGroup.contains("国际") { return "港澳国际" }
        if movieKeywords.contains(where: { rawName.localizedCaseInsensitiveContains($0) }) || origGroup.contains("轮播") || origGroup.contains("影视") || origGroup.contains("电影") { return "影视轮播" }
        if origGroup.contains("地方") || rawName.contains("新闻") || rawName.contains("都市") || rawName.contains("经济") { return "地方频道" }
        return "其他频道"
    }

    private static func cctvSortRank(_ norm: String) -> Int {
        if norm == "CCTV5+" { return 55 }
        if norm == "CCTV4K" { return 400 }
        if norm == "CCTV8K" { return 401 }
        if norm.hasPrefix("CCTV"), let n = Int(norm.dropFirst(4)) { return n * 10 }
        return 900
    }
}
