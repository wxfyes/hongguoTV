// SPDX-License-Identifier: GPL-3.0-only
import Foundation

struct Series: Identifiable, Codable, Hashable {
    let id: String
    let title: String
    let cover: String
    let description: String
    let badge: String
    let tags: String

    init(id: String, title: String, cover: String = "", description: String = "", badge: String = "", tags: String = "") {
        self.id = id
        self.title = title
        self.cover = cover
        self.description = description
        self.badge = badge
        self.tags = tags
    }
}

struct DramaDetail: Hashable {
    let series: Series
    let episodes: [String]
}

struct RelatedWork: Identifiable, Hashable {
    var id: String { series.id }
    let series: Series
    let season: String
    let upcoming: Bool
    let seasonIndex: Int
    let rawTag: String

    var label: String {
        [season, upcoming ? "待上线" : "已上线"].filter { !$0.isEmpty }.joined(separator: " · ")
    }
}

struct Rendition: Hashable {
    let quality: Int
    let codec: String
    let width: Int?
    let height: Int?
    let url: String
    let key: [UInt8]?

    var qualityLabel: String {
        quality > 0 ? "\(quality)P" : "自动"
    }
}

struct StreamInfo: Hashable {
    let url: String
    let key: [UInt8]?
    let quality: String
}

enum FeedChannel: String, CaseIterable, Identifiable {
    case recommend = "推荐"
    case real = "真人剧"
    case ai = "AI 剧"
    case comic = "漫剧"

    var id: String { rawValue }
}

struct DiscoveryFilter: Identifiable, Hashable {
    let id: String
    let label: String
}

struct DiscoveryGroup: Identifiable, Hashable {
    var id: String { type }
    let type: String
    let label: String
    let options: [DiscoveryFilter]
}

struct DiscoveryCursor: Hashable {
    let offset: Int
    let session: String
    let page: Int
}

struct FilteredDiscoveryPage {
    let items: [Series]
    let groups: [DiscoveryGroup]
    let next: DiscoveryCursor?
}

enum RankBoard: String, CaseIterable, Identifiable {
    case all = "综合"
    case real = "真人剧"
    case comic = "漫剧"
    case ai = "AI 剧"

    var id: String { rawValue }

    var route: String {
        switch self {
        case .all: return "hot-drama"
        case .real: return "hot-real-drama"
        case .comic: return "hot-comic-drama"
        case .ai: return "hot-ai-drama"
        }
    }

    var loaderKey: String { "rank_\(route)/page" }
}

struct DanmakuItem: Identifiable, Hashable {
    let id: String
    let text: String
    let timeMs: Int64
    let track: Int
}

struct PublicCommentItem: Identifiable, Hashable {
    let id: String
    let author: String
    let content: String
    let likes: Int
}

struct AccountCredentials: Codable, Hashable {
    let cookie: String
    let deviceId: String
    let installId: String
    let device: [String: String]

    init(cookie: String, deviceId: String = "", installId: String = "", device: [String: String] = [:]) {
        self.cookie = cookie
        self.deviceId = deviceId
        self.installId = installId
        self.device = device
    }
}

struct CloudProfile: Codable, Hashable {
    let id: String
    let nickname: String
}

struct CloudProgress: Identifiable, Hashable {
    var id: String { series.id }
    let series: Series
    let episodeId: String
    let episodeIndex: Int
    let positionMs: Int64
    let durationMs: Int64
    let updatedAt: Int64
}

struct CloudFavorite: Identifiable, Hashable {
    var id: String { series.id }
    let series: Series
    let collectedAt: Int64
}

struct WatchHistoryEntry: Identifiable, Codable, Hashable {
    var id: String { series.id }
    let series: Series
    let episodeIndex: Int
    let episodeCount: Int
    let positionMs: Int64
    let durationMs: Int64
    let updatedAt: Int64
}

enum MainTab: String, CaseIterable, Identifiable, Codable {
    case drama = "短剧"
    case vod = "影视"
    case live = "直播"
    case search = "搜索"
    case account = "我的"

    var id: String { rawValue }

    var systemImage: String {
        switch self {
        case .drama: return "flame.fill"
        case .vod: return "film.fill"
        case .live: return "tv.fill"
        case .search: return "magnifyingglass"
        case .account: return "person.crop.circle.fill"
        }
    }
}

struct AppSettings: Codable, Hashable {
    var maxQuality: Int = 1080
    var playbackRate: Float = 1.0
    var showDanmaku: Bool = true
    var autoPlayNextDrama: Bool = true
    var fillPortraitScreen: Bool = true
    var startTab: String = MainTab.drama.rawValue

    init(
        maxQuality: Int = 1080,
        playbackRate: Float = 1.0,
        showDanmaku: Bool = true,
        autoPlayNextDrama: Bool = true,
        fillPortraitScreen: Bool = true,
        startTab: String = MainTab.drama.rawValue
    ) {
        self.maxQuality = maxQuality
        self.playbackRate = playbackRate
        self.showDanmaku = showDanmaku
        self.autoPlayNextDrama = autoPlayNextDrama
        self.fillPortraitScreen = fillPortraitScreen
        self.startTab = startTab
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        maxQuality = (try? c.decodeIfPresent(Int.self, forKey: .maxQuality)) ?? 1080
        playbackRate = (try? c.decodeIfPresent(Float.self, forKey: .playbackRate)) ?? 1.0
        showDanmaku = (try? c.decodeIfPresent(Bool.self, forKey: .showDanmaku)) ?? true
        autoPlayNextDrama = (try? c.decodeIfPresent(Bool.self, forKey: .autoPlayNextDrama)) ?? true
        fillPortraitScreen = (try? c.decodeIfPresent(Bool.self, forKey: .fillPortraitScreen)) ?? true
        startTab = (try? c.decodeIfPresent(String.self, forKey: .startTab)) ?? MainTab.drama.rawValue
    }
}

enum NextDramaPick: Hashable {
    case nextSeason(Series, String)
    case similar(Series, String)
}

struct IOSUpdateInfo: Identifiable {
    var id: String { version }
    let version: String
    let tag: String
    let ipaName: String
    let ipaUrl: String
    let acceleratedUrl: String
    let sizeBytes: Int64
    let notes: String
}

enum URLSanitizer {
    static func clean(_ s: String) -> String {
        s.replacingOccurrences(of: "\\/", with: "/")
            .replacingOccurrences(of: "\\u002F", with: "/", options: .caseInsensitive)
            .replacingOccurrences(of: "\\u0026", with: "&")
            .replacingOccurrences(of: "&amp;", with: "&")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func normalizeCover(_ s: String) -> String {
        let cleaned = clean(s)
        // iOS natively decodes HEIC, but rewriting to jpeg avoids occasional CDN sign quirks
        if cleaned.contains("-reading-sign.fqnovelpic.com/"),
           let range = cleaned.range(of: ".heic", options: .caseInsensitive) {
            var rewritten = cleaned
            rewritten.replaceSubrange(range, with: ".jpeg")
            rewritten = rewritten
                .replacingOccurrences(of: "p3-reading-sign.fqnovelpic.com", with: "p3-novel.byteimg.com")
                .replacingOccurrences(of: "p6-reading-sign.fqnovelpic.com", with: "p6-novel.byteimg.com")
            return rewritten
        }
        return cleaned
    }
}
