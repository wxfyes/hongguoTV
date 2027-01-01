// SPDX-License-Identifier: GPL-3.0-only
// Native iOS Live TV (5-source aggregated IPTV + Health Racing + 51zmt EPG + Fullscreen Left Drawer)
import AVFoundation
import AVKit
import SwiftUI

@MainActor
final class LiveViewModel: ObservableObject {
    let player = AVPlayer()

    @Published var selectedSource: LiveSource = LiveEngine.defaultSources[0]
    @Published var groups: [LiveGroup] = []
    @Published var selectedGroupIndex = 0
    @Published var activeChannel: LiveChannel?
    @Published var activeStreamIndex = 0
    @Published var activeEpg: LiveEpgNowNext?
    @Published var loadingSource = false
    @Published var sourceError: String?
    @Published var tuningStatus = ""
    @Published var isBuffering = false
    @Published var playError: String?
    @Published var isPlaying = false
    @Published var healthTick = 0

    var pipController: AVPictureInPictureController?
    private var tuneTask: Task<Void, Never>?
    private var epgTask: Task<Void, Never>?
    private var statusObservation: NSKeyValueObservation?
    private var orderedStreams: [LiveStream] = []

    deinit {
        statusObservation?.invalidate()
    }

    var currentGroup: LiveGroup? {
        guard groups.indices.contains(selectedGroupIndex) else { return nil }
        return groups[selectedGroupIndex]
    }

    func ensureLoaded() async {
        if groups.isEmpty && !loadingSource {
            await loadSource(selectedSource)
        }
    }

    func loadSource(_ source: LiveSource) async {
        selectedSource = source
        loadingSource = true
        sourceError = nil
        do {
            let fetched = try await LiveEngine.shared.fetchGroups(source: source)
            groups = fetched
            selectedGroupIndex = 0
            if activeChannel == nil, let firstCh = fetched.first?.channels.first {
                tune(channel: firstCh)
            }
        } catch {
            sourceError = error.localizedDescription
        }
        loadingSource = false
    }

    func tune(channel: LiveChannel) {
        tuneTask?.cancel()
        epgTask?.cancel()
        statusObservation?.invalidate()
        player.pause()

        activeChannel = channel
        activeEpg = nil
        playError = nil
        isBuffering = true
        tuningStatus = "正在竞速优选 \(channel.name) 最佳线路…"

        // Remember the group containing this channel so drawer always stays on current group
        if let gIdx = groups.firstIndex(where: { $0.name == channel.group }) {
            selectedGroupIndex = gIdx
        }

        epgTask = Task {
            let epg = await LiveEngine.shared.fetchEpgNowNext(channelName: channel.name)
            if !Task.isCancelled { self.activeEpg = epg }
        }

        tuneTask = Task {
            let raced = await LiveEngine.shared.raceBestStream(for: channel)
            if Task.isCancelled { return }
            self.healthTick += 1
            let ordered = LiveEngine.shared.orderedStreams(for: channel)
            self.orderedStreams = ordered
            guard let pick = raced else {
                self.isBuffering = false
                self.playError = "该频道暂无可用线路"
                return
            }
            self.playStream(at: pick.index, verified: pick.verified)
        }
    }

    func playStream(at idx: Int, verified: Bool = false) {
        guard orderedStreams.indices.contains(idx) else {
            isBuffering = false
            playError = "所有线路均暂不可用，请切换其他频道"
            return
        }
        activeStreamIndex = idx
        playError = nil
        isBuffering = true
        statusObservation?.invalidate()
        let stream = orderedStreams[idx]
        tuningStatus = verified ? "已锁定高速线路 \(idx + 1)/\(orderedStreams.count)" : "正在连接线路 \(idx + 1)/\(orderedStreams.count)…"

        guard let url = URL(string: stream.url) else {
            playStream(at: idx + 1)
            return
        }
        var opts = [String: Any]()
        if !stream.headers.isEmpty {
            opts["AVURLAssetHTTPHeaderFieldsKey"] = stream.headers
        }
        let asset = AVURLAsset(url: url, options: opts)
        let item = AVPlayerItem(asset: asset)
        statusObservation = item.observe(\.status, options: [.new]) { [weak self] obs, _ in
            Task { @MainActor [weak self] in
                guard let self = self else { return }
                switch obs.status {
                case .readyToPlay:
                    self.isBuffering = false
                    self.isPlaying = true
                    self.tuningStatus = ""
                    self.player.play()
                case .failed:
                    // Auto fallback to next stream
                    if self.activeStreamIndex + 1 < min(self.orderedStreams.count, 5) {
                        self.playStream(at: self.activeStreamIndex + 1)
                    } else {
                        self.isBuffering = false
                        self.isPlaying = false
                        self.playError = "该频道多条线路播放失败，请手动切线或换台"
                    }
                default:
                    break
                }
            }
        }
        player.replaceCurrentItem(with: item)
        player.play()
    }

    func nextStream() {
        guard !orderedStreams.isEmpty else { return }
        let next = (activeStreamIndex + 1) % orderedStreams.count
        playStream(at: next)
    }

    func pause() {
        player.pause()
        isPlaying = false
    }

    func resumeIfReady() {
        if player.currentItem != nil && playError == nil {
            player.play()
            isPlaying = true
        }
    }
}

struct LiveView: View {
    @EnvironmentObject var appState: AppState
    @StateObject private var vm = LiveViewModel()

    @State private var fullscreen = false
    @State private var showDrawer = false
    @State private var showSourcePicker = false

    var body: some View {
        ZStack {
            if fullscreen {
                fullscreenStage
            } else {
                splitStage
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationBarHidden(true)
        .statusBar(hidden: fullscreen)
        .task { await vm.ensureLoaded() }
        .onChange(of: appState.selectedTab) { tab in
            if tab == .live {
                vm.resumeIfReady()
            } else {
                vm.pause()
            }
        }
        .onDisappear { vm.pause() }
        .sheet(isPresented: $showSourcePicker) {
            NavigationView {
                List {
                    ForEach(LiveEngine.defaultSources) { src in
                        Button {
                            showSourcePicker = false
                            Task { await vm.loadSource(src) }
                        } label: {
                            HStack {
                                Text(src.name).foregroundColor(.white)
                                Spacer()
                                if src.url == vm.selectedSource.url {
                                    Image(systemName: "checkmark").foregroundColor(CinemaTheme.accent)
                                }
                            }
                        }
                        .listRowBackground(CinemaTheme.surface)
                    }
                }
                .listStyle(.plain)
                .background(CinemaTheme.bg)
                .navigationTitle("切换直播源")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button("关闭") { showSourcePicker = false }
                    }
                }
            }
        }
    }

    private var splitStage: some View {
        VStack(spacing: 0) {
            // Top bar
            HStack(spacing: 10) {
                Button { showSourcePicker = true } label: {
                    HStack(spacing: 5) {
                        Text(vm.selectedSource.name)
                            .font(.caption.weight(.bold)).foregroundColor(.white).lineLimit(1)
                        Image(systemName: "chevron.down").font(.caption2).foregroundColor(CinemaTheme.gold)
                    }
                    .padding(.horizontal, 11).padding(.vertical, 6)
                    .background(CinemaTheme.surface).clipShape(Capsule())
                }
                Spacer()
                Button { Task { await vm.loadSource(vm.selectedSource) } } label: {
                    Image(systemName: "arrow.clockwise").foregroundColor(CinemaTheme.textSecondary)
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 8)

            // Live player viewport
            livePlayerBox
                .frame(maxWidth: .infinity)
                .frame(height: 220)

            // EPG & channel quick info strip
            if let ch = vm.activeChannel {
                HStack(spacing: 8) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(ch.name)
                            .font(.subheadline.weight(.bold)).foregroundColor(.white)
                        if let epg = vm.activeEpg, !epg.shortText.isEmpty {
                            Text(epg.shortText)
                                .font(.caption2).foregroundColor(CinemaTheme.gold).lineLimit(1)
                        } else {
                            Text("线路 \(vm.activeStreamIndex + 1)/\(max(1, ch.streams.count)) · 双击画面全屏")
                                .font(.caption2).foregroundColor(CinemaTheme.textSecondary)
                        }
                    }
                    Spacer()
                    Button { vm.nextStream() } label: {
                        Text("换线")
                            .font(.caption2.weight(.semibold)).foregroundColor(.white)
                            .padding(.horizontal, 10).padding(.vertical, 5)
                            .background(CinemaTheme.elevated).clipShape(Capsule())
                    }
                    Button { withAnimation { fullscreen = true } } label: {
                        Text("全屏")
                            .font(.caption2.weight(.semibold)).foregroundColor(.white)
                            .padding(.horizontal, 10).padding(.vertical, 5)
                            .background(CinemaTheme.accent).clipShape(Capsule())
                    }
                }
                .padding(.horizontal, 14).padding(.vertical, 8)
                .background(CinemaTheme.surface)
            }

            // Group tabs + channel list
            if vm.loadingSource && vm.groups.isEmpty {
                Spacer()
                ProgressView("正在并发聚合 5 路直播源…").tint(CinemaTheme.accent).foregroundColor(.white)
                Spacer()
            } else if let err = vm.sourceError, vm.groups.isEmpty {
                ErrorRetryView(message: err) { Task { await vm.loadSource(vm.selectedSource) } }
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(Array(vm.groups.enumerated()), id: \.offset) { idx, g in
                            let sel = idx == vm.selectedGroupIndex
                            Button { vm.selectedGroupIndex = idx } label: {
                                Text("\(g.name) (\(g.channels.count))")
                                    .font(.caption.weight(sel ? .semibold : .regular))
                                    .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                                    .padding(.horizontal, 12).padding(.vertical, 6)
                                    .background(sel ? CinemaTheme.accent : CinemaTheme.surface)
                                    .clipShape(Capsule())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 14).padding(.vertical, 8)
                }

                if let group = vm.currentGroup {
                    let _ = vm.healthTick
                    ScrollView {
                        LazyVGrid(columns: [GridItem(.flexible(), spacing: 8), GridItem(.flexible(), spacing: 8)], spacing: 8) {
                            ForEach(group.channels) { ch in
                                let active = vm.activeChannel?.id == ch.id
                                let status = LiveEngine.shared.healthStatus(for: ch)
                                Button {
                                    vm.tune(channel: ch)
                                } label: {
                                    HStack(spacing: 6) {
                                        Circle()
                                            .fill(status == .alive ? Color.green : (status == .dead ? Color.gray : CinemaTheme.gold.opacity(0.6)))
                                            .frame(width: 7, height: 7)
                                        Text(ch.name)
                                            .font(.caption.weight(active ? .bold : .medium))
                                            .foregroundColor(active ? .white : CinemaTheme.textSecondary)
                                            .lineLimit(1)
                                        Spacer()
                                        Text("\(ch.streams.count)线")
                                            .font(.system(size: 9))
                                            .foregroundColor(active ? .white.opacity(0.85) : CinemaTheme.textMuted)
                                    }
                                    .padding(.horizontal, 10).padding(.vertical, 10)
                                    .background(active ? CinemaTheme.accent : CinemaTheme.surface)
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 14).padding(.bottom, 18)
                    }
                }
            }
        }
    }

    private var fullscreenStage: some View {
        ZStack(alignment: .leading) {
            livePlayerBox.ignoresSafeArea()

            // Top overlay controls in fullscreen
            VStack {
                HStack {
                    Button { withAnimation { fullscreen = false; showDrawer = false } } label: {
                        Image(systemName: "chevron.left")
                            .foregroundColor(.white).frame(width: 34, height: 34)
                            .background(Color.black.opacity(0.5)).clipShape(Circle())
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(vm.activeChannel?.name ?? "电视直播")
                            .font(.subheadline.weight(.bold)).foregroundColor(.white)
                        if let epg = vm.activeEpg, !epg.shortText.isEmpty {
                            Text(epg.shortText).font(.caption2).foregroundColor(CinemaTheme.gold).lineLimit(1)
                        }
                    }
                    Spacer()
                    Button { withAnimation { showDrawer.toggle() } } label: {
                        Text("节目单")
                            .font(.caption.weight(.semibold)).foregroundColor(.white)
                            .padding(.horizontal, 12).padding(.vertical, 6)
                            .background(CinemaTheme.accent).clipShape(Capsule())
                    }
                    Button { vm.nextStream() } label: {
                        Text("换线")
                            .font(.caption.weight(.semibold)).foregroundColor(.white)
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .background(Color.black.opacity(0.55)).clipShape(Capsule())
                    }
                }
                .padding(.horizontal, 14).padding(.top, 10)
                Spacer()
            }

            // Fullscreen left channel drawer (remembers selected group!)
            if showDrawer {
                HStack(spacing: 0) {
                    VStack(spacing: 0) {
                        HStack {
                            Text("选台 (\(vm.currentGroup?.name ?? ""))")
                                .font(.caption.weight(.bold)).foregroundColor(.white)
                            Spacer()
                            Button { withAnimation { showDrawer = false } } label: {
                                Image(systemName: "xmark").foregroundColor(.white)
                            }
                        }
                        .padding(10)
                        .background(CinemaTheme.surface)

                        HStack(spacing: 0) {
                            // Group column
                            ScrollView {
                                VStack(spacing: 4) {
                                    ForEach(Array(vm.groups.enumerated()), id: \.offset) { idx, g in
                                        let sel = idx == vm.selectedGroupIndex
                                        Button { vm.selectedGroupIndex = idx } label: {
                                            Text(g.name)
                                                .font(.caption2.weight(sel ? .bold : .regular))
                                                .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                                                .frame(maxWidth: .infinity, alignment: .leading)
                                                .padding(.horizontal, 8).padding(.vertical, 9)
                                                .background(sel ? CinemaTheme.accent : Color.clear)
                                                .clipShape(RoundedRectangle(cornerRadius: 6))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .padding(6)
                            }
                            .frame(width: 96)
                            .background(Color.black.opacity(0.85))

                            // Channel column
                            ScrollView {
                                LazyVStack(spacing: 4) {
                                    ForEach(vm.currentGroup?.channels ?? []) { ch in
                                        let active = vm.activeChannel?.id == ch.id
                                        Button {
                                            vm.tune(channel: ch)
                                        } label: {
                                            HStack {
                                                Text(ch.name)
                                                    .font(.caption.weight(active ? .bold : .regular))
                                                    .foregroundColor(active ? CinemaTheme.gold : .white)
                                                    .lineLimit(1)
                                                Spacer()
                                            }
                                            .padding(.horizontal, 10).padding(.vertical, 9)
                                            .background(active ? Color.white.opacity(0.14) : Color.clear)
                                            .clipShape(RoundedRectangle(cornerRadius: 6))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .padding(6)
                            }
                            .background(Color.black.opacity(0.75))
                        }
                    }
                    .frame(width: 280)
                    .transition(.move(edge: .leading))

                    Color.black.opacity(0.35)
                        .ignoresSafeArea()
                        .onTapGesture { withAnimation { showDrawer = false } }
                }
            }
        }
    }

    private var livePlayerBox: some View {
        ZStack {
            Color.black
            AVPlayerSurfaceView(
                player: vm.player,
                videoGravity: .resizeAspect,
                onPiPControllerReady: { vm.pipController = $0 }
            )
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { withAnimation { fullscreen.toggle() } }
                .onTapGesture(count: 1) {
                    if fullscreen { withAnimation { showDrawer.toggle() } }
                }

            if vm.isBuffering {
                VStack(spacing: 6) {
                    ProgressView().tint(CinemaTheme.accent)
                    Text(vm.tuningStatus.isEmpty ? "正在加载直播信号…" : vm.tuningStatus)
                        .font(.caption2).foregroundColor(.white)
                }
                .padding(12).background(Color.black.opacity(0.68)).clipShape(RoundedRectangle(cornerRadius: 10))
            } else if let err = vm.playError {
                VStack(spacing: 8) {
                    Text(err).font(.caption).foregroundColor(.white).multilineTextAlignment(.center)
                    Button("切换下一线路") { vm.nextStream() }
                        .font(.caption.weight(.semibold)).foregroundColor(.white)
                        .padding(.horizontal, 14).padding(.vertical, 6)
                        .background(CinemaTheme.accent).clipShape(Capsule())
                }
                .padding(12).background(Color.black.opacity(0.78)).clipShape(RoundedRectangle(cornerRadius: 10))
                .padding(.horizontal, 18)
            }
        }
    }
}
