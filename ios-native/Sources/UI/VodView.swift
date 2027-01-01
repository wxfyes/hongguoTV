// SPDX-License-Identifier: GPL-3.0-only
// Native iOS VOD Hall + History/Favorites + Add Source + Ad-Stripped AVPlayer with Intro/Outro Skip & PiP
import AVFoundation
import AVKit
import SwiftUI

@MainActor
final class VodViewModel: ObservableObject {
    @Published var sites: [VodSite] = VodStore.shared.loadAllSites()
    @Published var selectedSite: VodSite = VodStore.shared.loadAllSites().first ?? VodStore.defaultSites[0]
    @Published var categories: [VodCategory] = []
    @Published var selectedCategoryId = ""
    @Published var items: [VodItem] = []
    @Published var page = 1
    @Published var hasMore = false
    @Published var loading = false
    @Published var error: String?
    @Published var history: [VodHistoryEntry] = VodStore.shared.loadHistory()
    @Published var favorites: [VodFavoriteEntry] = VodStore.shared.loadFavorites()
    @Published var activePlayItem: VodItem?

    func refreshLibrary() {
        sites = VodStore.shared.loadAllSites()
        history = VodStore.shared.loadHistory()
        favorites = VodStore.shared.loadFavorites()
    }

    func ensureLoaded() async {
        if items.isEmpty && !loading {
            await loadSite(selectedSite)
        }
    }

    func loadSite(_ site: VodSite) async {
        selectedSite = site
        selectedCategoryId = ""
        categories = []
        items = []
        page = 1
        hasMore = false
        loading = true
        error = nil
        do {
            let res = try await MacCmsClient.shared.fetchHome(site: site)
            categories = res.categories
            items = res.items
            page = res.page
            hasMore = res.hasMore
            if items.isEmpty { error = "该站点暂无返回影片，请切换其他影视站" }
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }

    func selectCategory(_ tid: String) async {
        selectedCategoryId = tid
        items = []
        page = 1
        hasMore = false
        loading = true
        error = nil
        do {
            let res = try await MacCmsClient.shared.fetchCategory(site: selectedSite, tid: tid, page: 1)
            items = res.items
            page = res.page
            hasMore = res.hasMore
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }

    func loadMore() async {
        guard !loading, hasMore else { return }
        loading = true
        let nextPage = page + 1
        do {
            let res = try await MacCmsClient.shared.fetchCategory(site: selectedSite, tid: selectedCategoryId, page: nextPage)
            let existing = Set(items.map(\.uniqueKey))
            items.append(contentsOf: res.items.filter { !existing.contains($0.uniqueKey) })
            page = res.page
            hasMore = res.hasMore
        } catch {
            // ignore silent pagination error
        }
        loading = false
    }

    func siteForKey(_ key: String) -> VodSite {
        sites.first(where: { $0.key == key }) ?? selectedSite
    }
}

struct VodView: View {
    @EnvironmentObject var appState: AppState
    @StateObject private var vm = VodViewModel()

    @State private var sectionTab = 0 // 0=大厅, 1=历史, 2=收藏
    @State private var showSitePicker = false
    @State private var showAddSource = false

    private let columns = [
        GridItem(.flexible(), spacing: 10),
        GridItem(.flexible(), spacing: 10),
        GridItem(.flexible(), spacing: 10),
    ]

    var body: some View {
        VStack(spacing: 0) {
            // Top bar: site switcher + add source + refresh
            HStack(spacing: 10) {
                Button {
                    showSitePicker = true
                } label: {
                    HStack(spacing: 5) {
                        Text(vm.selectedSite.name)
                            .font(.subheadline.weight(.bold))
                            .foregroundColor(.white)
                            .lineLimit(1)
                        Image(systemName: "chevron.down")
                            .font(.caption2.weight(.bold))
                            .foregroundColor(CinemaTheme.gold)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(CinemaTheme.surface)
                    .clipShape(Capsule())
                    .overlay(Capsule().stroke(CinemaTheme.border, lineWidth: 1))
                }

                Spacer()

                Button { showAddSource = true } label: {
                    Image(systemName: "plus.circle")
                        .font(.title3)
                        .foregroundColor(CinemaTheme.gold)
                }

                Button {
                    Task { await vm.loadSite(vm.selectedSite) }
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.body)
                        .foregroundColor(CinemaTheme.textSecondary)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
            .background(CinemaTheme.bg)

            // Sub tabs: Hall / History / Favorites
            HStack(spacing: 8) {
                subTabButton("影视大厅", tag: 0)
                subTabButton("观看历史 (\(vm.history.count))", tag: 1)
                subTabButton("影视收藏 (\(vm.favorites.count))", tag: 2)
                Spacer()
            }
            .padding(.horizontal, 14)
            .padding(.bottom, 8)

            if sectionTab == 0 {
                hallContent
            } else if sectionTab == 1 {
                historyContent
            } else {
                favoritesContent
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationBarHidden(true)
        .task { await vm.ensureLoaded() }
        .onAppear { vm.refreshLibrary() }
        .sheet(isPresented: $showSitePicker) { sitePickerSheet }
        .sheet(isPresented: $showAddSource) { addSourceSheet }
        .fullScreenCover(item: $vm.activePlayItem, onDismiss: { vm.refreshLibrary() }) { item in
            VodPlayerView(site: vm.siteForKey(item.siteKey), item: item)
                .environmentObject(appState)
        }
    }

    private func subTabButton(_ title: String, tag: Int) -> some View {
        let sel = sectionTab == tag
        return Button {
            sectionTab = tag
        } label: {
            Text(title)
                .font(.caption.weight(sel ? .semibold : .regular))
                .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(sel ? CinemaTheme.accent : CinemaTheme.surface)
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    private var hallContent: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                // Recent history strip
                if !vm.history.isEmpty {
                    Text("最近观看")
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(vm.history.prefix(10)) { h in
                                Button {
                                    vm.activePlayItem = VodItem(
                                        id: h.vodId,
                                        title: h.title,
                                        cover: h.cover,
                                        remarks: h.episodeName,
                                        siteKey: h.siteKey,
                                        siteName: h.siteName
                                    )
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        PosterImage(urlString: h.cover, badge: h.episodeName)
                                            .frame(width: 96)
                                        Text(h.title)
                                            .font(.caption2.weight(.medium))
                                            .foregroundColor(.white)
                                            .lineLimit(1)
                                            .frame(width: 96, alignment: .leading)
                                    }
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 14)
                    }
                }

                // Category chips
                if !vm.categories.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            categoryChip("最新更新", id: "")
                            ForEach(vm.categories) { cat in
                                categoryChip(cat.name, id: cat.id)
                            }
                        }
                        .padding(.horizontal, 14)
                    }
                }

                if vm.loading && vm.items.isEmpty {
                    ProgressView("正在拉取影视库…")
                        .tint(CinemaTheme.accent)
                        .frame(maxWidth: .infinity)
                        .padding(.top, 60)
                } else if let err = vm.error, vm.items.isEmpty {
                    ErrorRetryView(message: err) {
                        Task { await vm.loadSite(vm.selectedSite) }
                    }
                    .frame(height: 240)
                } else {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(vm.items) { item in
                            Button {
                                vm.activePlayItem = item
                            } label: {
                                VStack(alignment: .leading, spacing: 5) {
                                    PosterImage(urlString: item.cover, badge: item.remarks)
                                    Text(item.title)
                                        .font(.caption.weight(.medium))
                                        .foregroundColor(.white)
                                        .lineLimit(1)
                                }
                            }
                            .buttonStyle(.plain)
                            .onAppear {
                                if item.id == vm.items.last?.id {
                                    Task { await vm.loadMore() }
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 14)

                    if vm.loading {
                        ProgressView().tint(CinemaTheme.accent).frame(maxWidth: .infinity).padding()
                    }
                }
            }
            .padding(.bottom, 20)
        }
        .refreshable { await vm.loadSite(vm.selectedSite) }
    }

    private func categoryChip(_ label: String, id: String) -> some View {
        let sel = vm.selectedCategoryId == id
        return Button {
            Task { await vm.selectCategory(id) }
        } label: {
            Text(label)
                .font(.caption.weight(sel ? .semibold : .regular))
                .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                .padding(.horizontal, 11)
                .padding(.vertical, 6)
                .background(sel ? CinemaTheme.accent : CinemaTheme.elevated)
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    private var historyContent: some View {
        ScrollView {
            if vm.history.isEmpty {
                Text("暂无影视观看记录")
                    .font(.subheadline)
                    .foregroundColor(CinemaTheme.textMuted)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
            } else {
                LazyVStack(spacing: 10) {
                    ForEach(vm.history) { h in
                        Button {
                            vm.activePlayItem = VodItem(
                                id: h.vodId, title: h.title, cover: h.cover,
                                remarks: h.episodeName, siteKey: h.siteKey, siteName: h.siteName
                            )
                        } label: {
                            HStack(spacing: 12) {
                                PosterImage(urlString: h.cover).frame(width: 58)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(h.title).font(.subheadline.weight(.semibold)).foregroundColor(.white).lineLimit(1)
                                    Text("\(h.siteName) · \(h.episodeName)")
                                        .font(.caption).foregroundColor(CinemaTheme.gold)
                                    Text("已播 \(formatTimeMs(h.positionMs)) / \(formatTimeMs(h.durationMs))")
                                        .font(.caption2).foregroundColor(CinemaTheme.textSecondary)
                                }
                                Spacer()
                                Image(systemName: "play.circle.fill").font(.title3).foregroundColor(CinemaTheme.accent)
                            }
                            .padding(10)
                            .background(CinemaTheme.surface)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(14)
            }
        }
    }

    private var favoritesContent: some View {
        ScrollView {
            if vm.favorites.isEmpty {
                Text("暂无影视收藏")
                    .font(.subheadline)
                    .foregroundColor(CinemaTheme.textMuted)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
            } else {
                LazyVGrid(columns: columns, spacing: 14) {
                    ForEach(vm.favorites) { f in
                        Button {
                            vm.activePlayItem = VodItem(
                                id: f.vodId, title: f.title, cover: f.cover,
                                remarks: f.remarks, siteKey: f.siteKey, siteName: f.siteName
                            )
                        } label: {
                            VStack(alignment: .leading, spacing: 5) {
                                PosterImage(urlString: f.cover, badge: f.remarks)
                                Text(f.title).font(.caption.weight(.medium)).foregroundColor(.white).lineLimit(1)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(14)
            }
        }
    }

    private var sitePickerSheet: some View {
        NavigationView {
            List {
                ForEach(vm.sites) { s in
                    HStack {
                        Button {
                            showSitePicker = false
                            Task { await vm.loadSite(s) }
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(s.name).foregroundColor(.white)
                                    Text(s.api).font(.caption2).foregroundColor(CinemaTheme.textMuted).lineLimit(1)
                                }
                                Spacer()
                                if s.key == vm.selectedSite.key {
                                    Image(systemName: "checkmark").foregroundColor(CinemaTheme.accent)
                                }
                            }
                        }
                        if s.isCustom {
                            Button(role: .destructive) {
                                VodStore.shared.removeCustomSite(key: s.key)
                                vm.refreshLibrary()
                            } label: {
                                Image(systemName: "trash").foregroundColor(CinemaTheme.accent)
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                    .listRowBackground(CinemaTheme.surface)
                }
            }
            .listStyle(.plain)
            .background(CinemaTheme.bg)
            .navigationTitle("切换影视站点 (\(vm.sites.count))")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showSitePicker = false }
                }
            }
        }
    }

    private var addSourceSheet: some View {
        VodAddSourceSheet { imported, skipped in
            VodStore.shared.addCustomSites(imported)
            vm.refreshLibrary()
            if let first = imported.first {
                Task { await vm.loadSite(first) }
            }
            let note = skipped > 0 ? "（跳过 \(skipped) 个非 JSON 站）" : ""
            appState.showToast("已导入 \(imported.count) 个影视站\(note)")
        }
    }
}

private struct VodAddSourceSheet: View {
    @Environment(\.dismiss) private var dismiss
    let onImported: ([VodSite], Int) -> Void

    @State private var name = ""
    @State private var url = ""
    @State private var importing = false
    @State private var errorText: String?

    var body: some View {
        NavigationView {
            VStack(alignment: .leading, spacing: 14) {
                Text("支持填入苹果 CMS JSON 接口地址（/provide/vod/）、TVBox JSON 配置地址，或路由器网关 http://路由器IP:8978/tvbox.json")
                    .font(.caption)
                    .foregroundColor(CinemaTheme.textSecondary)

                TextField("站点名称（单站可选填）", text: $name)
                    .padding(11)
                    .background(CinemaTheme.surface)
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                    .foregroundColor(.white)

                TextField("https://... 或 http://192.168.x.x:8978/tvbox.json", text: $url)
                    .keyboardType(.URL)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
                    .padding(11)
                    .background(CinemaTheme.surface)
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                    .foregroundColor(.white)

                if let err = errorText {
                    Text(err).font(.caption).foregroundColor(CinemaTheme.accent)
                }

                Button {
                    importing = true
                    errorText = nil
                    Task {
                        do {
                            let res = try await MacCmsClient.shared.importSource(rawUrl: url, fallbackName: name)
                            onImported(res.sites, res.skipped)
                            dismiss()
                        } catch {
                            errorText = error.localizedDescription
                        }
                        importing = false
                    }
                } label: {
                    HStack {
                        if importing { ProgressView().tint(.white) }
                        Text(importing ? "正在解析并导入…" : "解析并导入影视源")
                            .font(.subheadline.weight(.semibold))
                    }
                    .foregroundColor(.white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 12)
                    .background(url.trimmingCharacters(in: .whitespaces).isEmpty ? CinemaTheme.elevated : CinemaTheme.accent)
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                }
                .disabled(importing || url.trimmingCharacters(in: .whitespaces).isEmpty)

                Spacer()
            }
            .padding(16)
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("添加自定义影视源")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { dismiss() }
                }
            }
        }
    }
}

// MARK: - VOD Player (Ad-stripped HLS + Intro/Outro Auto-Skip + PiP + Double-Tap Fullscreen)

@MainActor
final class VodPlayerController: ObservableObject {
    let player = AVPlayer()
    let site: VodSite
    let item: VodItem

    @Published var detail: VodDetail?
    @Published var routeIndex = 0
    @Published var episodeIndex = 0
    @Published var isPlaying = false
    @Published var isLoading = true
    @Published var errorMessage: String?
    @Published var currentMs: Int64 = 0
    @Published var durationMs: Int64 = 0
    @Published var playbackRate: Float = 1.0
    @Published var skipConfig: VodSkipConfig
    @Published var isFavorite: Bool

    var pipController: AVPictureInPictureController?
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var statusObservation: NSKeyValueObservation?
    private var pendingResumeMs: Int64 = 0
    private var introSkipped = false
    private var outroTriggered = false
    private var lastSavedAt: TimeInterval = 0
    var onToast: ((String) -> Void)?

    init(site: VodSite, item: VodItem) {
        self.site = site
        self.item = item
        self.skipConfig = VodStore.shared.loadSkipConfig(siteKey: site.key, vodId: item.id, title: item.title)
        self.isFavorite = VodStore.shared.isFavorite(siteKey: site.key, vodId: item.id)
        setupObservers()
    }

    deinit {
        if let obs = timeObserver { player.removeTimeObserver(obs) }
        if let end = endObserver { NotificationCenter.default.removeObserver(end) }
        statusObservation?.invalidate()
    }

    private func setupObservers() {
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.5, preferredTimescale: 600),
            queue: .main
        ) { [weak self] time in
            Task { @MainActor [weak self] in
                guard let self = self else { return }
                let ms = Int64(max(0, time.seconds.isFinite ? time.seconds * 1000 : 0))
                self.currentMs = ms
                if let dur = self.player.currentItem?.duration.seconds, dur.isFinite, dur > 0 {
                    self.durationMs = Int64(dur * 1000)
                }
                self.isPlaying = self.player.rate > 0.01

                let epCount = self.activeRoute?.episodes.count ?? 0
                if self.isPlaying && !self.introSkipped,
                   let target = VodSkipPolicy.introSeekTargetMs(
                       skip: self.skipConfig,
                       episodeCount: epCount,
                       durationMs: self.durationMs,
                       currentPosMs: ms,
                       pendingResumeMs: self.pendingResumeMs
                   ) {
                    self.introSkipped = true
                    self.seek(toMs: target)
                    self.onToast?("已自动跳过片头 \(formatTimeMs(target))")
                }

                if self.isPlaying && !self.outroTriggered,
                   VodSkipPolicy.shouldSkipOutroToNext(
                       skip: self.skipConfig,
                       episodeIndex: self.episodeIndex,
                       episodeCount: epCount,
                       durationMs: self.durationMs,
                       currentPosMs: ms
                   ) {
                    self.outroTriggered = true
                    self.onToast?("已跳过片尾，自动播放下一集")
                    self.playEpisode(routeIdx: self.routeIndex, epIdx: self.episodeIndex + 1, resumeMs: 0)
                    return
                }

                let now = Date().timeIntervalSince1970
                if self.isPlaying && now - self.lastSavedAt >= 6.0 {
                    self.saveProgress(force: false)
                }
            }
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: nil,
            queue: .main
        ) { [weak self] note in
            Task { @MainActor [weak self] in
                guard let self = self,
                      let item = note.object as? AVPlayerItem,
                      item === self.player.currentItem
                else { return }
                let count = self.activeRoute?.episodes.count ?? 0
                if self.episodeIndex + 1 < count {
                    self.playEpisode(routeIdx: self.routeIndex, epIdx: self.episodeIndex + 1, resumeMs: 0)
                }
            }
        }
    }

    var activeRoute: VodRoute? {
        guard let d = detail, d.routes.indices.contains(routeIndex) else { return nil }
        return d.routes[routeIndex]
    }

    func loadAndPlay() async {
        isLoading = true
        errorMessage = nil
        do {
            let d = try await MacCmsClient.shared.fetchDetail(site: site, vodId: item.id)
            self.detail = d
            self.skipConfig = VodStore.shared.loadSkipConfig(siteKey: site.key, vodId: d.id, title: d.title)
            guard !d.routes.isEmpty else {
                self.isLoading = false
                self.errorMessage = "该影片暂无可用播放线路"
                return
            }
            let hist = VodStore.shared.historyFor(siteKey: site.key, vodId: d.id)
            let rIdx = hist.flatMap { h in d.routes.firstIndex(where: { $0.flag == h.routeFlag }) } ?? 0
            let epIdx = min(hist?.episodeIndex ?? 0, max(0, d.routes[rIdx].episodes.count - 1))
            let resume = hist?.positionMs ?? 0
            playEpisode(routeIdx: rIdx, epIdx: epIdx, resumeMs: resume)
        } catch {
            self.isLoading = false
            self.errorMessage = error.localizedDescription
        }
    }

    func playEpisode(routeIdx: Int, epIdx: Int, resumeMs: Int64) {
        guard let d = detail, d.routes.indices.contains(routeIdx), d.routes[routeIdx].episodes.indices.contains(epIdx) else {
            return
        }
        routeIndex = routeIdx
        episodeIndex = epIdx
        pendingResumeMs = resumeMs
        introSkipped = false
        outroTriggered = false
        isLoading = true
        errorMessage = nil
        statusObservation?.invalidate()
        player.pause()

        let ep = d.routes[routeIdx].episodes[epIdx]
        let lower = ep.url.lowercased()
        let playUrl: URL?
        if lower.contains(".m3u8") {
            playUrl = (try? LocalDecryptServer.shared.mountProxy(url: ep.url, stripAds: true)) ?? URL(string: ep.url)
        } else {
            playUrl = URL(string: ep.url)
        }
        guard let finalUrl = playUrl else {
            isLoading = false
            errorMessage = "该线路地址无效，请尝试切换其他线路"
            return
        }

        let item = AVPlayerItem(url: finalUrl)
        statusObservation = item.observe(\.status, options: [.new]) { [weak self] obs, _ in
            Task { @MainActor [weak self] in
                guard let self = self else { return }
                switch obs.status {
                case .readyToPlay:
                    self.isLoading = false
                    if self.pendingResumeMs > 3000 {
                        self.seek(toMs: self.pendingResumeMs)
                        self.pendingResumeMs = 0
                    }
                    self.player.playImmediately(atRate: self.playbackRate)
                case .failed:
                    self.isLoading = false
                    self.errorMessage = "播放失败（\(obs.error?.localizedDescription ?? "线路异常")），请切换其他线路"
                default:
                    break
                }
            }
        }
        player.replaceCurrentItem(with: item)
        player.playImmediately(atRate: playbackRate)
    }

    func togglePlayPause() {
        if player.rate > 0.01 { player.pause(); isPlaying = false }
        else { player.playImmediately(atRate: playbackRate); isPlaying = true }
    }

    func seek(toMs ms: Int64) {
        let clamped = max(0, min(ms, max(durationMs, ms)))
        player.seek(to: CMTime(seconds: Double(clamped) / 1000.0, preferredTimescale: 600))
    }

    func setRate(_ rate: Float) {
        playbackRate = rate
        if isPlaying { player.rate = rate }
    }

    func markIntroHere() {
        guard currentMs >= 3000 else { onToast?("请播放到片头结束位置后再设置"); return }
        skipConfig.introMs = currentMs
        VodStore.shared.saveSkipConfig(siteKey: site.key, vodId: item.id, title: detail?.title ?? item.title, config: skipConfig)
        onToast?("已记住本剧跳过片头 \(formatTimeMs(currentMs))")
    }

    func markOutroHere() {
        guard durationMs > currentMs + 3000 else { onToast?("请播放到片尾开始位置后再设置"); return }
        let rem = durationMs - currentMs
        skipConfig.outroMs = rem
        VodStore.shared.saveSkipConfig(siteKey: site.key, vodId: item.id, title: detail?.title ?? item.title, config: skipConfig)
        onToast?("已记住本剧提前 \(formatTimeMs(rem)) 跳片尾")
    }

    func clearSkipConfig() {
        skipConfig = VodSkipConfig()
        VodStore.shared.saveSkipConfig(siteKey: site.key, vodId: item.id, title: detail?.title ?? item.title, config: skipConfig)
        onToast?("已清除本剧跳片头/片尾设置")
    }

    func toggleFavorite() {
        let entry = VodFavoriteEntry(
            siteKey: site.key, siteName: site.name, vodId: item.id,
            title: detail?.title ?? item.title, cover: detail?.cover ?? item.cover,
            remarks: detail?.remarks ?? item.remarks, savedAt: Int64(Date().timeIntervalSince1970 * 1000)
        )
        isFavorite = VodStore.shared.toggleFavorite(entry)
        onToast?(isFavorite ? "已收藏影片" : "已取消收藏")
    }

    func saveProgress(force: Bool) {
        if !force && currentMs < 3000 { return }
        guard let route = activeRoute, route.episodes.indices.contains(episodeIndex) else { return }
        lastSavedAt = Date().timeIntervalSince1970
        VodStore.shared.saveHistory(VodHistoryEntry(
            siteKey: site.key, siteName: site.name, vodId: item.id,
            title: detail?.title ?? item.title, cover: detail?.cover ?? item.cover,
            routeFlag: route.flag, episodeName: route.episodes[episodeIndex].name,
            episodeIndex: episodeIndex, positionMs: currentMs, durationMs: durationMs,
            updatedAt: Int64(lastSavedAt * 1000)
        ))
    }

    func stop() {
        saveProgress(force: true)
        player.pause()
        player.replaceCurrentItem(with: nil)
    }
}

struct VodPlayerView: View {
    @EnvironmentObject var appState: AppState
    @Environment(\.dismiss) private var dismiss
    @StateObject private var ctrl: VodPlayerController

    @State private var fullscreen = false
    @State private var showSkipDialog = false
    @State private var isDragging = false
    @State private var dragValue: Double = 0

    init(site: VodSite, item: VodItem) {
        _ctrl = StateObject(wrappedValue: VodPlayerController(site: site, item: item))
    }

    var body: some View {
        VStack(spacing: 0) {
            playerBox
                .frame(maxWidth: .infinity)
                .frame(height: fullscreen ? nil : 235)
                .frame(maxHeight: fullscreen ? .infinity : 235)

            if !fullscreen {
                detailScroll
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .statusBar(hidden: fullscreen)
        .task {
            ctrl.onToast = { appState.showToast($0) }
            await ctrl.loadAndPlay()
        }
        .onDisappear { ctrl.stop() }
        .confirmationDialog("按剧自动跳过片头/片尾", isPresented: $showSkipDialog) {
            Button("以当前时间 (\(formatTimeMs(ctrl.currentMs))) 设为片头") { ctrl.markIntroHere() }
            Button("以剩余时间设为片尾") { ctrl.markOutroHere() }
            if ctrl.skipConfig.hasAny {
                Button("清除本剧跳片头/片尾", role: .destructive) { ctrl.clearSkipConfig() }
            }
        }
    }

    private var playerBox: some View {
        ZStack {
            Color.black
            AVPlayerSurfaceView(
                player: ctrl.player,
                videoGravity: .resizeAspect,
                onPiPControllerReady: { ctrl.pipController = $0 }
            )

            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { withAnimation { fullscreen.toggle() } }
                .onTapGesture(count: 1) { ctrl.togglePlayPause() }

            if ctrl.isLoading {
                ProgressView("正在解析去广告缓冲…").tint(CinemaTheme.accent).foregroundColor(.white)
                    .padding(12).background(Color.black.opacity(0.65)).clipShape(RoundedRectangle(cornerRadius: 10))
            } else if let err = ctrl.errorMessage {
                VStack(spacing: 8) {
                    Text(err).font(.caption).foregroundColor(.white).multilineTextAlignment(.center)
                    Button("重试") { ctrl.playEpisode(routeIdx: ctrl.routeIndex, epIdx: ctrl.episodeIndex, resumeMs: ctrl.currentMs) }
                        .font(.caption.weight(.semibold)).foregroundColor(.white)
                        .padding(.horizontal, 16).padding(.vertical, 6)
                        .background(CinemaTheme.accent).clipShape(Capsule())
                }
                .padding(14).background(Color.black.opacity(0.75)).clipShape(RoundedRectangle(cornerRadius: 10))
                .padding(.horizontal, 20)
            } else if !ctrl.isPlaying {
                Image(systemName: "play.fill")
                    .font(.system(size: 32, weight: .bold))
                    .foregroundColor(.white.opacity(0.9))
                    .frame(width: 60, height: 60)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
                    .allowsHitTesting(false)
            }

            VStack {
                HStack {
                    Button {
                        if fullscreen { fullscreen = false } else { ctrl.stop(); dismiss() }
                    } label: {
                        Image(systemName: "chevron.left")
                            .foregroundColor(.white)
                            .frame(width: 32, height: 32)
                            .background(Color.black.opacity(0.45))
                            .clipShape(Circle())
                    }
                    Text(ctrl.detail?.title ?? ctrl.item.title)
                        .font(.caption.weight(.semibold)).foregroundColor(.white).lineLimit(1)
                    Spacer()
                    Button {
                        showSkipDialog = true
                    } label: {
                        Text(ctrl.skipConfig.hasAny ? "跳片头尾✓" : "跳片头尾")
                            .font(.caption2.weight(.semibold)).foregroundColor(CinemaTheme.gold)
                            .padding(.horizontal, 8).padding(.vertical, 4)
                            .background(Color.black.opacity(0.5)).clipShape(Capsule())
                    }
                    Button {
                        if let pip = ctrl.pipController, pip.isPictureInPicturePossible { pip.startPictureInPicture() }
                    } label: {
                        Image(systemName: "pip.enter").font(.caption).foregroundColor(.white)
                            .frame(width: 30, height: 30).background(Color.black.opacity(0.45)).clipShape(Circle())
                    }
                    Button { withAnimation { fullscreen.toggle() } } label: {
                        Image(systemName: fullscreen ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right")
                            .font(.caption).foregroundColor(.white)
                            .frame(width: 30, height: 30).background(Color.black.opacity(0.45)).clipShape(Circle())
                    }
                }
                .padding(.horizontal, 10).padding(.top, 8)

                Spacer()

                HStack(spacing: 8) {
                    Text(formatTimeMs(isDragging ? Int64(dragValue) : ctrl.currentMs))
                        .font(.system(size: 10, design: .monospaced)).foregroundColor(.white)
                    Slider(
                        value: Binding(
                            get: { isDragging ? dragValue : Double(ctrl.currentMs) },
                            set: { dragValue = $0 }
                        ),
                        in: 0...Double(max(ctrl.durationMs, 1000)),
                        onEditingChanged: { editing in
                            isDragging = editing
                            if !editing { ctrl.seek(toMs: Int64(dragValue)) }
                        }
                    ).tint(CinemaTheme.accent)
                    Text(formatTimeMs(ctrl.durationMs))
                        .font(.system(size: 10, design: .monospaced)).foregroundColor(.white.opacity(0.75))
                }
                .padding(.horizontal, 10).padding(.bottom, 6)
                .background(LinearGradient(colors: [.clear, Color.black.opacity(0.75)], startPoint: .top, endPoint: .bottom))
            }
        }
    }

    private var detailScroll: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(ctrl.detail?.title ?? ctrl.item.title)
                            .font(.headline.weight(.bold)).foregroundColor(.white)
                        let meta = [ctrl.site.name, ctrl.detail?.year ?? "", ctrl.detail?.area ?? "", ctrl.detail?.remarks ?? ""]
                            .filter { !$0.isEmpty }.joined(separator: " · ")
                        Text(meta).font(.caption).foregroundColor(CinemaTheme.textSecondary)
                    }
                    Spacer()
                    Button { ctrl.toggleFavorite() } label: {
                        Image(systemName: ctrl.isFavorite ? "bookmark.fill" : "bookmark")
                            .font(.title3).foregroundColor(ctrl.isFavorite ? CinemaTheme.gold : CinemaTheme.textSecondary)
                    }
                }

                // Speed & skip bar
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Button { showSkipDialog = true } label: {
                            Text("设置跳过片头/片尾")
                                .font(.caption.weight(.medium)).foregroundColor(CinemaTheme.gold)
                                .padding(.horizontal, 11).padding(.vertical, 6)
                                .background(CinemaTheme.elevated).clipShape(Capsule())
                        }
                        ForEach([Float(1.0), 1.25, 1.5, 2.0], id: \.self) { r in
                            let sel = abs(ctrl.playbackRate - r) < 0.01
                            Button { ctrl.setRate(r) } label: {
                                Text("\(String(format: "%.2gx", r))")
                                    .font(.caption.weight(.semibold))
                                    .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                                    .padding(.horizontal, 11).padding(.vertical, 6)
                                    .background(sel ? CinemaTheme.accent : CinemaTheme.elevated)
                                    .clipShape(Capsule())
                            }
                        }
                    }
                }

                if let d = ctrl.detail {
                    // Route selector
                    Text("播放线路 (\(d.routes.count))")
                        .font(.subheadline.weight(.semibold)).foregroundColor(.white)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(Array(d.routes.enumerated()), id: \.offset) { idx, route in
                                let sel = idx == ctrl.routeIndex
                                Button {
                                    let ep = min(ctrl.episodeIndex, max(0, route.episodes.count - 1))
                                    ctrl.playEpisode(routeIdx: idx, epIdx: ep, resumeMs: ctrl.currentMs)
                                } label: {
                                    Text("\(route.flag) (\(route.episodes.count))")
                                        .font(.caption.weight(sel ? .semibold : .regular))
                                        .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                                        .padding(.horizontal, 12).padding(.vertical, 6)
                                        .background(sel ? CinemaTheme.accent : CinemaTheme.surface)
                                        .clipShape(Capsule())
                                }
                            }
                        }
                    }

                    // Episodes grid
                    if let route = ctrl.activeRoute {
                        Text("选集 (\(route.episodes.count))")
                            .font(.subheadline.weight(.semibold)).foregroundColor(.white)
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
                            ForEach(Array(route.episodes.enumerated()), id: \.offset) { idx, ep in
                                let sel = idx == ctrl.episodeIndex
                                Button {
                                    ctrl.playEpisode(routeIdx: ctrl.routeIndex, epIdx: idx, resumeMs: 0)
                                } label: {
                                    Text(ep.name)
                                        .font(.caption.weight(sel ? .semibold : .regular))
                                        .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                                        .lineLimit(1)
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 9)
                                        .padding(.horizontal, 4)
                                        .background(sel ? CinemaTheme.accent : CinemaTheme.surface)
                                        .clipShape(RoundedRectangle(cornerRadius: 8))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }

                    if !d.content.isEmpty {
                        Text("剧情简介")
                            .font(.subheadline.weight(.semibold)).foregroundColor(.white)
                        Text(d.content)
                            .font(.caption).foregroundColor(CinemaTheme.textSecondary)
                    }
                }
            }
            .padding(14)
        }
    }
}
