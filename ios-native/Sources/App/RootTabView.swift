// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct RootTabView: View {
    @EnvironmentObject var appState: AppState

    var body: some View {
        ZStack {
            TabView(selection: $appState.selectedTab) {
                NavigationView {
                    FeedView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label(MainTab.drama.rawValue, systemImage: MainTab.drama.systemImage) }
                .tag(MainTab.drama)

                NavigationView {
                    VodView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label(MainTab.vod.rawValue, systemImage: MainTab.vod.systemImage) }
                .tag(MainTab.vod)

                NavigationView {
                    LiveView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label(MainTab.live.rawValue, systemImage: MainTab.live.systemImage) }
                .tag(MainTab.live)

                NavigationView {
                    SearchView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label(MainTab.search.rawValue, systemImage: MainTab.search.systemImage) }
                .tag(MainTab.search)

                NavigationView {
                    AccountView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label(MainTab.account.rawValue, systemImage: MainTab.account.systemImage) }
                .tag(MainTab.account)
            }
            .accentColor(CinemaTheme.accent)

            if let toast = appState.toastMessage {
                VStack {
                    Spacer()
                    Text(toast)
                        .font(.subheadline.weight(.medium))
                        .foregroundColor(.white)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .background(Color.black.opacity(0.84))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        .padding(.bottom, 76)
                        .transition(.opacity.combined(with: .move(edge: .bottom)))
                }
                .allowsHitTesting(false)
                .animation(.easeInOut(duration: 0.2), value: appState.toastMessage)
            }
        }
        .fullScreenCover(item: $appState.activePlayback) { launch in
            PlayerView(launch: launch)
                .environmentObject(appState)
        }
        .task {
            await appState.checkForUpdates(silent: true)
        }
    }
}
