// SPDX-License-Identifier: GPL-3.0-only
// 1:1 Android-style immersive vertical auto-playing short drama feed + quick switch to Category & Rank
import AVFoundation
import AVKit
import SwiftUI

@MainActor
final class ImmersiveFeedPlayer: ObservableObject {
    let player = AVPlayer()

    @Published var currentSeries: Series?
    @Published var currentDetail: DramaDetail?
    @Published var currentRelated: [RelatedWork] = []
    @Published var isPlaying = false
    @Published var isLoading = false
    @Published var errorMessage: String?
    @Published var currentMs: Int64 = 0
    @Published var durationMs: Int64 = 0
    @Published var danmakuItems: [DanmakuItem] = []
    @Published var comments: [PublicCommentItem] = []
    @Published var commentsLoading = false

    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var statusObservation: NSKeyValueObservation?
    private var loadTask: Task<Void, Never>?
    private var activeVideoSession: RemoteVideoSession?
    private var mountedSeriesId: String?
    private var userPaused = false
    var isActive = false

    var onFinishedFirstEpisode: ((DramaDetail, [RelatedWork]) -> Void)?

    init() {
        let interval = CMTime(seconds: 0.4, preferredTimescale: 600)
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            Task { @MainActor [weak self] in
                guard let self = self else { return }
                let ms = Int64(max(0, time.seconds.isFinite ? time.seconds * 1000 : 0))
                self.currentMs = ms
                if let dur = self.player.currentItem?.duration.seconds, dur.isFinite, dur > 0 {
                    self.durationMs = Int64(dur * 1000)
                }
                self.isPlaying = (self.player.rate > 0.01)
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
                      item === self.player.currentItem,
                      self.isActive
                else { return }
                if let d = self.currentDetail, d.episodes.count > 1 {
                    self.pause()
                    self.onFinishedFirstEpisode?(d, self.currentRelated)
                } else {
                    self.player.seek(to: .zero)
                    self.player.play()
                }
            }
        }
    }

    deinit {
        if let obs = timeObserver { player.removeTimeObserver(obs) }
        if let end = endObserver { NotificationCenter.default.removeObserver(end) }
        statusObservation?.invalidate()
    }

    func play(series: Series, maxQuality: Int, rate: Float) {
        if mountedSeriesId == series.id && player.currentItem != nil && errorMessage == nil {
            if isActive && !userPaused {
                player.playImmediately(atRate: rate)
            }
            return
        }
        loadTask?.cancel()
        statusObservation?.invalidate()
        player.pause()
        player.replaceCurrentItem(with: nil)
        activeVideoSession = nil
        mountedSeriesId = series.id
        currentSeries = series
        currentDetail = nil
        currentRelated = []
        danmakuItems = []
        comments = []
        currentMs = 0
        durationMs = 0
        errorMessage = nil
        isLoading = true
        userPaused = false

        loadTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                async let detailTask = HongguoAPI.shared.fetchDetail(series: series)
                async let relTask = HongguoAPI.shared.fetchRelated(seriesId: series.id)
                let detail = try await detailTask
                let rel = (try? await relTask) ?? []
                if Task.isCancelled { return }
                self.currentDetail = detail
                self.currentRelated = rel

                guard let firstEp = detail.episodes.first else {
                    throw HongguoAPIError.message("暂无可播放剧集")
                }

                // Load danmaku in background
                Task { [weak self] in
                    let dm = await HongguoAPI.shared.fetchDanmaku(seriesId: series.id, episodeId: firstEp, durationMs: 180_000)
                    await MainActor.run {
                        if self?.mountedSeriesId == series.id { self?.danmakuItems = dm }
                    }
                }

                let rends = try await HongguoAPI.shared.fetchStreamLadder(episodeId: firstEp)
                if Task.isCancelled { return }
                guard let chosen = HongguoAPI.shared.selectRendition(from: rends, maxQuality: maxQuality) else {
                    throw HongguoAPIError.message("未找到可播放清晰度")
                }
                let info = StreamInfo(url: chosen.url, key: chosen.key, quality: chosen.qualityLabel)
                let streamURL: URL
                if info.key != nil {
                    let remote = RemoteVideoSession(info: info)
                    try await remote.open()
                    if Task.isCancelled { return }
                    self.activeVideoSession = remote
                    streamURL = try LocalDecryptServer.shared.mount(remote)
                } else {
                    guard let direct = URL(string: info.url) else {
                        throw HongguoAPIError.message("视频链接无效")
                    }
                    streamURL = direct
                }

                let asset = AVURLAsset(url: streamURL, options: [
                    "AVURLAssetHTTPHeaderFieldsKey": [
                        "User-Agent": VendorConstants.videoUA,
                        "Referer": "https://novel.snssdk.com/",
                    ]
                ])
                let item = AVPlayerItem(asset: asset)
                item.preferredForwardBufferDuration = 6
                self.statusObservation = item.observe(\.status, options: [.new]) { [weak self] observed, _ in
                    Task { @MainActor [weak self] in
                        guard let self = self else { return }
                        switch observed.status {
                        case .readyToPlay:
                            self.isLoading = false
                            if self.isActive && !self.userPaused {
                                self.player.playImmediately(atRate: rate)
                            }
                        case .failed:
                            self.isLoading = false
                            self.errorMessage = observed.error?.localizedDescription ?? "播放失败"
                        default:
                            break
                        }
                    }
                }
                self.player.replaceCurrentItem(with: item)
                if self.isActive && !self.userPaused {
                    self.player.playImmediately(atRate: rate)
                }
            } catch {
                if !Task.isCancelled {
                    self.isLoading = false
                    self.errorMessage = error.localizedDescription
                }
            }
        }
    }

    func togglePlayPause(rate: Float) {
        if player.rate > 0.01 {
            userPaused = true
            player.pause()
            isPlaying = false
        } else {
            userPaused = false
            player.playImmediately(atRate: rate)
            isPlaying = true
        }
    }

    func pause() {
        player.pause()
        isPlaying = false
    }

    func resumeIfAllowed(rate: Float) {
        guard isActive, !userPaused, player.currentItem != nil, errorMessage == nil else { return }
        player.playImmediately(atRate: rate)
    }

    func seek(toMs ms: Int64) {
        let clamped = max(0, min(ms, max(durationMs, ms)))
        player.seek(to: CMTime(seconds: Double(clamped) / 1000.0, preferredTimescale: 600))
    }

    func loadComments() {
        guard let series = currentSeries, let epId = currentDetail?.episodes.first else { return }
        commentsLoading = true
        Task {
            let list = await HongguoAPI.shared.fetchPublicComments(seriesId: series.id, episodeId: epId)
            self.comments = list
            self.commentsLoading = false
        }
    }

    func reset() {
        loadTask?.cancel()
        statusObservation?.invalidate()
        player.pause()
        player.replaceCurrentItem(with: nil)
        mountedSeriesId = nil
        activeVideoSession = nil
    }
}

struct FeedView: View {
    @EnvironmentObject var appState: AppState
    @StateObject private var feedPlayer = ImmersiveFeedPlayer()

    @State private var showDiscoverOverlay = false
    @State private var feedIndex = 0
    @State private var swipeHint: String?
    @State private var isDraggingSlider = false
    @State private var sliderValue: Double = 0
    @State private var showEpisodeSheet = false
    @State private var showCommentsSheet = false
    @State private var detailSeries: Series?

    private var currentSeries: Series? {
        guard !appState.feedItems.isEmpty else { return nil }
        let idx = max(0, min(feedIndex, appState.feedItems.count - 1))
        return appState.feedItems[idx]
    }

    private var shouldPlay: Bool {
        appState.selectedTab == .drama &&
            !showDiscoverOverlay &&
            appState.activePlayback == nil &&
            detailSeries == nil
    }

    var body: some View {
        ZStack {
            if showDiscoverOverlay {
                VStack(spacing: 0) {
                    HStack {
                        Button {
                            showDiscoverOverlay = false
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "play.rectangle.fill")
                                Text("返回沉浸刷剧")
                            }
                            .font(.caption.weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(CinemaTheme.accent)
                            .clipShape(Capsule())
                        }
                        Spacer()
                        Text("短剧分类 & 热榜")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                        Spacer()
                        Color.clear.frame(width: 96, height: 1)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(CinemaTheme.surface)

                    DiscoverView()
                }
                .background(CinemaTheme.bg.ignoresSafeArea())
            } else {
                immersiveStage
            }
        }
        .navigationBarHidden(true)
        .sheet(item: $detailSeries) { s in
            NavigationView {
                DetailView(series: s)
                    .toolbar {
                        ToolbarItem(placement: .navigationBarTrailing) {
                            Button("关闭") { detailSeries = nil }
                        }
                    }
            }
            .navigationViewStyle(.stack)
        }
        .sheet(isPresented: $showEpisodeSheet) {
            episodesDrawer
        }
        .sheet(isPresented: $showCommentsSheet) {
            commentsDrawer
        }
        .task {
            feedPlayer.onFinishedFirstEpisode = { detail, rel in
                appState.showToast("自动衔接第 2 集正剧")
                appState.startPlayback(detail: detail, episodeIndex: 1, positionMs: 0, related: rel)
            }
            await appState.ensureFeedLoaded()
            syncPlaybackState()
        }
        .onChange(of: shouldPlay) { _ in syncPlaybackState() }
        .onChange(of: appState.feedItems.count) { _ in
            if feedIndex >= appState.feedItems.count { feedIndex = 0 }
            syncPlaybackState()
        }
        .onChange(of: feedIndex) { _ in
            syncPlaybackState()
            if feedIndex >= appState.feedItems.count - 3 {
                Task { await appState.loadFeed(reset: false) }
            }
        }
        .onDisappear {
            feedPlayer.isActive = false
            feedPlayer.pause()
        }
    }

    private var immersiveStage: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            // 1. Fullscreen AVPlayer surface
            if currentSeries != nil {
                AVPlayerSurfaceView(
                    player: feedPlayer.player,
                    videoGravity: appState.settings.fillPortraitScreen ? .resizeAspectFill : .resizeAspect,
                    onPiPControllerReady: { _ in }
                )
                .ignoresSafeArea()
            }

            // 2. Top & bottom readability gradients
            VStack {
                LinearGradient(colors: [Color.black.opacity(0.72), .clear], startPoint: .top, endPoint: .bottom)
                    .frame(height: 112)
                Spacer()
                LinearGradient(colors: [.clear, Color.black.opacity(0.88)], startPoint: .top, endPoint: .bottom)
                    .frame(height: 250)
            }
            .ignoresSafeArea()
            .allowsHitTesting(false)

            // 3. Scrolling danmaku overlay
            if appState.settings.showDanmaku && !feedPlayer.danmakuItems.isEmpty && currentSeries != nil {
                DanmakuOverlayView(items: feedPlayer.danmakuItems, currentMs: feedPlayer.currentMs)
                    .padding(.top, 64)
                    .padding(.bottom, 200)
                    .allowsHitTesting(false)
            }

            // 4. Touch gesture layer (tap pause/play, double-tap favorite, vertical swipe next/prev drama)
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) {
                    if let s = currentSeries { appState.toggleFavorite(s) }
                }
                .onTapGesture(count: 1) {
                    feedPlayer.togglePlayPause(rate: appState.settings.playbackRate)
                }
                .simultaneousGesture(
                    DragGesture(minimumDistance: 32)
                        .onChanged { value in
                            let dx = abs(value.translation.width)
                            let dy = value.translation.height
                            if abs(dy) > dx && abs(dy) > 36 {
                                swipeHint = dy < 0 ? "↑ 松手换下一部剧" : (feedIndex > 0 ? "↓ 松手返回上一部" : "↓ 已是第一部")
                            } else {
                                swipeHint = nil
                            }
                        }
                        .onEnded { value in
                            let dx = abs(value.translation.width)
                            let dy = value.translation.height
                            swipeHint = nil
                            guard abs(dy) > dx, abs(dy) > 68 else { return }
                            if dy < 0 { nextDrama() } else { prevDrama() }
                        }
                )

            // 5. Center pause glyph / loading / error / swipe hint
            if let hint = swipeHint {
                Text(hint)
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 9)
                    .background(Color.black.opacity(0.68))
                    .clipShape(Capsule())
                    .allowsHitTesting(false)
            } else if appState.feedLoading && currentSeries == nil {
                VStack(spacing: 10) {
                    ProgressView().tint(CinemaTheme.accent)
                    Text("正在获取「\(appState.feedChannel.rawValue)」热播推荐…")
                        .font(.caption)
                        .foregroundColor(.white)
                }
            } else if let err = appState.feedError, currentSeries == nil {
                ErrorRetryView(message: err) {
                    Task { await appState.loadFeed(reset: true) }
                }
            } else if feedPlayer.isLoading {
                VStack(spacing: 8) {
                    ProgressView().tint(CinemaTheme.accent)
                    Text("正在解密缓冲…")
                        .font(.caption)
                        .foregroundColor(.white)
                }
                .padding(.horizontal, 18)
                .padding(.vertical, 12)
                .background(Color.black.opacity(0.65))
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .allowsHitTesting(false)
            } else if let err = feedPlayer.errorMessage, currentSeries != nil {
                VStack(spacing: 10) {
                    Text("这部剧暂时加载失败")
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                    Text(err)
                        .font(.caption)
                        .foregroundColor(CinemaTheme.textSecondary)
                        .multilineTextAlignment(.center)
                    HStack(spacing: 12) {
                        Button("重试") {
                            feedPlayer.reset()
                            syncPlaybackState()
                        }
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .background(CinemaTheme.elevated)
                        .clipShape(Capsule())

                        Button("下一部") { nextDrama() }
                            .font(.caption.weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            .background(CinemaTheme.accent)
                            .clipShape(Capsule())
                    }
                }
                .padding(18)
                .background(CinemaTheme.surface.opacity(0.95))
                .clipShape(RoundedRectangle(cornerRadius: 14))
                .padding(.horizontal, 28)
            } else if currentSeries != nil && !feedPlayer.isPlaying {
                Image(systemName: "play.fill")
                    .font(.system(size: 38, weight: .bold))
                    .foregroundColor(.white.opacity(0.92))
                    .frame(width: 72, height: 72)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
                    .allowsHitTesting(false)
            }

            // 6. Top floating channel bar + Discover/Rank button + Refresh
            VStack {
                HStack(spacing: 10) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 14) {
                            ForEach(FeedChannel.allCases) { ch in
                                let selected = appState.feedChannel == ch
                                Button {
                                    Task {
                                        feedIndex = 0
                                        feedPlayer.reset()
                                        await appState.selectFeedChannel(ch)
                                        syncPlaybackState()
                                    }
                                } label: {
                                    VStack(spacing: 3) {
                                        Text(ch.rawValue)
                                            .font(selected ? .headline.weight(.bold) : .subheadline.weight(.medium))
                                            .foregroundColor(selected ? .white : .white.opacity(0.72))
                                            .shadow(color: .black.opacity(0.85), radius: 3)
                                        Capsule()
                                            .fill(selected ? CinemaTheme.accent : Color.clear)
                                            .frame(width: 20, height: 3)
                                    }
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }

                    Button {
                        showDiscoverOverlay = true
                    } label: {
                        HStack(spacing: 3) {
                            Image(systemName: "square.grid.2x2")
                            Text("分类榜")
                        }
                        .font(.caption2.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 9)
                        .padding(.vertical, 5)
                        .background(Color.black.opacity(0.45))
                        .clipShape(Capsule())
                    }

                    Button {
                        Task {
                            feedIndex = 0
                            feedPlayer.reset()
                            await appState.loadFeed(reset: true)
                            syncPlaybackState()
                        }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .frame(width: 30, height: 30)
                            .background(Color.black.opacity(0.38))
                            .clipShape(Circle())
                    }
                }
                .padding(.horizontal, 14)
                .padding(.top, 8)
                Spacer()
            }

            // 7. Right-side floating action bar & bottom-left drama HUD
            if let series = currentSeries {
                let epCount = feedPlayer.currentDetail?.episodes.count ?? 0
                VStack {
                    Spacer()
                    HStack(alignment: .bottom, spacing: 10) {
                        // Left info + buttons
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(spacing: 6) {
                                Text("第 1 集")
                                    .font(.caption2.weight(.bold))
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(CinemaTheme.accent)
                                    .clipShape(RoundedRectangle(cornerRadius: 4))
                                Text(series.title)
                                    .font(.headline.weight(.bold))
                                    .foregroundColor(.white)
                                    .lineLimit(1)
                                    .shadow(color: .black, radius: 3)
                            }

                            let subText = epCount > 0
                                ? "全 \(epCount) 集 · 看完本集自动进第 2 集 · 上滑换剧"
                                : "看完本集自动进第 2 集 · 上滑换剧"
                            Text(subText)
                                .font(.caption2.weight(.medium))
                                .foregroundColor(CinemaTheme.gold)
                                .lineLimit(1)

                            if !series.description.isEmpty || !series.tags.isEmpty {
                                Text(series.description.isEmpty ? series.tags : series.description)
                                    .font(.caption)
                                    .foregroundColor(.white.opacity(0.84))
                                    .lineLimit(2)
                            }

                            HStack(spacing: 8) {
                                Button {
                                    openFullDrama(startEpisode: 0, keepPos: true)
                                } label: {
                                    HStack(spacing: 4) {
                                        Image(systemName: "play.fill")
                                            .font(.caption)
                                        Text(epCount > 0 ? "看全集 (\(epCount) 集)" : "进入正剧看全集")
                                            .font(.caption.weight(.semibold))
                                    }
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 7)
                                    .background(CinemaTheme.accent)
                                    .clipShape(Capsule())
                                }

                                Button {
                                    detailSeries = series
                                } label: {
                                    Text("简介")
                                        .font(.caption.weight(.medium))
                                        .foregroundColor(.white)
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 7)
                                        .background(Color.white.opacity(0.18))
                                        .clipShape(Capsule())
                                }
                            }
                            .padding(.top, 2)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)

                        // Right floating buttons
                        VStack(spacing: 13) {
                            let fav = appState.isFavorite(series.id)
                            feedSideButton(
                                icon: fav ? "bookmark.fill" : "bookmark",
                                label: fav ? "已追剧" : "追剧",
                                tint: fav ? CinemaTheme.accent : .white
                            ) { appState.toggleFavorite(series) }

                            feedSideButton(
                                icon: "list.bullet",
                                label: epCount > 0 ? "全\(epCount)集" : "选集"
                            ) { showEpisodeSheet = true }

                            feedSideButton(
                                icon: "bubble.right",
                                label: feedPlayer.comments.isEmpty ? "评论" : "\(feedPlayer.comments.count)"
                            ) {
                                showCommentsSheet = true
                                feedPlayer.loadComments()
                            }

                            feedSideButton(
                                icon: appState.settings.showDanmaku ? "captions.bubble.fill" : "captions.bubble",
                                label: appState.settings.showDanmaku ? "弹幕" : "无弹幕",
                                tint: appState.settings.showDanmaku ? CinemaTheme.accent : .white.opacity(0.7)
                            ) {
                                let next = !appState.settings.showDanmaku
                                appState.updateSettings { $0.showDanmaku = next }
                                appState.showToast(next ? "已开启弹幕" : "已关闭弹幕")
                            }

                            HStack(spacing: 6) {
                                Button { prevDrama() } label: {
                                    Image(systemName: "chevron.up")
                                        .font(.caption.weight(.bold))
                                        .foregroundColor(.white)
                                        .frame(width: 30, height: 30)
                                        .background(Color.black.opacity(0.45))
                                        .clipShape(Circle())
                                }
                                Button { nextDrama() } label: {
                                    Image(systemName: "chevron.down")
                                        .font(.caption.weight(.bold))
                                        .foregroundColor(.white)
                                        .frame(width: 30, height: 30)
                                        .background(Color.black.opacity(0.45))
                                        .clipShape(Circle())
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 14)

                    // Bottom seek bar
                    HStack(spacing: 8) {
                        Text(formatTimeMs(isDraggingSlider ? Int64(sliderValue) : feedPlayer.currentMs))
                            .font(.system(size: 10, design: .monospaced))
                            .foregroundColor(.white.opacity(0.8))
                            .frame(width: 36, alignment: .leading)
                        Slider(
                            value: Binding(
                                get: { isDraggingSlider ? sliderValue : Double(feedPlayer.currentMs) },
                                set: { sliderValue = $0 }
                            ),
                            in: 0...Double(max(feedPlayer.durationMs, 1000)),
                            onEditingChanged: { editing in
                                isDraggingSlider = editing
                                if !editing { feedPlayer.seek(toMs: Int64(sliderValue)) }
                            }
                        )
                        .tint(CinemaTheme.accent)
                        Text(formatTimeMs(feedPlayer.durationMs))
                            .font(.system(size: 10, design: .monospaced))
                            .foregroundColor(.white.opacity(0.7))
                            .frame(width: 36, alignment: .trailing)
                    }
                    .padding(.horizontal, 14)
                    .padding(.bottom, 8)
                }
            }
        }
    }

    private func feedSideButton(icon: String, label: String, tint: Color = .white, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 3) {
                Image(systemName: icon)
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundColor(tint)
                    .frame(width: 40, height: 40)
                    .background(Color.black.opacity(0.42))
                    .clipShape(Circle())
                Text(label)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.white)
                    .shadow(color: .black, radius: 2)
            }
        }
        .buttonStyle(.plain)
    }

    private var episodesDrawer: some View {
        NavigationView {
            ScrollView {
                if let d = feedPlayer.currentDetail {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 5), spacing: 8) {
                        ForEach(0..<d.episodes.count, id: \.self) { idx in
                            Button {
                                showEpisodeSheet = false
                                openFullDrama(startEpisode: idx, keepPos: idx == 0)
                            } label: {
                                Text("\(idx + 1)")
                                    .font(.subheadline.weight(.medium))
                                    .foregroundColor(idx == 0 ? .white : CinemaTheme.textSecondary)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 10)
                                    .background(idx == 0 ? CinemaTheme.accent : CinemaTheme.elevated)
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(14)
                } else {
                    ProgressView("正在加载分集…").tint(CinemaTheme.accent).padding(.top, 40)
                }
            }
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("选集 · \(currentSeries?.title ?? "")")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showEpisodeSheet = false }
                }
            }
        }
    }

    private var commentsDrawer: some View {
        NavigationView {
            Group {
                if feedPlayer.commentsLoading {
                    ProgressView("正在加载评论…").tint(CinemaTheme.accent)
                } else if feedPlayer.comments.isEmpty {
                    Text("本集暂无评论").foregroundColor(CinemaTheme.textMuted)
                } else {
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 12) {
                            ForEach(feedPlayer.comments) { item in
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Text(item.author).font(.caption.weight(.semibold)).foregroundColor(CinemaTheme.gold)
                                        Spacer()
                                        if item.likes > 0 {
                                            Text("♥ \(item.likes)").font(.caption2).foregroundColor(CinemaTheme.textMuted)
                                        }
                                    }
                                    Text(item.content).font(.subheadline).foregroundColor(.white)
                                }
                                .padding(10)
                                .background(CinemaTheme.surface)
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                            }
                        }
                        .padding(14)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("评论 · \(currentSeries?.title ?? "")")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showCommentsSheet = false }
                }
            }
        }
    }

    private func syncPlaybackState() {
        feedPlayer.isActive = shouldPlay
        if shouldPlay {
            if let s = currentSeries {
                feedPlayer.play(
                    series: s,
                    maxQuality: appState.settings.maxQuality,
                    rate: appState.settings.playbackRate
                )
            }
        } else {
            feedPlayer.pause()
        }
    }

    private func nextDrama() {
        guard !appState.feedItems.isEmpty else { return }
        if feedIndex + 1 < appState.feedItems.count {
            feedIndex += 1
        } else {
            Task {
                await appState.loadFeed(reset: false)
                if feedIndex + 1 < appState.feedItems.count { feedIndex += 1 }
                else { appState.showToast("正在刷新更多好剧…") }
            }
        }
    }

    private func prevDrama() {
        if feedIndex > 0 {
            feedIndex -= 1
        } else {
            appState.showToast("已经是第一部推荐剧")
        }
    }

    private func openFullDrama(startEpisode: Int, keepPos: Bool) {
        let resume = keepPos ? feedPlayer.currentMs : 0
        if let d = feedPlayer.currentDetail {
            feedPlayer.pause()
            appState.startPlayback(detail: d, episodeIndex: startEpisode, positionMs: resume, related: feedPlayer.currentRelated)
        } else if let s = currentSeries {
            appState.showToast("正在载入全集…")
            Task {
                if let d = try? await HongguoAPI.shared.fetchDetail(series: s) {
                    let rel = (try? await HongguoAPI.shared.fetchRelated(seriesId: s.id)) ?? []
                    feedPlayer.pause()
                    appState.startPlayback(detail: d, episodeIndex: startEpisode, positionMs: resume, related: rel)
                }
            }
        }
    }
}
