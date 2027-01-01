// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import SwiftUI

struct PlaybackLaunch: Identifiable {
    let id = UUID()
    let detail: DramaDetail
    let startIndex: Int
    let startPositionMs: Int64
    let related: [RelatedWork]
}

@MainActor
final class AppState: ObservableObject {
    @Published var selectedTab: MainTab = .drama

    // MARK: - Feed
    @Published var feedChannel: FeedChannel = .recommend
    @Published var feedItems: [Series] = []
    @Published var feedLoading = false
    @Published var feedLoadingMore = false
    @Published var feedHasMore = true
    @Published var feedError: String?

    // MARK: - Discover & Rank
    @Published var discoverGroups: [DiscoveryGroup] = []
    @Published var discoverSelection: [String: String] = [:]
    @Published var discoverItems: [Series] = []
    @Published var discoverCursor: DiscoveryCursor?
    @Published var discoverLoading = false
    @Published var discoverError: String?

    @Published var rankBoard: RankBoard = .all
    @Published var rankItems: [Series] = []
    @Published var rankPage = 1
    @Published var rankHasMore = true
    @Published var rankLoading = false
    @Published var rankError: String?

    // MARK: - Search
    @Published var searchQuery = ""
    @Published var searchSuggestions: [String] = []
    @Published var searchHistory: [String] = []
    @Published var searchItems: [Series] = []
    @Published var searchPage = 1
    @Published var searchHasMore = false
    @Published var searchLoading = false
    @Published var searchError: String?

    // MARK: - Account & Local Library
    @Published var credentials: AccountCredentials?
    @Published var cloudProfile: CloudProfile?
    @Published var cloudFavorites: [CloudFavorite] = []
    @Published var cloudHistory: [CloudProgress] = []
    @Published var localHistory: [WatchHistoryEntry] = []
    @Published var localFavorites: [Series] = []
    @Published var settings: AppSettings = LocalStore.shared.loadSettings()
    @Published var syncingCloud = false

    // MARK: - Navigation & Playback
    @Published var activeDetailSeries: Series?
    @Published var activePlayback: PlaybackLaunch?
    @Published var toastMessage: String?
    @Published var updateInfo: IOSUpdateInfo?
    @Published var checkingUpdate = false

    private var toastTask: Task<Void, Never>?

    init() {
        let loadedSettings = LocalStore.shared.loadSettings()
        self.settings = loadedSettings
        self.selectedTab = MainTab(rawValue: loadedSettings.startTab) ?? .drama
        self.credentials = LocalStore.shared.loadCredentials()
        self.cloudProfile = LocalStore.shared.loadProfile()
        self.localHistory = LocalStore.shared.loadHistory()
        self.localFavorites = LocalStore.shared.loadFavorites()
        self.searchHistory = LocalStore.shared.loadSearchHistory()
    }

    func showToast(_ message: String) {
        toastTask?.cancel()
        toastMessage = message
        toastTask = Task {
            try? await Task.sleep(nanoseconds: 2_400_000_000)
            if !Task.isCancelled { toastMessage = nil }
        }
    }

    func refreshLocalLibrary() {
        localHistory = LocalStore.shared.loadHistory()
        localFavorites = LocalStore.shared.loadFavorites()
        searchHistory = LocalStore.shared.loadSearchHistory()
    }

    func updateSettings(_ mutate: (inout AppSettings) -> Void) {
        var next = settings
        mutate(&next)
        settings = next
        LocalStore.shared.saveSettings(next)
    }

    // MARK: - Feed Actions

    func ensureFeedLoaded() async {
        if feedItems.isEmpty && !feedLoading {
            await loadFeed(reset: true)
        }
    }

    func selectFeedChannel(_ ch: FeedChannel) async {
        if feedChannel == ch && !feedItems.isEmpty { return }
        feedChannel = ch
        await loadFeed(reset: true)
    }

    func loadFeed(reset: Bool) async {
        if reset {
            feedLoading = true
            feedError = nil
        } else {
            if feedLoading || feedLoadingMore || !feedHasMore { return }
            feedLoadingMore = true
        }
        do {
            let res = try await HongguoAPI.shared.fetchFeed(channel: feedChannel, account: credentials, reset: reset)
            if reset {
                feedItems = res.items
            } else {
                let existing = Set(feedItems.map(\.id))
                feedItems.append(contentsOf: res.items.filter { !existing.contains($0.id) })
            }
            feedHasMore = res.hasMore
            feedError = nil
        } catch {
            if reset && feedItems.isEmpty {
                feedError = error.localizedDescription
            } else {
                showToast(error.localizedDescription)
            }
        }
        feedLoading = false
        feedLoadingMore = false
    }

    // MARK: - Discover Actions

    func ensureDiscoverLoaded() async {
        if discoverItems.isEmpty && !discoverLoading {
            await loadDiscover(reset: true)
        }
    }

    func chooseDiscoverFilter(type: String, id: String) async {
        if type == "genre" {
            discoverSelection = id.isEmpty ? [:] : ["genre": id]
        } else if id.isEmpty {
            discoverSelection.removeValue(forKey: type)
        } else {
            discoverSelection[type] = id
        }
        await loadDiscover(reset: true)
    }

    func loadDiscover(reset: Bool) async {
        if discoverLoading { return }
        if !reset && discoverCursor == nil { return }
        discoverLoading = true
        if reset { discoverError = nil }
        do {
            let page = try await HongguoAPI.shared.fetchDiscovery(
                selection: discoverSelection,
                cursor: reset ? nil : discoverCursor
            )
            if reset {
                discoverItems = page.items
                if !page.groups.isEmpty { discoverGroups = page.groups }
            } else {
                let existing = Set(discoverItems.map(\.id))
                discoverItems.append(contentsOf: page.items.filter { !existing.contains($0.id) })
            }
            discoverCursor = page.next
        } catch {
            if reset { discoverError = error.localizedDescription }
            else { showToast(error.localizedDescription) }
        }
        discoverLoading = false
    }

    // MARK: - Rank Actions

    func ensureRankLoaded() async {
        if rankItems.isEmpty && !rankLoading {
            await loadRank(reset: true)
        }
    }

    func selectRankBoard(_ board: RankBoard) async {
        if rankBoard == board && !rankItems.isEmpty { return }
        rankBoard = board
        await loadRank(reset: true)
    }

    func loadRank(reset: Bool) async {
        if rankLoading { return }
        if !reset && !rankHasMore { return }
        rankLoading = true
        if reset {
            rankPage = 1
            rankError = nil
        }
        let targetPage = reset ? 1 : (rankPage + 1)
        do {
            let res = try await HongguoAPI.shared.fetchRank(board: rankBoard, page: targetPage)
            if reset {
                rankItems = res.items
            } else {
                let existing = Set(rankItems.map(\.id))
                rankItems.append(contentsOf: res.items.filter { !existing.contains($0.id) })
            }
            rankPage = targetPage
            rankHasMore = res.hasMore
        } catch {
            if reset { rankError = error.localizedDescription }
            else { showToast(error.localizedDescription) }
        }
        rankLoading = false
    }

    // MARK: - Search Actions

    func updateSuggestions(for query: String) async {
        let clean = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty {
            searchSuggestions = []
            return
        }
        if let list = try? await HongguoAPI.shared.fetchSearchSuggestions(keyword: clean) {
            if searchQuery.trimmingCharacters(in: .whitespacesAndNewlines) == clean {
                searchSuggestions = list
            }
        }
    }

    func performSearch(keyword: String? = nil, reset: Bool = true) async {
        let kw = (keyword ?? searchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !kw.isEmpty else { return }
        searchQuery = kw
        searchSuggestions = []
        if reset {
            LocalStore.shared.addSearchHistory(kw)
            searchHistory = LocalStore.shared.loadSearchHistory()
            searchPage = 1
            searchError = nil
            searchItems = []
        } else if searchLoading || !searchHasMore {
            return
        }
        searchLoading = true
        let target = reset ? 1 : (searchPage + 1)
        do {
            let res = try await HongguoAPI.shared.search(keyword: kw, page: target)
            if reset {
                searchItems = res.items
            } else {
                let existing = Set(searchItems.map(\.id))
                searchItems.append(contentsOf: res.items.filter { !existing.contains($0.id) })
            }
            searchPage = target
            searchHasMore = res.hasMore
            if reset && searchItems.isEmpty {
                searchError = "未找到「\(kw)」相关短剧，换个关键词试试"
            }
        } catch {
            if reset { searchError = error.localizedDescription }
            else { showToast(error.localizedDescription) }
        }
        searchLoading = false
    }

    // MARK: - Playback & Favorites

    func startPlayback(detail: DramaDetail, episodeIndex: Int, positionMs: Int64 = 0, related: [RelatedWork] = []) {
        let safeIdx = max(0, min(episodeIndex, max(0, detail.episodes.count - 1)))
        activePlayback = PlaybackLaunch(detail: detail, startIndex: safeIdx, startPositionMs: positionMs, related: related)
    }

    func toggleFavorite(_ series: Series) {
        let added = LocalStore.shared.toggleFavorite(series)
        localFavorites = LocalStore.shared.loadFavorites()
        showToast(added ? "已加入收藏" : "已取消收藏")
        if let creds = credentials {
            Task {
                _ = try? await CloudAccountClient.shared.setFavorite(creds, seriesId: series.id, add: added)
                await syncCloudAccount()
            }
        }
    }

    func isFavorite(_ seriesId: String) -> Bool {
        localFavorites.contains(where: { $0.id == seriesId }) ||
            cloudFavorites.contains(where: { $0.series.id == seriesId })
    }

    // MARK: - Cloud Account Sync

    func completeLogin(credentials: AccountCredentials) async {
        self.credentials = credentials
        LocalStore.shared.saveCredentials(credentials)
        await syncCloudAccount()
    }

    func logout() {
        credentials = nil
        cloudProfile = nil
        cloudFavorites = []
        cloudHistory = []
        LocalStore.shared.saveCredentials(nil)
        LocalStore.shared.saveProfile(nil)
        showToast("已退出红果账号")
    }

    func syncCloudAccount() async {
        guard let creds = credentials else { return }
        syncingCloud = true
        do {
            let profile = try await CloudAccountClient.shared.fetchProfile(creds)
            cloudProfile = profile
            LocalStore.shared.saveProfile(profile)
            async let favs = CloudAccountClient.shared.fetchFavorites(creds)
            async let hist = CloudAccountClient.shared.fetchHistory(creds)
            cloudFavorites = (try? await favs) ?? cloudFavorites
            cloudHistory = (try? await hist) ?? cloudHistory
            showToast("云端数据同步成功")
        } catch {
            showToast(error.localizedDescription)
        }
        syncingCloud = false
    }

    func checkForUpdates(silent: Bool = false) async {
        checkingUpdate = true
        let info = await IOSUpdater.checkUpdate()
        checkingUpdate = false
        if let info = info {
            updateInfo = info
        } else if !silent {
            showToast("当前已是最新版本 v\(IOSUpdater.currentVersion)")
        }
    }
}
