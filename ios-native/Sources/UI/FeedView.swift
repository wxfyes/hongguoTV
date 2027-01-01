// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct FeedView: View {
    @EnvironmentObject var appState: AppState
    private let columns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    var body: some View {
        VStack(spacing: 0) {
            // Channel Pills
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(FeedChannel.allCases) { channel in
                        PillChip(title: channel.rawValue, selected: appState.feedChannel == channel) {
                            Task { await appState.selectFeedChannel(channel) }
                        }
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
            }
            .background(CinemaTheme.surface)

            Divider().background(CinemaTheme.border)

            if appState.feedLoading && appState.feedItems.isEmpty {
                ProgressView("正在加载推荐短剧…")
                    .tint(CinemaTheme.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let err = appState.feedError, appState.feedItems.isEmpty {
                ErrorRetryView(message: err) {
                    Task { await appState.loadFeed(reset: true) }
                }
            } else {
                ScrollView {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(Array(appState.feedItems.enumerated()), id: \.element.id) { idx, series in
                            NavigationLink(destination: DetailView(series: series)) {
                                SeriesPosterCard(series: series)
                            }
                            .buttonStyle(.plain)
                            .onAppear {
                                // Trigger infinite auto-scroll pagination when approaching bottom
                                if idx >= appState.feedItems.count - 6 {
                                    Task { await appState.loadFeed(reset: false) }
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.top, 12)
                    .padding(.bottom, 24)

                    if appState.feedLoadingMore {
                        ProgressView("正在加载更多…")
                            .tint(CinemaTheme.accent)
                            .padding(.vertical, 16)
                    } else if !appState.feedHasMore && !appState.feedItems.isEmpty {
                        Text("已到底部，下拉可刷新新剧")
                            .font(.caption)
                            .foregroundColor(CinemaTheme.textMuted)
                            .padding(.vertical, 16)
                    }
                }
                .refreshable {
                    await appState.loadFeed(reset: true)
                }
            }
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationTitle("红果短剧")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    Task { await appState.loadFeed(reset: true) }
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .foregroundColor(CinemaTheme.textSecondary)
                }
            }
        }
        .task {
            await appState.ensureFeedLoaded()
        }
    }
}
