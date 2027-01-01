// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import AVKit
import SwiftUI

/// UIViewRepresentable hosting AVPlayerLayer + native Picture-in-Picture controller.
struct AVPlayerSurfaceView: UIViewRepresentable {
    let player: AVPlayer
    let videoGravity: AVLayerVideoGravity
    let onPiPControllerReady: (AVPictureInPictureController?) -> Void

    func makeUIView(context: Context) -> PlayerLayerHostView {
        let view = PlayerLayerHostView()
        view.backgroundColor = .black
        view.playerLayer.player = player
        view.playerLayer.videoGravity = videoGravity
        if AVPictureInPictureController.isPictureInPictureSupported() {
            let pip = AVPictureInPictureController(playerLayer: view.playerLayer)
            pip?.canStartPictureInPictureAutomaticallyFromInline = true
            onPiPControllerReady(pip)
        } else {
            onPiPControllerReady(nil)
        }
        return view
    }

    func updateUIView(_ uiView: PlayerLayerHostView, context: Context) {
        if uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
        if uiView.playerLayer.videoGravity != videoGravity {
            uiView.playerLayer.videoGravity = videoGravity
        }
    }
}

final class PlayerLayerHostView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
}

@MainActor
final class ShortDramaPlayerController: ObservableObject {
    let player = AVPlayer()

    @Published var detail: DramaDetail
    @Published var related: [RelatedWork]
    @Published var episodeIndex: Int
    @Published var renditions: [Rendition] = []
    @Published var activeQualityLabel = "自动"
    @Published var isPlaying = false
    @Published var isLoading = true
    @Published var errorMessage: String?
    @Published var currentMs: Int64 = 0
    @Published var durationMs: Int64 = 0
    @Published var playbackRate: Float
    @Published var cleanFullscreen = false
    @Published var showCenterPauseGlyph = false
    @Published var showDanmaku: Bool
    @Published var danmakuItems: [DanmakuItem] = []
    @Published var comments: [PublicCommentItem] = []
    @Published var commentsLoading = false
    @Published var fillScreen: Bool
    @Published var swipeHint: String?

    var pipController: AVPictureInPictureController?
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var statusObservation: NSKeyValueObservation?
    private var activeVideoSession: RemoteVideoSession?
    private var loadTask: Task<Void, Never>?
    private var glyphHideTask: Task<Void, Never>?
    private var lastSavedAt: TimeInterval = 0
    private var maxQuality: Int
    private var autoPlayNextDrama: Bool
    private var pendingResumeMs: Int64

    var onToast: ((String) -> Void)?
    var onFinishedEntireSeries: ((DramaDetail, [RelatedWork]) -> Void)?

    init(launch: PlaybackLaunch, settings: AppSettings) {
        self.detail = launch.detail
        self.related = launch.related
        self.episodeIndex = launch.startIndex
        self.pendingResumeMs = launch.startPositionMs
        self.playbackRate = settings.playbackRate
        self.showDanmaku = settings.showDanmaku
        self.maxQuality = settings.maxQuality
        self.autoPlayNextDrama = settings.autoPlayNextDrama
        self.fillScreen = settings.fillPortraitScreen

        setupObservers()
    }

    deinit {
        if let obs = timeObserver { player.removeTimeObserver(obs) }
        if let end = endObserver { NotificationCenter.default.removeObserver(end) }
        statusObservation?.invalidate()
        LocalDecryptServer.shared.unmount()
    }

    private func setupObservers() {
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
                      let ended = note.object as? AVPlayerItem,
                      ended === self.player.currentItem
                else { return }
                self.handleEpisodeEnded()
            }
        }
    }

    func startCurrentEpisode() {
        playEpisode(index: episodeIndex, resumeMs: pendingResumeMs)
    }

    func playEpisode(index: Int, resumeMs: Int64 = 0, preferredQuality: Int? = nil) {
        guard index >= 0 && index < detail.episodes.count else { return }
        loadTask?.cancel()
        saveProgress(force: false)

        episodeIndex = index
        pendingResumeMs = resumeMs
        isLoading = true
        errorMessage = nil
        currentMs = resumeMs
        durationMs = 0
        danmakuItems = []
        player.pause()

        let epId = detail.episodes[index]
        let targetQ = preferredQuality ?? maxQuality

        loadTask = Task {
            do {
                let ladder = try await HongguoAPI.shared.fetchStreamLadder(episodeId: epId)
                if Task.isCancelled { return }
                self.renditions = ladder
                guard let chosen = HongguoAPI.shared.selectRendition(from: ladder, maxQuality: targetQ) else {
                    throw HongguoAPIError.message("暂无可播放清晰度")
                }
                self.activeQualityLabel = chosen.qualityLabel
                let info = StreamInfo(url: chosen.url, key: chosen.key, quality: chosen.qualityLabel)

                let playbackURL: URL
                if info.key != nil {
                    let remote = RemoteVideoSession(info: info)
                    try await remote.open()
                    if Task.isCancelled { return }
                    self.activeVideoSession = remote
                    playbackURL = try LocalDecryptServer.shared.mount(remote)
                } else {
                    self.activeVideoSession = nil
                    guard let direct = URL(string: info.url) else {
                        throw HongguoAPIError.message("直链地址无效")
                    }
                    playbackURL = direct
                }

                let item = AVPlayerItem(url: playbackURL)
                self.statusObservation?.invalidate()
                self.statusObservation = item.observe(\.status, options: [.new]) { [weak self] itm, _ in
                    Task { @MainActor [weak self] in
                        guard let self = self else { return }
                        if itm.status == .readyToPlay {
                            self.isLoading = false
                            if self.pendingResumeMs > 2500 {
                                let target = CMTime(seconds: Double(self.pendingResumeMs) / 1000.0, preferredTimescale: 600)
                                await self.player.seek(to: target)
                                self.pendingResumeMs = 0
                            }
                            self.player.rate = self.playbackRate
                            self.isPlaying = true
                        } else if itm.status == .failed {
                            self.isLoading = false
                            self.errorMessage = itm.error?.localizedDescription ?? "视频解码失败，请重试"
                        }
                    }
                }
                self.player.replaceCurrentItem(with: item)
                self.player.playImmediately(atRate: self.playbackRate)

                // Async load danmaku in background
                let sid = self.detail.series.id
                Task {
                    let list = await HongguoAPI.shared.fetchDanmaku(seriesId: sid, episodeId: epId, durationMs: 180_000)
                    if !Task.isCancelled && self.detail.episodes[safe: self.episodeIndex] == epId {
                        self.danmakuItems = list
                    }
                }
            } catch {
                if !Task.isCancelled {
                    self.isLoading = false
                    self.errorMessage = error.localizedDescription
                }
            }
        }
    }

    func switchToNewDrama(detail newDetail: DramaDetail, related newRelated: [RelatedWork]) {
        saveProgress(force: true)
        self.detail = newDetail
        self.related = newRelated
        self.episodeIndex = 0
        self.pendingResumeMs = 0
        playEpisode(index: 0, resumeMs: 0)
    }

    /// Single-tap gesture: always toggle play/pause and flash centered translucent icon (even in clean fullscreen).
    func handleSingleTap() {
        if isPlaying {
            player.pause()
            isPlaying = false
            showCenterPauseGlyph = true
            glyphHideTask?.cancel()
        } else {
            player.playImmediately(atRate: playbackRate)
            isPlaying = true
            showCenterPauseGlyph = true
            glyphHideTask?.cancel()
            glyphHideTask = Task {
                try? await Task.sleep(nanoseconds: 750_000_000)
                if !Task.isCancelled && self.isPlaying {
                    self.showCenterPauseGlyph = false
                }
            }
        }
    }

    /// Double-tap gesture: toggle clean fullscreen mode.
    func handleDoubleTap() {
        withAnimation(.easeInOut(duration: 0.2)) {
            cleanFullscreen.toggle()
        }
        onToast?(cleanFullscreen ? "已进入纯净全屏（双击退出）" : "已退出纯净全屏")
    }

    func seek(toMs ms: Int64) {
        let clamped = max(0, min(ms, max(durationMs, ms)))
        currentMs = clamped
        let cm = CMTime(seconds: Double(clamped) / 1000.0, preferredTimescale: 600)
        player.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    func setRate(_ rate: Float) {
        playbackRate = rate
        if isPlaying { player.rate = rate }
        onToast?("倍速 \(String(format: "%.2gx", rate))")
    }

    func switchQuality(_ quality: Int) {
        maxQuality = quality
        let resume = currentMs
        playEpisode(index: episodeIndex, resumeMs: resume, preferredQuality: quality)
        onToast?("正在切换至 \(quality)P…")
    }

    func startPiP() {
        if let pip = pipController, pip.isPictureInPicturePossible {
            pip.startPictureInPicture()
        } else {
            onToast?("当前视频就绪后即可开启画中画")
        }
    }

    func loadComments() {
        guard let epId = detail.episodes[safe: episodeIndex] else { return }
        commentsLoading = true
        let sid = detail.series.id
        Task {
            let list = await HongguoAPI.shared.fetchPublicComments(seriesId: sid, episodeId: epId)
            self.comments = list
            self.commentsLoading = false
        }
    }

    func saveProgress(force: Bool) {
        if !force && currentMs < 2500 { return }
        lastSavedAt = Date().timeIntervalSince1970
        LocalStore.shared.saveHistory(WatchHistoryEntry(
            series: detail.series,
            episodeIndex: episodeIndex,
            episodeCount: detail.episodes.count,
            positionMs: currentMs,
            durationMs: durationMs,
            updatedAt: Int64(lastSavedAt * 1000)
        ))
    }

    func stop() {
        loadTask?.cancel()
        saveProgress(force: true)
        player.pause()
        player.replaceCurrentItem(with: nil)
        LocalDecryptServer.shared.unmount()
    }

    private func handleEpisodeEnded() {
        saveProgress(force: true)
        if episodeIndex + 1 < detail.episodes.count {
            onToast?("自动连播第 \(episodeIndex + 2) 集")
            playEpisode(index: episodeIndex + 1, resumeMs: 0)
        } else if autoPlayNextDrama {
            onFinishedEntireSeries?(detail, related)
        } else {
            onToast?("全剧已播完")
        }
    }
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}

struct PlayerView: View {
    @EnvironmentObject var appState: AppState
    @Environment(\.dismiss) private var dismiss
    @StateObject private var ctrl: ShortDramaPlayerController

    @State private var showEpisodeSheet = false
    @State private var showCommentsSheet = false
    @State private var showRateSheet = false
    @State private var showQualitySheet = false
    @State private var isDraggingSlider = false
    @State private var sliderValue: Double = 0

    init(launch: PlaybackLaunch) {
        let settings = LocalStore.shared.loadSettings()
        _ctrl = StateObject(wrappedValue: ShortDramaPlayerController(launch: launch, settings: settings))
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            // Video Surface
            AVPlayerSurfaceView(
                player: ctrl.player,
                videoGravity: ctrl.fillScreen ? .resizeAspectFill : .resizeAspect,
                onPiPControllerReady: { ctrl.pipController = $0 }
            )
            .ignoresSafeArea()

            // Danmaku Overlay
            if ctrl.showDanmaku && !ctrl.danmakuItems.isEmpty {
                DanmakuOverlayView(items: ctrl.danmakuItems, currentMs: ctrl.currentMs)
                    .allowsHitTesting(false)
            }

            // Gesture Layer: Single-tap pause/play + Double-tap clean fullscreen + Vertical swipe switch episode
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) {
                    ctrl.handleDoubleTap()
                }
                .onTapGesture(count: 1) {
                    ctrl.handleSingleTap()
                }
                .simultaneousGesture(
                    DragGesture(minimumDistance: 32)
                        .onChanged { value in
                            let dx = abs(value.translation.width)
                            let dy = value.translation.height
                            if abs(dy) > dx && abs(dy) > 36 {
                                if dy < 0 {
                                    ctrl.swipeHint = ctrl.episodeIndex + 1 < ctrl.detail.episodes.count
                                        ? "↑ 松手切换第 \(ctrl.episodeIndex + 2) 集"
                                        : "↑ 已是最后一集"
                                } else {
                                    ctrl.swipeHint = ctrl.episodeIndex > 0
                                        ? "↓ 松手返回第 \(ctrl.episodeIndex) 集"
                                        : "↓ 已是第 1 集"
                                }
                            } else {
                                ctrl.swipeHint = nil
                            }
                        }
                        .onEnded { value in
                            let dx = abs(value.translation.width)
                            let dy = value.translation.height
                            ctrl.swipeHint = nil
                            guard abs(dy) > dx, abs(dy) > 68 else { return }
                            if dy < 0 {
                                if ctrl.episodeIndex + 1 < ctrl.detail.episodes.count {
                                    appState.showToast("切换至第 \(ctrl.episodeIndex + 2) 集")
                                    ctrl.playEpisode(index: ctrl.episodeIndex + 1)
                                } else {
                                    appState.showToast("已是最后一集")
                                }
                            } else {
                                if ctrl.episodeIndex > 0 {
                                    appState.showToast("返回第 \(ctrl.episodeIndex) 集")
                                    ctrl.playEpisode(index: ctrl.episodeIndex - 1)
                                } else {
                                    appState.showToast("已是第 1 集")
                                }
                            }
                        }
                )

            if let hint = ctrl.swipeHint {
                Text(hint)
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 9)
                    .background(Color.black.opacity(0.68))
                    .clipShape(Capsule())
                    .allowsHitTesting(false)
            }

            // Centered Translucent Play/Pause Indicator (visible in both normal & clean fullscreen)
            if ctrl.showCenterPauseGlyph || (!ctrl.isPlaying && !ctrl.isLoading && ctrl.errorMessage == nil) {
                Image(systemName: ctrl.isPlaying ? "play.fill" : "pause.fill")
                    .font(.system(size: 38, weight: .bold))
                    .foregroundColor(.white.opacity(0.92))
                    .frame(width: 74, height: 74)
                    .background(Color.black.opacity(0.42))
                    .clipShape(Circle())
                    .allowsHitTesting(false)
                    .transition(.scale.combined(with: .opacity))
            }

            // Loading / Error state
            if ctrl.isLoading {
                ProgressView("正在解密缓冲第 \(ctrl.episodeIndex + 1) 集…")
                    .foregroundColor(.white)
                    .tint(CinemaTheme.accent)
                    .padding(16)
                    .background(Color.black.opacity(0.68))
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            } else if let err = ctrl.errorMessage {
                VStack(spacing: 12) {
                    Text(err)
                        .font(.subheadline)
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                    Button("重试本集") {
                        ctrl.playEpisode(index: ctrl.episodeIndex, resumeMs: ctrl.currentMs)
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 9)
                    .background(CinemaTheme.accent)
                    .clipShape(Capsule())
                }
                .padding(20)
                .background(Color.black.opacity(0.82))
                .clipShape(RoundedRectangle(cornerRadius: 14))
                .padding(.horizontal, 24)
            }

            // Controls HUD (hidden in clean fullscreen)
            if !ctrl.cleanFullscreen {
                VStack {
                    topBar
                    Spacer()
                    bottomBar
                }
                .transition(.opacity)
            }
        }
        .statusBar(hidden: ctrl.cleanFullscreen)
        .onAppear {
            ctrl.onToast = { appState.showToast($0) }
            ctrl.onFinishedEntireSeries = { finishedDetail, rel in
                Task { await autoContinueNextDrama(after: finishedDetail, related: rel) }
            }
            ctrl.startCurrentEpisode()
        }
        .onDisappear {
            ctrl.stop()
            appState.refreshLocalLibrary()
        }
        .sheet(isPresented: $showEpisodeSheet) {
            episodePickerSheet
        }
        .sheet(isPresented: $showCommentsSheet) {
            commentsSheet
        }
        .confirmationDialog("播放倍速", isPresented: $showRateSheet) {
            ForEach([Float(0.75), 1.0, 1.25, 1.5, 2.0], id: \.self) { r in
                Button("\(String(format: "%.2gx", r))") {
                    ctrl.setRate(r)
                    appState.updateSettings { $0.playbackRate = r }
                }
            }
        }
        .confirmationDialog("切换清晰度", isPresented: $showQualitySheet) {
            let uniqueQs = Array(Set(ctrl.renditions.map(\.quality)).filter { $0 > 0 }).sorted(by: >)
            ForEach(uniqueQs.isEmpty ? [1080, 720, 540] : uniqueQs, id: \.self) { q in
                Button("\(q)P") {
                    ctrl.switchQuality(q)
                    appState.updateSettings { $0.maxQuality = q }
                }
            }
        }
    }

    private var topBar: some View {
        HStack(spacing: 12) {
            Button {
                ctrl.stop()
                dismiss()
            } label: {
                Image(systemName: "chevron.left")
                    .font(.title3.weight(.semibold))
                    .foregroundColor(.white)
                    .frame(width: 36, height: 36)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
            }

            VStack(alignment: .leading, spacing: 2) {
                Text(ctrl.detail.series.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .lineLimit(1)
                Text("第 \(ctrl.episodeIndex + 1) / \(ctrl.detail.episodes.count) 集 · \(ctrl.activeQualityLabel) · 上下滑切集")
                    .font(.caption2)
                    .foregroundColor(.white.opacity(0.78))
            }

            Spacer()

            Button {
                appState.toggleFavorite(ctrl.detail.series)
            } label: {
                let fav = appState.isFavorite(ctrl.detail.series.id)
                Image(systemName: fav ? "bookmark.fill" : "bookmark")
                    .font(.subheadline)
                    .foregroundColor(fav ? CinemaTheme.gold : .white)
                    .frame(width: 34, height: 34)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
            }

            Button {
                ctrl.fillScreen.toggle()
                appState.updateSettings { $0.fillPortraitScreen = ctrl.fillScreen }
            } label: {
                Image(systemName: ctrl.fillScreen ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right")
                    .font(.subheadline)
                    .foregroundColor(.white)
                    .frame(width: 34, height: 34)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
            }

            Button {
                ctrl.startPiP()
            } label: {
                Image(systemName: "pip.enter")
                    .font(.subheadline)
                    .foregroundColor(.white)
                    .frame(width: 34, height: 34)
                    .background(Color.black.opacity(0.45))
                    .clipShape(Circle())
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 10)
        .padding(.bottom, 12)
        .background(
            LinearGradient(colors: [Color.black.opacity(0.72), .clear], startPoint: .top, endPoint: .bottom)
        )
    }

    private var bottomBar: some View {
        VStack(spacing: 10) {
            // Seek Slider
            HStack(spacing: 10) {
                Text(formatTimeMs(isDraggingSlider ? Int64(sliderValue) : ctrl.currentMs))
                    .font(.caption2.monospacedDigit())
                    .foregroundColor(.white)
                Slider(
                    value: Binding(
                        get: { isDraggingSlider ? sliderValue : Double(ctrl.currentMs) },
                        set: { sliderValue = $0 }
                    ),
                    in: 0...Double(max(ctrl.durationMs, 1000)),
                    onEditingChanged: { editing in
                        isDraggingSlider = editing
                        if !editing { ctrl.seek(toMs: Int64(sliderValue)) }
                    }
                )
                .tint(CinemaTheme.accent)
                Text(formatTimeMs(ctrl.durationMs))
                    .font(.caption2.monospacedDigit())
                    .foregroundColor(.white.opacity(0.8))
            }

            // Action Row
            HStack(spacing: 14) {
                Button { ctrl.handleSingleTap() } label: {
                    Image(systemName: ctrl.isPlaying ? "pause.fill" : "play.fill")
                        .font(.title3)
                        .foregroundColor(.white)
                }

                Button {
                    if ctrl.episodeIndex + 1 < ctrl.detail.episodes.count {
                        ctrl.playEpisode(index: ctrl.episodeIndex + 1)
                    } else {
                        appState.showToast("已是最后一集")
                    }
                } label: {
                    Image(systemName: "forward.end.fill")
                        .font(.body)
                        .foregroundColor(.white)
                }

                Button {
                    ctrl.showDanmaku.toggle()
                    appState.updateSettings { $0.showDanmaku = ctrl.showDanmaku }
                } label: {
                    Text(ctrl.showDanmaku ? "弹幕开" : "弹幕关")
                        .font(.caption2.weight(.semibold))
                        .foregroundColor(ctrl.showDanmaku ? CinemaTheme.gold : .white.opacity(0.6))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Color.white.opacity(0.14))
                        .clipShape(Capsule())
                }

                Spacer()

                Button { showRateSheet = true } label: {
                    Text("\(String(format: "%.2gx", ctrl.playbackRate))")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                }

                Button { showQualitySheet = true } label: {
                    Text(ctrl.activeQualityLabel)
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                }

                Button {
                    showCommentsSheet = true
                    ctrl.loadComments()
                } label: {
                    Image(systemName: "text.bubble")
                        .foregroundColor(.white)
                }

                Button { showEpisodeSheet = true } label: {
                    Text("选集")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(CinemaTheme.accent)
                        .clipShape(Capsule())
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 14)
        .padding(.bottom, 18)
        .background(
            LinearGradient(colors: [.clear, Color.black.opacity(0.84)], startPoint: .top, endPoint: .bottom)
        )
    }

    private var episodePickerSheet: some View {
        NavigationView {
            ScrollView {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 5), spacing: 8) {
                    ForEach(0..<ctrl.detail.episodes.count, id: \.self) { idx in
                        let active = idx == ctrl.episodeIndex
                        Button {
                            showEpisodeSheet = false
                            ctrl.playEpisode(index: idx, resumeMs: 0)
                        } label: {
                            Text("\(idx + 1)")
                                .font(.subheadline.weight(active ? .bold : .medium))
                                .foregroundColor(active ? .white : CinemaTheme.textSecondary)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                                .background(active ? CinemaTheme.accent : CinemaTheme.elevated)
                                .clipShape(RoundedRectangle(cornerRadius: 8))
                        }
                    }
                }
                .padding(16)
            }
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("选集（共 \(ctrl.detail.episodes.count) 集）")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showEpisodeSheet = false }
                }
            }
        }
    }

    private var commentsSheet: some View {
        NavigationView {
            Group {
                if ctrl.commentsLoading {
                    ProgressView("正在加载评论…").tint(CinemaTheme.accent)
                } else if ctrl.comments.isEmpty {
                    Text("暂无热评").foregroundColor(CinemaTheme.textMuted)
                } else {
                    List(ctrl.comments) { c in
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(c.author).font(.caption.bold()).foregroundColor(CinemaTheme.gold)
                                Spacer()
                                if c.likes > 0 {
                                    Text("👍 \(c.likes)").font(.caption2).foregroundColor(CinemaTheme.textMuted)
                                }
                            }
                            Text(c.content).font(.subheadline).foregroundColor(.white)
                        }
                        .padding(.vertical, 4)
                        .listRowBackground(CinemaTheme.bg)
                    }
                    .listStyle(.plain)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("第 \(ctrl.episodeIndex + 1) 集评论")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showCommentsSheet = false }
                }
            }
        }
    }

    private func autoContinueNextDrama(after finished: DramaDetail, related: [RelatedWork]) async {
        var relList = related
        if relList.isEmpty {
            relList = (try? await HongguoAPI.shared.fetchRelated(seriesId: finished.series.id)) ?? []
        }
        let pool = appState.feedItems + appState.discoverItems
        guard let pick = NextDramaResolver.pickNext(current: finished.series, related: relList, recentPool: pool) else {
            appState.showToast("本剧已播完")
            return
        }
        let nextSeries: Series
        let reason: String
        switch pick {
        case .nextSeason(let s, let msg): nextSeries = s; reason = msg
        case .similar(let s, let msg): nextSeries = s; reason = msg
        }
        appState.showToast(reason)
        if let nextDetail = try? await HongguoAPI.shared.fetchDetail(series: nextSeries) {
            let nextRel = (try? await HongguoAPI.shared.fetchRelated(seriesId: nextSeries.id)) ?? []
            ctrl.switchToNewDrama(detail: nextDetail, related: nextRel)
        }
    }
}

struct DanmakuOverlayView: View {
    let items: [DanmakuItem]
    let currentMs: Int64

    var body: some View {
        GeometryReader { geo in
            let windowMs: Int64 = 6500
            let visible = items.filter { currentMs >= $0.timeMs && currentMs <= $0.timeMs + windowMs }
            ZStack(alignment: .topLeading) {
                ForEach(visible.prefix(14)) { item in
                    let progress = CGFloat(currentMs - item.timeMs) / CGFloat(windowMs)
                    let x = geo.size.width + 40 - progress * (geo.size.width + 260)
                    let y = CGFloat(64 + item.track * 30)
                    Text(item.text)
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white.opacity(0.90))
                        .shadow(color: .black, radius: 2, x: 1, y: 1)
                        .lineLimit(1)
                        .position(x: x, y: y)
                }
            }
        }
    }
}
