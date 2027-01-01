// SPDX-License-Identifier: GPL-3.0-only
// Dual-mode search: Hongguo Short Drama + Multi-Site Aggregated VOD with live pinyin suggestions
import SwiftUI

struct SearchView: View {
    @EnvironmentObject var appState: AppState
    @FocusState private var focused: Bool

    @State private var searchMode = 0 // 0=搜短剧, 1=搜影视
    @State private var vodSuggestions: [String] = []
    @State private var vodResults: [VodItem] = []
    @State private var vodLoading = false
    @State private var vodError: String?
    @State private var activeVodItem: VodItem?

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    private var activeSuggestions: [String] {
        searchMode == 0 ? appState.searchSuggestions : vodSuggestions
    }

    var body: some View {
        VStack(spacing: 0) {
            // Mode Switcher: Short Drama / VOD
            HStack(spacing: 8) {
                modeChip("红果短剧", tag: 0)
                modeChip("全站影视", tag: 1)
                Spacer()
            }
            .padding(.horizontal, 14)
            .padding(.top, 8)
            .background(CinemaTheme.surface)

            // Search Input Bar
            HStack(spacing: 8) {
                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass")
                        .foregroundColor(CinemaTheme.textMuted)
                    TextField(
                        searchMode == 0 ? "搜索短剧、漫剧、剧名关键词" : "搜索电影、电视剧、动漫（支持拼音首字母）",
                        text: $appState.searchQuery
                    )
                    .foregroundColor(.white)
                    .submitLabel(.search)
                    .focused($focused)
                    .onSubmit {
                        focused = false
                        triggerSearch()
                    }
                    .onChange(of: appState.searchQuery) { newValue in
                        Task { await refreshSuggestions(for: newValue) }
                    }
                    if !appState.searchQuery.isEmpty {
                        Button {
                            appState.searchQuery = ""
                            appState.searchSuggestions = []
                            appState.searchItems = []
                            appState.searchError = nil
                            vodSuggestions = []
                            vodResults = []
                            vodError = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundColor(CinemaTheme.textMuted)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(CinemaTheme.elevated)
                .clipShape(RoundedRectangle(cornerRadius: 10))

                Button("搜索") {
                    focused = false
                    triggerSearch()
                }
                .font(.subheadline.weight(.semibold))
                .foregroundColor(CinemaTheme.accent)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(CinemaTheme.surface)

            Divider().background(CinemaTheme.border)

            if !activeSuggestions.isEmpty && focused {
                List(activeSuggestions, id: \.self) { word in
                    Button {
                        focused = false
                        appState.searchQuery = word
                        triggerSearch(keyword: word)
                    } label: {
                        HStack {
                            Image(systemName: "magnifyingglass")
                                .font(.caption)
                                .foregroundColor(CinemaTheme.textMuted)
                            Text(word).foregroundColor(.white)
                            Spacer()
                        }
                    }
                    .listRowBackground(CinemaTheme.bg)
                }
                .listStyle(.plain)
            } else if searchMode == 0 {
                dramaResultBody
            } else {
                vodResultBody
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationBarHidden(true)
        .fullScreenCover(item: $activeVodItem) { item in
            let sites = VodStore.shared.loadAllSites()
            let site = sites.first(where: { $0.key == item.siteKey }) ?? VodStore.defaultSites[0]
            VodPlayerView(site: site, item: item)
                .environmentObject(appState)
        }
    }

    private func modeChip(_ title: String, tag: Int) -> some View {
        let sel = searchMode == tag
        return Button {
            searchMode = tag
            if !appState.searchQuery.trimmingCharacters(in: .whitespaces).isEmpty {
                triggerSearch()
            }
        } label: {
            Text(title)
                .font(.caption.weight(sel ? .bold : .medium))
                .foregroundColor(sel ? .white : CinemaTheme.textSecondary)
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .background(sel ? CinemaTheme.accent : CinemaTheme.elevated)
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private var dramaResultBody: some View {
        if appState.searchLoading && appState.searchItems.isEmpty {
            ProgressView("正在搜索短剧…")
                .tint(CinemaTheme.accent)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if let err = appState.searchError, appState.searchItems.isEmpty {
            ErrorRetryView(message: err) { triggerSearch() }
        } else if !appState.searchItems.isEmpty {
            ScrollView {
                LazyVGrid(columns: columns, spacing: 14) {
                    ForEach(Array(appState.searchItems.enumerated()), id: \.element.id) { idx, series in
                        NavigationLink(destination: DetailView(series: series)) {
                            SeriesPosterCard(series: series)
                        }
                        .buttonStyle(.plain)
                        .onAppear {
                            if idx >= appState.searchItems.count - 6 {
                                Task { await appState.performSearch(reset: false) }
                            }
                        }
                    }
                }
                .padding(12)

                if appState.searchLoading {
                    ProgressView("正在加载更多结果…")
                        .tint(CinemaTheme.accent)
                        .padding(.vertical, 14)
                }
            }
        } else {
            historyBody
        }
    }

    @ViewBuilder
    private var vodResultBody: some View {
        if vodLoading && vodResults.isEmpty {
            ProgressView("正在全站并发聚合搜片…")
                .tint(CinemaTheme.accent)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if let err = vodError, vodResults.isEmpty {
            ErrorRetryView(message: err) { triggerSearch() }
        } else if !vodResults.isEmpty {
            ScrollView {
                LazyVGrid(columns: columns, spacing: 14) {
                    ForEach(vodResults, id: \.uniqueKey) { item in
                        Button {
                            activeVodItem = item
                        } label: {
                            VStack(alignment: .leading, spacing: 5) {
                                PosterImage(urlString: item.cover, badge: item.remarks)
                                Text(item.title)
                                    .font(.caption.weight(.medium))
                                    .foregroundColor(.white)
                                    .lineLimit(1)
                                Text(item.siteName)
                                    .font(.system(size: 10))
                                    .foregroundColor(CinemaTheme.gold)
                                    .lineLimit(1)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(12)
            }
        } else {
            historyBody
        }
    }

    private var historyBody: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if !appState.searchHistory.isEmpty {
                    HStack {
                        Text("搜索历史")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(CinemaTheme.textSecondary)
                        Spacer()
                        Button("清空") {
                            LocalStore.shared.clearSearchHistory()
                            appState.refreshLocalLibrary()
                        }
                        .font(.caption)
                        .foregroundColor(CinemaTheme.textMuted)
                    }
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 84), spacing: 8)], alignment: .leading, spacing: 8) {
                        ForEach(appState.searchHistory, id: \.self) { word in
                            PillChip(title: word, selected: false) {
                                focused = false
                                appState.searchQuery = word
                                triggerSearch(keyword: word)
                            }
                        }
                    }
                } else {
                    VStack(spacing: 10) {
                        Image(systemName: "magnifyingglass")
                            .font(.system(size: 38))
                            .foregroundColor(CinemaTheme.textMuted)
                        Text(searchMode == 0 ? "输入剧名搜索红果短剧与漫剧" : "输入片名或拼音首字母聚合搜索 8 大影视站")
                            .font(.subheadline)
                            .foregroundColor(CinemaTheme.textMuted)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                }
            }
            .padding(16)
        }
    }

    private func refreshSuggestions(for query: String) async {
        if searchMode == 0 {
            await appState.updateSuggestions(for: query)
        } else {
            let clean = query.trimmingCharacters(in: .whitespacesAndNewlines)
            if clean.isEmpty { vodSuggestions = []; return }
            let list = await MacCmsClient.shared.fetchSuggestions(query: clean)
            if appState.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines) == clean {
                vodSuggestions = list
            }
        }
    }

    private func triggerSearch(keyword: String? = nil) {
        let kw = (keyword ?? appState.searchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !kw.isEmpty else { return }
        if searchMode == 0 {
            Task { await appState.performSearch(keyword: kw, reset: true) }
        } else {
            LocalStore.shared.addSearchHistory(kw)
            appState.refreshLocalLibrary()
            vodSuggestions = []
            vodResults = []
            vodError = nil
            vodLoading = true
            Task {
                let sites = VodStore.shared.loadAllSites()
                let items = await MacCmsClient.shared.aggregateSearch(sites: sites, keyword: kw, maxSites: 6)
                vodResults = items
                if items.isEmpty {
                    vodError = "未搜到「\(kw)」相关影视资源，换个关键词试试"
                }
                vodLoading = false
            }
        }
    }
}
