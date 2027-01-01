// SPDX-License-Identifier: GPL-3.0-only
import Foundation

final class LocalStore {
    static let shared = LocalStore()
    private let defaults = UserDefaults.standard

    private let historyKey = "hongguo.ios.history.v1"
    private let favoritesKey = "hongguo.ios.favorites.v1"
    private let searchHistoryKey = "hongguo.ios.search_history.v1"
    private let settingsKey = "hongguo.ios.settings.v1"
    private let credentialsKey = "hongguo.ios.account_credentials.v1"
    private let profileKey = "hongguo.ios.account_profile.v1"

    func loadHistory() -> [WatchHistoryEntry] {
        guard let data = defaults.data(forKey: historyKey),
              let list = try? JSONDecoder().decode([WatchHistoryEntry].self, from: data)
        else { return [] }
        return list.sorted { $0.updatedAt > $1.updatedAt }
    }

    func saveHistory(_ entry: WatchHistoryEntry) {
        var list = loadHistory().filter { $0.series.id != entry.series.id }
        list.insert(entry, at: 0)
        if list.count > 100 { list = Array(list.prefix(100)) }
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: historyKey)
        }
    }

    func historyFor(_ seriesId: String) -> WatchHistoryEntry? {
        loadHistory().first { $0.series.id == seriesId }
    }

    func loadFavorites() -> [Series] {
        guard let data = defaults.data(forKey: favoritesKey),
              let list = try? JSONDecoder().decode([Series].self, from: data)
        else { return [] }
        return list
    }

    func isFavorite(_ seriesId: String) -> Bool {
        loadFavorites().contains { $0.id == seriesId }
    }

    @discardableResult
    func toggleFavorite(_ series: Series) -> Bool {
        var list = loadFavorites()
        if let idx = list.firstIndex(where: { $0.id == series.id }) {
            list.remove(at: idx)
            if let data = try? JSONEncoder().encode(list) { defaults.set(data, forKey: favoritesKey) }
            return false
        } else {
            list.insert(series, at: 0)
            if list.count > 200 { list = Array(list.prefix(200)) }
            if let data = try? JSONEncoder().encode(list) { defaults.set(data, forKey: favoritesKey) }
            return true
        }
    }

    func loadSearchHistory() -> [String] {
        defaults.stringArray(forKey: searchHistoryKey) ?? []
    }

    func addSearchHistory(_ keyword: String) {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        var list = loadSearchHistory().filter { $0 != clean }
        list.insert(clean, at: 0)
        if list.count > 16 { list = Array(list.prefix(16)) }
        defaults.set(list, forKey: searchHistoryKey)
    }

    func clearSearchHistory() {
        defaults.removeObject(forKey: searchHistoryKey)
    }

    func loadSettings() -> AppSettings {
        guard let data = defaults.data(forKey: settingsKey),
              let s = try? JSONDecoder().decode(AppSettings.self, from: data)
        else { return AppSettings() }
        return s
    }

    func saveSettings(_ settings: AppSettings) {
        if let data = try? JSONEncoder().encode(settings) {
            defaults.set(data, forKey: settingsKey)
        }
    }

    func loadCredentials() -> AccountCredentials? {
        guard let data = defaults.data(forKey: credentialsKey) else { return nil }
        return try? JSONDecoder().decode(AccountCredentials.self, from: data)
    }

    func saveCredentials(_ creds: AccountCredentials?) {
        if let c = creds, let data = try? JSONEncoder().encode(c) {
            defaults.set(data, forKey: credentialsKey)
        } else {
            defaults.removeObject(forKey: credentialsKey)
        }
    }

    func loadProfile() -> CloudProfile? {
        guard let data = defaults.data(forKey: profileKey) else { return nil }
        return try? JSONDecoder().decode(CloudProfile.self, from: data)
    }

    func saveProfile(_ profile: CloudProfile?) {
        if let p = profile, let data = try? JSONEncoder().encode(p) {
            defaults.set(data, forKey: profileKey)
        } else {
            defaults.removeObject(forKey: profileKey)
        }
    }
}

/// Resolves next season seamlessly when a series finishes, or falls back to a similar-genre series.
enum NextDramaResolver {
    private static let cnDigits: [Character: Int] = [
        "零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
        "五": 5, "六": 6, "七": 7, "八": 8, "九": 9,
    ]

    static func parseSeason(_ title: String) -> (stem: String, number: Int)? {
        let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let regex = try? NSRegularExpression(pattern: "第?([0-9零〇一二两三四五六七八九十百]+)季(?:完结篇|完結篇)?$"),
              let match = regex.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)),
              let fullRange = Range(match.range, in: trimmed),
              let numRange = Range(match.range(at: 1), in: trimmed)
        else { return nil }
        let numStr = String(trimmed[numRange])
        guard let num = parseChineseOrArabic(numStr) else { return nil }
        let stem = normalizeStem(String(trimmed[..<fullRange.lowerBound]))
        return (stem, num)
    }

    private static func parseChineseOrArabic(_ s: String) -> Int? {
        if let n = Int(s) { return n > 0 ? n : nil }
        var total = 0
        var digit = 0
        for ch in s {
            if ch == "十" || ch == "百" {
                total += max(1, digit) * (ch == "十" ? 10 : 100)
                digit = 0
            } else if let v = cnDigits[ch] {
                digit = v
            } else {
                return nil
            }
        }
        return (total + digit) > 0 ? (total + digit) : nil
    }

    private static func normalizeStem(_ s: String) -> String {
        s.unicodeScalars.filter { CharacterSet.alphanumerics.contains($0) }.map(String.init).joined()
    }

    static func pickNext(current: Series, related: [RelatedWork], recentPool: [Series]) -> NextDramaPick? {
        let parsed = parseSeason(current.title)
        let currentStem = parsed?.stem ?? normalizeStem(current.title)
        let currentSeason = parsed?.number ?? 1

        // 1. Exact next season from related works
        for r in related where !r.upcoming && r.series.id != current.id {
            let p = parseSeason(r.series.title)
            let idx = r.seasonIndex > 0 ? r.seasonIndex : (p?.number ?? 0)
            let stem = p?.stem ?? normalizeStem(r.series.title)
            if idx == currentSeason + 1 && !currentStem.isEmpty && stem == currentStem {
                return .nextSeason(r.series, "自动连播下一季：\(r.series.title)")
            }
        }
        // 2. Any later season or related playable work
        if let rel = related.first(where: { !$0.upcoming && $0.series.id != current.id }) {
            return .similar(rel.series, "自动续播相关好剧：\(rel.series.title)")
        }
        // 3. Similar genre from current feed pool
        let curTags = Set(current.tags.components(separatedBy: " · ").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty })
        if !curTags.isEmpty {
            let scored = recentPool
                .filter { $0.id != current.id }
                .map { s -> (Series, Int) in
                    let tags = Set(s.tags.components(separatedBy: " · ").map { $0.trimmingCharacters(in: .whitespaces) })
                    return (s, curTags.intersection(tags).count)
                }
                .filter { $0.1 > 0 }
                .sorted { $0.1 > $1.1 }
            if let best = scored.first?.0 {
                return .similar(best, "自动续播相似题材：\(best.title)")
            }
        }
        if let any = recentPool.first(where: { $0.id != current.id }) {
            return .similar(any, "自动续播推荐短剧：\(any.title)")
        }
        return nil
    }
}

enum IOSUpdater {
    static let currentVersion: String =
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "1.0.0"

    private static let manifestURLs = [
        "https://gh-proxy.org/https://github.com/wxfyes/hongguoTV/releases/download/ios-latest/ios-update.json",
        "https://github.com/wxfyes/hongguoTV/releases/download/ios-latest/ios-update.json",
    ]

    static func checkUpdate() async -> IOSUpdateInfo? {
        for rawUrl in manifestURLs {
            guard let url = URL(string: rawUrl) else { continue }
            var req = URLRequest(url: url)
            req.timeoutInterval = 10
            guard let (data, resp) = try? await URLSession.shared.data(for: req),
                  let http = resp as? HTTPURLResponse,
                  (200..<300).contains(http.statusCode),
                  let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
            else { continue }
            let ver = HongguoAPI.str(json["version"])
            let tag = HongguoAPI.str(json["tag"])
            let name = HongguoAPI.str(json["ipaName"])
            let ipaUrl = HongguoAPI.str(json["ipaUrl"])
            let size = HongguoAPI.int64Val(json["sizeBytes"]) ?? 0
            let notes = HongguoAPI.str(json["notes"])
            guard !ver.isEmpty, !ipaUrl.isEmpty else { continue }
            if compareVersions(ver, currentVersion) > 0 {
                return IOSUpdateInfo(
                    version: ver,
                    tag: tag,
                    ipaName: name,
                    ipaUrl: ipaUrl,
                    acceleratedUrl: "https://gh-proxy.org/\(ipaUrl)",
                    sizeBytes: size,
                    notes: notes
                )
            }
            return nil
        }
        return nil
    }

    static func compareVersions(_ a: String, _ b: String) -> Int {
        let pa = a.split(separator: ".").compactMap { Int($0) }
        let pb = b.split(separator: ".").compactMap { Int($0) }
        let n = max(pa.count, pb.count)
        for i in 0..<n {
            let va = i < pa.count ? pa[i] : 0
            let vb = i < pb.count ? pb[i] : 0
            if va != vb { return va < vb ? -1 : 1 }
        }
        return 0
    }
}
