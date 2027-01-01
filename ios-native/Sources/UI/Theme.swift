// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

enum CinemaTheme {
    static let bg = Color(red: 0.055, green: 0.067, blue: 0.090)
    static let surface = Color(red: 0.090, green: 0.110, blue: 0.145)
    static let elevated = Color(red: 0.130, green: 0.155, blue: 0.200)
    static let border = Color.white.opacity(0.08)
    static let accent = Color(red: 0.945, green: 0.275, blue: 0.325)
    static let gold = Color(red: 0.961, green: 0.769, blue: 0.318)
    static let textPrimary = Color.white
    static let textSecondary = Color.white.opacity(0.70)
    static let textMuted = Color.white.opacity(0.45)
}

struct PillChip: View {
    let title: String
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.caption.weight(selected ? .semibold : .regular))
                .foregroundColor(selected ? .white : CinemaTheme.textSecondary)
                .padding(.horizontal, 13)
                .padding(.vertical, 6)
                .background(selected ? CinemaTheme.accent : CinemaTheme.elevated)
                .clipShape(Capsule())
                .overlay(
                    Capsule().stroke(selected ? Color.clear : CinemaTheme.border, lineWidth: 1)
                )
        }
        .buttonStyle(.plain)
    }
}

struct PosterImage: View {
    let urlString: String
    var badge: String = ""

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            AsyncImage(url: URL(string: urlString)) { phase in
                switch phase {
                case .success(let img):
                    img.resizable().scaledToFill()
                case .failure:
                    CinemaTheme.elevated.overlay(
                        Image(systemName: "film").foregroundColor(CinemaTheme.textMuted)
                    )
                default:
                    CinemaTheme.elevated
                }
            }
            .frame(minWidth: 0, maxWidth: .infinity)
            .aspectRatio(0.72, contentMode: .fill)
            .clipped()

            LinearGradient(
                colors: [.clear, Color.black.opacity(0.68)],
                startPoint: .center,
                endPoint: .bottom
            )

            if !badge.isEmpty {
                Text(badge)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.white)
                    .lineLimit(1)
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(Color.black.opacity(0.72))
                    .clipShape(RoundedRectangle(cornerRadius: 4))
                    .padding(5)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 9))
        .overlay(RoundedRectangle(cornerRadius: 9).stroke(CinemaTheme.border, lineWidth: 1))
    }
}

struct SeriesPosterCard: View {
    let series: Series
    var rankIndex: Int? = nil
    var subtitle: String? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .bottomLeading) {
                AsyncImage(url: URL(string: series.cover)) { phase in
                    switch phase {
                    case .success(let img):
                        img.resizable().scaledToFill()
                    case .failure:
                        CinemaTheme.elevated.overlay(
                            Image(systemName: "film").foregroundColor(CinemaTheme.textMuted)
                        )
                    default:
                        CinemaTheme.elevated
                    }
                }
                .frame(minWidth: 0, maxWidth: .infinity)
                .aspectRatio(0.72, contentMode: .fill)
                .clipped()

                LinearGradient(
                    colors: [.clear, Color.black.opacity(0.78)],
                    startPoint: .center,
                    endPoint: .bottom
                )

                if let rank = rankIndex {
                    VStack {
                        HStack {
                            Text("#\(rank)")
                                .font(.caption2.bold())
                                .foregroundColor(rank == 3 ? .black : .white)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(rankColor(rank))
                                .clipShape(RoundedRectangle(cornerRadius: 5))
                                .padding(6)
                            Spacer()
                        }
                        Spacer()
                    }
                }

                if !series.badge.isEmpty {
                    HStack {
                        Spacer()
                        Text(series.badge)
                            .font(.system(size: 10, weight: .medium))
                            .foregroundColor(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Color.black.opacity(0.70))
                            .clipShape(RoundedRectangle(cornerRadius: 4))
                            .padding(5)
                    }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 9))
            .overlay(RoundedRectangle(cornerRadius: 9).stroke(CinemaTheme.border, lineWidth: 1))

            Text(series.title)
                .font(.caption.weight(.medium))
                .foregroundColor(CinemaTheme.textPrimary)
                .lineLimit(1)

            if let sub = subtitle, !sub.isEmpty {
                Text(sub)
                    .font(.caption2)
                    .foregroundColor(CinemaTheme.textMuted)
                    .lineLimit(1)
            }
        }
    }

    private func rankColor(_ rank: Int) -> Color {
        switch rank {
        case 1: return Color(red: 0.90, green: 0.22, blue: 0.21)
        case 2: return Color(red: 0.98, green: 0.55, blue: 0.00)
        case 3: return CinemaTheme.gold
        default: return Color.black.opacity(0.70)
        }
    }
}

struct ErrorRetryView: View {
    let message: String
    let onRetry: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "wifi.exclamationmark")
                .font(.system(size: 36))
                .foregroundColor(CinemaTheme.textMuted)
            Text(message)
                .font(.subheadline)
                .foregroundColor(CinemaTheme.textSecondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 28)
            Button(action: onRetry) {
                Label("重新加载", systemImage: "arrow.clockwise")
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 9)
                    .background(CinemaTheme.accent)
                    .clipShape(Capsule())
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

func formatTimeMs(_ ms: Int64) -> String {
    let sec = max(0, Int(ms / 1000))
    let m = sec / 60
    let s = sec % 60
    return String(format: "%02d:%02d", m, s)
}
