// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct RootTabView: View {
    @EnvironmentObject var appState: AppState
    @State private var selectedTab = 0

    var body: some View {
        ZStack {
            TabView(selection: $selectedTab) {
                NavigationView {
                    FeedView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label("推荐", systemImage: "flame.fill") }
                .tag(0)

                NavigationView {
                    DiscoverView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label("发现", systemImage: "square.grid.2x2.fill") }
                .tag(1)

                NavigationView {
                    SearchView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label("搜索", systemImage: "magnifyingglass") }
                .tag(2)

                NavigationView {
                    AccountView()
                }
                .navigationViewStyle(.stack)
                .tabItem { Label("我的", systemImage: "person.crop.circle.fill") }
                .tag(3)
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
