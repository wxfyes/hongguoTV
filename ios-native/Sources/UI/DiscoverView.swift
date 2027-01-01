// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct DiscoverView: View {
    @EnvironmentObject var appState: AppState
    @State private var mode = 0 // 0=分类, 1=榜单
    @State private var filtersExpanded = true
    private let columns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    var body: some View {
        VStack(spacing: 0) {
            Picker("模式", selection: $mode) {
                Text("分类找剧").tag(0)
                Text("热门榜单").tag(1)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
            .background(CinemaTheme.surface)

            if mode == 0 {
                discoverContent
            } else {
                rankContent
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationTitle("发现")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            await appState.ensureDiscoverLoaded()
        }
        .onChange(of: mode) { newMode in
            if newMode == 1 {
                Task { await appState.ensureRankLoaded() }
            }
        }
    }

    private var discoverContent: some View {
        VStack(spacing: 0) {
            if !appState.discoverGroups.isEmpty {
                VStack(spacing: 6) {
                    let visibleGroups = filtersExpanded ? appState.discoverGroups : Array(appState.discoverGroups.prefix(2))
                    ForEach(visibleGroups) { group in
                        HStack(spacing: 6) {
                            Text(group.label)
                                .font(.caption2)
                                .foregroundColor(CinemaTheme.textMuted)
                                .frame(width: 32, alignment: .leading)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 6) {
                                    let chosen = appState.discoverSelection[group.type] ?? ""
                                    PillChip(title: "全部", selected: chosen.isEmpty) {
                                        Task { await appState.chooseDiscoverFilter(type: group.type, id: "") }
                                    }
                                    ForEach(group.options.prefix(30)) { opt in
                                        PillChip(title: opt.label, selected: chosen == opt.id) {
                                            Task { await appState.chooseDiscoverFilter(type: group.type, id: opt.id) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if appState.discoverGroups.count > 2 {
                        Button {
                            withAnimation { filtersExpanded.toggle() }
                        } label: {
                            Text(filtersExpanded ? "收起筛选 ▴" : "展开全部筛选 (\(appState.discoverGroups.count) 维) ▾")
                                .font(.caption2)
                                .foregroundColor(CinemaTheme.gold)
                        }
                        .padding(.top, 2)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(CinemaTheme.surface)
                Divider().background(CinemaTheme.border)
            }

            if appState.discoverLoading && appState.discoverItems.isEmpty {
                ProgressView("正在加载分类剧集…")
                    .tint(CinemaTheme.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let err = appState.discoverError, appState.discoverItems.isEmpty {
                ErrorRetryView(message: err) {
                    Task { await appState.loadDiscover(reset: true) }
                }
            } else {
                ScrollView {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(Array(appState.discoverItems.enumerated()), id: \.element.id) { idx, series in
                            NavigationLink(destination: DetailView(series: series)) {
                                SeriesPosterCard(series: series)
                            }
                            .buttonStyle(.plain)
                            .onAppear {
                                if idx >= appState.discoverItems.count - 6 {
                                    Task { await appState.loadDiscover(reset: false) }
                                }
                            }
                        }
                    }
                    .padding(12)

                    if appState.discoverLoading {
                        ProgressView().tint(CinemaTheme.accent).padding(.vertical, 14)
                    }
                }
                .refreshable {
                    await appState.loadDiscover(reset: true)
                }
            }
        }
    }

    private var rankContent: some View {
        VStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(RankBoard.allCases) { b in
                        PillChip(title: b.rawValue, selected: appState.rankBoard == b) {
                            Task { await appState.selectRankBoard(b) }
                        }
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
            }
            .background(CinemaTheme.surface)
            Divider().background(CinemaTheme.border)

            if appState.rankLoading && appState.rankItems.isEmpty {
                ProgressView("正在加载榜单…")
                    .tint(CinemaTheme.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let err = appState.rankError, appState.rankItems.isEmpty {
                ErrorRetryView(message: err) {
                    Task { await appState.loadRank(reset: true) }
                }
            } else {
                ScrollView {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(Array(appState.rankItems.enumerated()), id: \.element.id) { idx, series in
                            NavigationLink(destination: DetailView(series: series)) {
                                SeriesPosterCard(series: series, rankIndex: idx + 1)
                            }
                            .buttonStyle(.plain)
                            .onAppear {
                                if idx >= appState.rankItems.count - 6 {
                                    Task { await appState.loadRank(reset: false) }
                                }
                            }
                        }
                    }
                    .padding(12)

                    if appState.rankLoading {
                        ProgressView().tint(CinemaTheme.accent).padding(.vertical, 14)
                    }
                }
                .refreshable {
                    await appState.loadRank(reset: true)
                }
            }
        }
    }
}
