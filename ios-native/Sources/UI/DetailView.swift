// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct DetailView: View {
    @EnvironmentObject var appState: AppState
    let series: Series

    @State private var detail: DramaDetail?
    @State private var related: [RelatedWork] = []
    @State private var loading = true
    @State private var error: String?
    @State private var selectedGroup = 0

    private let groupSize = 30
    private let epColumns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 5)

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                // Header card
                HStack(alignment: .top, spacing: 14) {
                    AsyncImage(url: URL(string: series.cover)) { phase in
                        switch phase {
                        case .success(let img): img.resizable().scaledToFill()
                        default: CinemaTheme.elevated
                        }
                    }
                    .frame(width: 112, height: 156)
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(CinemaTheme.border, lineWidth: 1))

                    VStack(alignment: .leading, spacing: 8) {
                        Text(series.title)
                            .font(.headline.bold())
                            .foregroundColor(.white)
                            .lineLimit(2)

                        if !series.badge.isEmpty {
                            Text(series.badge)
                                .font(.caption.weight(.medium))
                                .foregroundColor(CinemaTheme.gold)
                        }
                        if !series.tags.isEmpty {
                            Text(series.tags)
                                .font(.caption2)
                                .foregroundColor(CinemaTheme.textMuted)
                                .lineLimit(2)
                        }
                        if !series.description.isEmpty {
                            Text(series.description)
                                .font(.caption)
                                .foregroundColor(CinemaTheme.textSecondary)
                                .lineLimit(4)
                        }
                        Spacer(minLength: 0)
                    }
                }

                // Action buttons
                let hist = LocalStore.shared.historyFor(series.id)
                HStack(spacing: 10) {
                    Button {
                        guard let d = detail else { return }
                        let idx = hist?.episodeIndex ?? 0
                        let pos = hist?.positionMs ?? 0
                        appState.startPlayback(detail: d, episodeIndex: idx, positionMs: pos, related: related)
                    } label: {
                        HStack {
                            Image(systemName: "play.fill")
                            Text(hist != nil ? "继续观看 第\(hist!.episodeIndex + 1)集" : "立即播放 第1集")
                                .font(.subheadline.weight(.semibold))
                        }
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(detail != nil ? CinemaTheme.accent : CinemaTheme.elevated)
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    .disabled(detail == nil)

                    Button {
                        appState.toggleFavorite(series)
                    } label: {
                        let fav = appState.isFavorite(series.id)
                        Image(systemName: fav ? "bookmark.fill" : "bookmark")
                            .font(.title3)
                            .foregroundColor(fav ? CinemaTheme.gold : CinemaTheme.textSecondary)
                            .frame(width: 46, height: 42)
                            .background(CinemaTheme.elevated)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                }

                // Episodes
                if loading {
                    ProgressView("正在加载全部分集…")
                        .tint(CinemaTheme.accent)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 32)
                } else if let err = error {
                    ErrorRetryView(message: err) {
                        Task { await loadData() }
                    }
                    .frame(height: 180)
                } else if let d = detail {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            Text("选集（共 \(d.episodes.count) 集）")
                                .font(.subheadline.weight(.semibold))
                                .foregroundColor(.white)
                            Spacer()
                        }

                        let groupCount = max(1, (d.episodes.count + groupSize - 1) / groupSize)
                        if groupCount > 1 {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(0..<groupCount, id: \.self) { g in
                                        let s = g * groupSize + 1
                                        let e = min((g + 1) * groupSize, d.episodes.count)
                                        PillChip(title: "\(s)-\(e)", selected: selectedGroup == g) {
                                            selectedGroup = g
                                        }
                                    }
                                }
                            }
                        }

                        let startIdx = min(selectedGroup, groupCount - 1) * groupSize
                        let endIdx = min(startIdx + groupSize, d.episodes.count)
                        LazyVGrid(columns: epColumns, spacing: 8) {
                            ForEach(startIdx..<endIdx, id: \.self) { idx in
                                let isLast = hist?.episodeIndex == idx
                                Button {
                                    appState.startPlayback(detail: d, episodeIndex: idx, positionMs: 0, related: related)
                                } label: {
                                    Text("\(idx + 1)")
                                        .font(.subheadline.weight(isLast ? .bold : .medium))
                                        .foregroundColor(isLast ? CinemaTheme.accent : .white)
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 10)
                                        .background(isLast ? CinemaTheme.accent.opacity(0.18) : CinemaTheme.elevated)
                                        .clipShape(RoundedRectangle(cornerRadius: 8))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 8)
                                                .stroke(isLast ? CinemaTheme.accent : CinemaTheme.border, lineWidth: 1)
                                        )
                                }
                            }
                        }
                    }
                }

                // Related Seasons & Works
                if !related.isEmpty {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("相关季与同系列作品")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
                                ForEach(related) { work in
                                    NavigationLink(destination: DetailView(series: work.series)) {
                                        SeriesPosterCard(series: work.series, subtitle: work.label)
                                            .frame(width: 112)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .padding(.top, 6)
                }
            }
            .padding(16)
        }
        .background(CinemaTheme.bg.ignoresSafeArea())
        .navigationTitle(series.title)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: series.id) {
            await loadData()
        }
    }

    private func loadData() async {
        loading = true
        error = nil
        do {
            async let det = HongguoAPI.shared.fetchDetail(series: series)
            async let rel = HongguoAPI.shared.fetchRelated(seriesId: series.id)
            let d = try await det
            let r = (try? await rel) ?? []
            self.detail = d
            self.related = r
            if let hist = LocalStore.shared.historyFor(series.id) {
                self.selectedGroup = max(0, hist.episodeIndex / groupSize)
            }
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }
}
