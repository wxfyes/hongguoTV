// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct SearchView: View {
    @EnvironmentObject var appState: AppState
    @FocusState private var focused: Bool
    private let columns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    var body: some View {
        VStack(spacing: 0) {
            // Search Input Bar
            HStack(spacing: 8) {
                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass")
                        .foregroundColor(CinemaTheme.textMuted)
                    TextField("搜索短剧、漫剧、剧名关键词", text: $appState.searchQuery)
                        .foregroundColor(.white)
                        .submitLabel(.search)
                        .focused($focused)
                        .onSubmit {
                            focused = false
                            Task { await appState.performSearch(reset: true) }
                        }
                        .onChange(of: appState.searchQuery) { newValue in
                            Task { await appState.updateSuggestions(for: newValue) }
                        }
                    if !appState.searchQuery.isEmpty {
                        Button {
                            appState.searchQuery = ""
                            appState.searchSuggestions = []
                            appState.searchItems = []
                            appState.searchError = nil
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
                    Task { await appState.performSearch(reset: true) }
                }
                .font(.subheadline.weight(.semibold))
                .foregroundColor(CinemaTheme.accent)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(CinemaTheme.surface)

            Divider().background(CinemaTheme.border)

            if !appState.searchSuggestions.isEmpty && focused {
                List(appState.searchSuggestions, id: \.self) { word in
                    Button {
                        focused = false
                        Task { await appState.performSearch(keyword: word, reset: true) }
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
            } else if appState.searchLoading && appState.searchItems.isEmpty {
                ProgressView("正在搜索…")
                    .tint(CinemaTheme.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let err = appState.searchError, appState.searchItems.isEmpty {
                ErrorRetryView(message: err) {
                    Task { await appState.performSearch(reset: true) }
                }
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
                // Search History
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
                                        Task { await appState.performSearch(keyword: word, reset: true) }
                                    }
                                }
                            }
                        } else {
                            VStack(spacing: 10) {
                                Image(systemName: "magnifyingglass")
                                    .font(.system(size: 38))
                                    .foregroundColor(CinemaTheme.textMuted)
                                Text("输入剧名即可搜索红果短剧与漫剧")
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
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationTitle("搜索")
        .navigationBarTitleDisplayMode(.inline)
    }
}
