// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct AccountView: View {
    @EnvironmentObject var appState: AppState
    @Environment(\.openURL) private var openURL
    @State private var showQRLogin = false
    @State private var libraryTab = 0 // 0=观看历史, 1=我的收藏

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                accountCard
                librarySection
                settingsSection
                updateSection
            }
            .padding(14)
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationTitle("我的")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showQRLogin) {
            QRLoginSheet { creds in
                showQRLogin = false
                Task { await appState.completeLogin(credentials: creds) }
            }
        }
        .alert(item: $appState.updateInfo) { info in
            Alert(
                title: Text("发现新版本 v\(info.version)"),
                message: Text(info.notes.isEmpty ? "已通过国内高速镜像准备就绪，点击前往 Safari 下载新 IPA 安装。" : info.notes),
                primaryButton: .default(Text("高速下载 IPA")) {
                    if let url = URL(string: info.acceleratedUrl) { openURL(url) }
                },
                secondaryButton: .cancel(Text("稍后"))
            )
        }
        .onAppear {
            appState.refreshLocalLibrary()
        }
    }

    private var accountCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                Image(systemName: appState.credentials != nil ? "person.crop.circle.badge.checkmark" : "person.crop.circle")
                    .font(.system(size: 40))
                    .foregroundColor(appState.credentials != nil ? CinemaTheme.gold : CinemaTheme.textMuted)
                VStack(alignment: .leading, spacing: 4) {
                    Text(appState.cloudProfile?.nickname ?? (appState.credentials != nil ? "已登录红果账号" : "未登录红果账号"))
                        .font(.headline)
                        .foregroundColor(.white)
                    Text(appState.credentials != nil ? "已开启红果云端追剧与观看进度同步" : "扫码或一键跳转官方红果 App 授权同步")
                        .font(.caption)
                        .foregroundColor(CinemaTheme.textSecondary)
                }
                Spacer()
            }

            HStack(spacing: 10) {
                if appState.credentials == nil {
                    Button {
                        showQRLogin = true
                    } label: {
                        Text("扫码 / App 授权登录")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 9)
                            .background(CinemaTheme.accent)
                            .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                } else {
                    Button {
                        Task { await appState.syncCloudAccount() }
                    } label: {
                        HStack {
                            if appState.syncingCloud { ProgressView().scaleEffect(0.8).tint(.white) }
                            Text("立即同步云端")
                        }
                        .font(.subheadline.weight(.medium))
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(CinemaTheme.elevated)
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                    Button {
                        appState.logout()
                    } label: {
                        Text("退出")
                            .font(.subheadline)
                            .foregroundColor(CinemaTheme.accent)
                            .padding(.horizontal, 18)
                            .padding(.vertical, 9)
                            .background(CinemaTheme.accent.opacity(0.14))
                            .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                }
            }
        }
        .padding(14)
        .background(CinemaTheme.surface)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(CinemaTheme.border, lineWidth: 1))
    }

    private var librarySection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Picker("书架", selection: $libraryTab) {
                Text("观看历史 (\(appState.localHistory.count))").tag(0)
                Text("我的收藏 (\(mergedFavorites.count))").tag(1)
            }
            .pickerStyle(.segmented)

            if libraryTab == 0 {
                if appState.localHistory.isEmpty && appState.cloudHistory.isEmpty {
                    Text("暂无观看记录，去推荐页挑一部好剧吧")
                        .font(.caption)
                        .foregroundColor(CinemaTheme.textMuted)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 24)
                } else {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(appState.localHistory.prefix(20)) { h in
                                NavigationLink(destination: DetailView(series: h.series)) {
                                    SeriesPosterCard(
                                        series: h.series,
                                        subtitle: "第\(h.episodeIndex + 1)集 · \(formatTimeMs(h.positionMs))"
                                    )
                                    .frame(width: 104)
                                }
                                .buttonStyle(.plain)
                            }
                            ForEach(appState.cloudHistory.filter { c in !appState.localHistory.contains(where: { $0.series.id == c.series.id }) }.prefix(15)) { c in
                                NavigationLink(destination: DetailView(series: c.series)) {
                                    SeriesPosterCard(series: c.series, subtitle: "云端 · 第\(c.episodeIndex + 1)集")
                                        .frame(width: 104)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            } else {
                if mergedFavorites.isEmpty {
                    Text("暂无收藏剧集")
                        .font(.caption)
                        .foregroundColor(CinemaTheme.textMuted)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 24)
                } else {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(mergedFavorites.prefix(30)) { s in
                                NavigationLink(destination: DetailView(series: s)) {
                                    SeriesPosterCard(series: s).frame(width: 104)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
        }
        .padding(14)
        .background(CinemaTheme.surface)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(CinemaTheme.border, lineWidth: 1))
    }

    private var mergedFavorites: [Series] {
        var out = appState.localFavorites
        var seen = Set(out.map(\.id))
        for cf in appState.cloudFavorites where seen.insert(cf.series.id).inserted {
            out.append(cf.series)
        }
        return out
    }

    private var settingsSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("启动与播放设置")
                .font(.subheadline.weight(.semibold))
                .foregroundColor(CinemaTheme.textSecondary)

            HStack {
                Text("启动默认页面").foregroundColor(.white).font(.subheadline)
                Spacer()
                Picker("启动页", selection: Binding(
                    get: { appState.settings.startTab },
                    set: { tab in appState.updateSettings { $0.startTab = tab } }
                )) {
                    Text("短剧").tag(MainTab.drama.rawValue)
                    Text("影视").tag(MainTab.vod.rawValue)
                    Text("直播").tag(MainTab.live.rawValue)
                }
                .pickerStyle(.menu)
            }

            HStack {
                Text("默认最高画质").foregroundColor(.white).font(.subheadline)
                Spacer()
                Picker("画质", selection: Binding(
                    get: { appState.settings.maxQuality },
                    set: { q in appState.updateSettings { $0.maxQuality = q } }
                )) {
                    Text("1080P").tag(1080)
                    Text("720P").tag(720)
                    Text("540P").tag(540)
                }
                .pickerStyle(.menu)
            }

            Toggle(isOn: Binding(
                get: { appState.settings.fillPortraitScreen },
                set: { v in appState.updateSettings { $0.fillPortraitScreen = v } }
            )) {
                Text("竖屏短剧满屏沉浸显示").foregroundColor(.white).font(.subheadline)
            }
            .tint(CinemaTheme.accent)

            Toggle(isOn: Binding(
                get: { appState.settings.showDanmaku },
                set: { v in appState.updateSettings { $0.showDanmaku = v } }
            )) {
                Text("播放时显示滚动弹幕").foregroundColor(.white).font(.subheadline)
            }
            .tint(CinemaTheme.accent)

            Toggle(isOn: Binding(
                get: { appState.settings.autoPlayNextDrama },
                set: { v in appState.updateSettings { $0.autoPlayNextDrama = v } }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("跨季无感连播与相似续播").foregroundColor(.white).font(.subheadline)
                    Text("第一季播完自动找第二季，无下一季自动接相似题材")
                        .font(.caption2)
                        .foregroundColor(CinemaTheme.textMuted)
                }
            }
            .tint(CinemaTheme.accent)
        }
        .padding(14)
        .background(CinemaTheme.surface)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(CinemaTheme.border, lineWidth: 1))
    }

    private var updateSection: some View {
        VStack(spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("红果短剧 iOS 原生版").font(.subheadline.weight(.medium)).foregroundColor(.white)
                    Text("当前版本 v\(IOSUpdater.currentVersion) · 国内直连更新通道")
                        .font(.caption2)
                        .foregroundColor(CinemaTheme.textMuted)
                }
                Spacer()
                Button {
                    Task { await appState.checkForUpdates(silent: false) }
                } label: {
                    if appState.checkingUpdate {
                        ProgressView().scaleEffect(0.8).tint(CinemaTheme.accent)
                    } else {
                        Text("检查更新")
                            .font(.caption.weight(.semibold))
                            .foregroundColor(CinemaTheme.gold)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(CinemaTheme.elevated)
                            .clipShape(Capsule())
                    }
                }
            }
        }
        .padding(14)
        .background(CinemaTheme.surface)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(CinemaTheme.border, lineWidth: 1))
    }
}

struct QRLoginSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    let onSuccess: (AccountCredentials) -> Void

    @State private var client = WebLoginClient()
    @State private var qrImage: UIImage?
    @State private var appUrl = ""
    @State private var statusText = "正在获取红果登录二维码…"
    @State private var errorText: String?
    @State private var pollTask: Task<Void, Never>?

    var body: some View {
        NavigationView {
            VStack(spacing: 18) {
                if let img = qrImage {
                    Image(uiImage: img)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                        .frame(width: 210, height: 210)
                        .padding(12)
                        .background(Color.white)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                } else {
                    ProgressView().tint(CinemaTheme.accent).frame(height: 210)
                }

                Text(statusText)
                    .font(.subheadline)
                    .foregroundColor(CinemaTheme.textSecondary)
                    .multilineTextAlignment(.center)

                if let err = errorText {
                    Text(err).font(.caption).foregroundColor(CinemaTheme.accent)
                }

                if !appUrl.isEmpty, let url = URL(string: appUrl) {
                    Button {
                        openURL(url)
                    } label: {
                        Text("本机已装红果 App？点此一键跳转授权")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 18)
                            .padding(.vertical, 10)
                            .background(CinemaTheme.accent)
                            .clipShape(Capsule())
                    }
                }

                Button("刷新二维码") {
                    startQR()
                }
                .font(.caption)
                .foregroundColor(CinemaTheme.gold)

                Spacer()
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(CinemaTheme.bg.ignoresSafeArea())
            .navigationTitle("红果扫码登录")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") {
                        pollTask?.cancel()
                        dismiss()
                    }
                }
            }
            .onAppear { startQR() }
            .onDisappear { pollTask?.cancel() }
        }
    }

    private func startQR() {
        pollTask?.cancel()
        errorText = nil
        statusText = "正在获取二维码…"
        qrImage = nil
        pollTask = Task {
            do {
                let qr = try await client.fetchQR()
                self.qrImage = UIImage(data: qr.imageData)
                self.appUrl = qr.appUrl
                self.statusText = "请用另一台设备扫码，或点击下方一键跳转本机红果 App 确认"
                while !Task.isCancelled {
                    try await Task.sleep(nanoseconds: 2_000_000_000)
                    let confirmed = try await client.pollConfirmed()
                    if confirmed {
                        let creds = try await client.credentials()
                        onSuccess(creds)
                        return
                    }
                }
            } catch {
                if !Task.isCancelled {
                    self.errorText = error.localizedDescription
                }
            }
        }
    }
}
