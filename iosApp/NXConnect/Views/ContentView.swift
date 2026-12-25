// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var appState: AppState
    @State private var selectedTab: Tab = .connect

    enum Tab: Hashable {
        case connect
        case gallery
        case live
        case tether
        case tools
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            TabView(selection: $selectedTab) {
                ConnectView()
                    .tabItem {
                        Label(LocalizedStringKey("tab.connect"), systemImage: "camera.aperture")
                    }
                    .tag(Tab.connect)

                GalleryView()
                    .tabItem {
                        Label(LocalizedStringKey("tab.gallery"), systemImage: "photo.on.rectangle.angled")
                    }
                    .tag(Tab.gallery)

                if !appState.isConnected || appState.profile.supportsRemote {
                    LiveView()
                        .tabItem {
                            Label(LocalizedStringKey("tab.live"), systemImage: "viewfinder")
                        }
                        .tag(Tab.live)

                    TetherView()
                        .tabItem {
                            Label(LocalizedStringKey("tab.tether"), systemImage: "arrow.down.circle")
                        }
                        .tag(Tab.tether)

                    ToolsHubView()
                        .tabItem {
                            Label(LocalizedStringKey("tab.tools"), systemImage: "slider.horizontal.3")
                        }
                        .tag(Tab.tools)
                }
            }
            .safeAreaInset(edge: .top, spacing: 0) {
                if appState.shouldShowResignReminder || (appState.isConnected && appState.profile.hasLutConflictWarning && !appState.dismissLutConflictBanner) {
                    VStack(spacing: 0) {
                        if appState.shouldShowResignReminder {
                            resignBanner
                        }
                        if appState.isConnected && appState.profile.hasLutConflictWarning && !appState.dismissLutConflictBanner {
                            lutConflictBanner
                        }
                    }
                }
            }

            if let toast = appState.toastMessage {
                Text(toast)
                    .font(.footnote.weight(.medium))
                    .foregroundColor(.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Color.black.opacity(0.82))
                    .clipShape(Capsule())
                    .padding(.bottom, 72)
                    .transition(.opacity.combined(with: .move(edge: .bottom)))
            }
        }
        .background(NxTheme.background.ignoresSafeArea())
        .animation(.easeInOut(duration: 0.2), value: appState.toastMessage)
        .onChange(of: appState.isConnected) { connected in
            if connected && selectedTab == .connect && appState.profile.isReframeOnly {
                selectedTab = .gallery
            }
            if !connected && (selectedTab == .live || selectedTab == .tether || selectedTab == .tools) {
                selectedTab = .connect
            }
        }
    }

    private var resignBanner: some View {
        HStack(spacing: 10) {
            Image(systemName: "clock.badge.exclamationmark")
                .foregroundColor(NxTheme.warn)
            Text(String(format: NSLocalizedString("banner.resign_fmt", comment: ""), appState.daysUntilResign))
                .font(.caption.weight(.medium))
                .foregroundColor(NxTheme.onSurface)
            Spacer()
            Button(LocalizedStringKey("banner.resign_reset")) {
                appState.markResignedToday()
            }
            .font(.caption.weight(.semibold))
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(NxTheme.tertiaryContainer)
    }

    private var lutConflictBanner: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundColor(NxTheme.warn)
            Text(LocalizedStringKey("banner.lut_conflict"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurface)
            Spacer()
            Button {
                appState.dismissLutConflictBanner = true
            } label: {
                Image(systemName: "xmark")
                    .font(.caption.weight(.bold))
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(NxTheme.primaryContainer)
    }
}

/// Groups Shutter Sound, offline multi-frame Denoise, and Metol LUT (gated by `FirmwareProfile.supportsLut`) inside one clean tab.
struct ToolsHubView: View {
    @EnvironmentObject private var appState: AppState
    @State private var selection: Tool = .stack

    enum Tool: Hashable {
        case sound
        case stack
        case lut
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("", selection: $selection) {
                    Text(LocalizedStringKey("tools.sound")).tag(Tool.sound)
                    Text(LocalizedStringKey("tools.stack")).tag(Tool.stack)
                    if appState.profile.supportsLut {
                        Text(LocalizedStringKey("tools.lut")).tag(Tool.lut)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(NxTheme.surfaceLow)

                Group {
                    switch selection {
                    case .lut where appState.profile.supportsLut:
                        LutView()
                    case .stack:
                        StackView()
                    default:
                        SoundView()
                    }
                }
            }
            .background(NxTheme.background)
            .navigationTitle(LocalizedStringKey("tab.tools"))
            .navigationBarTitleDisplayMode(.inline)
        }
        .onAppear {
            if selection == .lut && !appState.profile.supportsLut {
                selection = appState.isConnected ? .sound : .stack
            }
        }
        .onChange(of: appState.profile.supportsLut) { supportsLut in
            if !supportsLut && selection == .lut {
                selection = appState.isConnected ? .sound : .stack
            }
        }
    }
}
