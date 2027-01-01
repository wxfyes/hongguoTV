// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import SwiftUI

@main
struct HongguoIOSApp: App {
    @StateObject private var appState = AppState()

    init() {
        // Configure audio session for playback (enables sound with silent switch + Picture-in-Picture)
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .moviePlayback, options: [])
        try? session.setActive(true)
        // Warm local loopback decryption proxy
        _ = try? LocalDecryptServer.shared.ensureStarted()
    }

    var body: some Scene {
        WindowGroup {
            RootTabView()
                .environmentObject(appState)
                .preferredColorScheme(.dark)
        }
    }
}
