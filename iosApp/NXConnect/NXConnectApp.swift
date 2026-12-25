// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI

@main
struct NXConnectApp: App {
    @StateObject private var appState = AppState()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(appState)
                .preferredColorScheme(appState.themeMode.colorScheme)
                .tint(NxTheme.primary)
        }
        .onChange(of: scenePhase) { newPhase in
            switch newPhase {
            case .background:
                appState.tether.handleScenePhaseDidEnterBackground()
            case .active:
                appState.tether.handleScenePhaseDidBecomeActive()
            default:
                break
            }
        }
    }
}
