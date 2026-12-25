// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI

struct ConnectView: View {
    @EnvironmentObject private var appState: AppState
    @ObservedObject private var wifi = CameraSession.shared

    @State private var manualIp: String = CameraDiscovery.cachedIp ?? ""
    @State private var manualPort: String = ""
    @State private var showAdvanced = false
    @State private var showHelp = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 14) {
                    connectionHeaderCard
                    if appState.isConnected {
                        connectedOverviewCard
                    }
                    discoveryCard
                    settingsCard
                    helpDisclosureCard
                }
                .padding(16)
                .padding(.bottom, 20)
            }
            .background(NxTheme.background)
            .navigationTitle("NXConnect")
            .toolbar {
                if appState.isConnected {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button(LocalizedStringKey("action.refresh")) {
                            Task { await appState.refreshStatus() }
                        }
                    }
                }
            }
        }
    }

    private var connectionHeaderCard: some View {
        HStack(spacing: 12) {
            Circle()
                .fill(appState.isConnected ? NxTheme.ok : (wifi.isOnWiFi ? NxTheme.warn : NxTheme.outline))
                .frame(width: 10, height: 10)
            VStack(alignment: .leading, spacing: 2) {
                Text(
                    appState.isConnected
                        ? "\(appState.cameraInfo?.model ?? "Samsung NX") · \(appState.client?.ip ?? "")"
                        : NSLocalizedString("connect.status.idle", comment: "")
                )
                .font(.headline)
                .foregroundColor(NxTheme.onSurface)

                Text("\(wifi.interfaceDescription) · \(CameraDiscovery.localWiFiIPv4() ?? "—")")
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }
            Spacer()
            if appState.isConnected {
                Button(LocalizedStringKey("connect.disconnect")) {
                    appState.disconnect()
                }
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.error)
            }
        }
        .nxCard()
    }

    private var connectedOverviewCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(appState.profile.displayName)
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(NxTheme.secondaryContainer)
                    .foregroundColor(NxTheme.secondary)
                    .clipShape(Capsule())

                if let caps = appState.client?.caps, caps.isV2 {
                    Text("v2 · \(caps.shortFeatureList.joined(separator: " · "))")
                        .font(.caption2)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
                Spacer()
            }

            Divider()

            infoRow(NSLocalizedString("info.model", comment: ""), appState.cameraInfo?.model ?? "—")
            infoRow(NSLocalizedString("info.firmware", comment: ""), appState.cameraInfo?.firmware ?? "—")
            if let mac = appState.cameraInfo?.mac {
                infoRow("MAC", mac)
            }
            if let battPct = appState.cameraInfo?.batteryPercent ?? appState.cameraStatus?.batteryPercent {
                infoRow(NSLocalizedString("info.battery", comment: ""), "\(battPct)%")
            } else if let lvl = appState.cameraStatus?.batteryLevel {
                let chg = appState.cameraStatus?.charging == true ? " ⚡" : ""
                infoRow(NSLocalizedString("info.battery", comment: ""), "Lv \(lvl)\(chg)")
            }
            if let mode = appState.cameraStatus?.mode, !mode.isEmpty, mode.uppercased() != "UNKNOWN" {
                infoRow(NSLocalizedString("info.mode", comment: ""), mode)
            }
            if let free = appState.cameraInfo?.sdAvailableBytes,
               let total = appState.cameraInfo?.sdTotalBytes {
                infoRow("SD", "\(NxURL.formatBytes(free)) / \(NxURL.formatBytes(total))")
            }

            if let client = appState.client, client.caps.timeSync {
                Button {
                    Task { await appState.syncCameraTime() }
                } label: {
                    Label(LocalizedStringKey("connect.sync_time"), systemImage: "clock.arrow.2.circlepath")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .padding(.top, 4)
            }
        }
        .nxCard()
    }

    private var discoveryCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LocalizedStringKey("connect.section.discover"))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            Button {
                Task { await appState.autoDiscover() }
            } label: {
                HStack {
                    if appState.isDiscovering {
                        ProgressView()
                            .tint(.white)
                            .scaleEffect(0.85)
                    } else {
                        Image(systemName: "magnifyingglass")
                    }
                    Text(LocalizedStringKey("connect.auto_discover"))
                        .fontWeight(.semibold)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)
            }
            .buttonStyle(.borderedProminent)
            .disabled(appState.isDiscovering)

            HStack(spacing: 8) {
                TextField(LocalizedStringKey("connect.ip_placeholder"), text: $manualIp)
                    .keyboardType(.decimalPad)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .padding(.horizontal, 12)
                    .padding(.vertical, 9)
                    .background(NxTheme.surfaceVariant)
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))

                Button(LocalizedStringKey("connect.btn_connect")) {
                    let parsedPort = Int(manualPort.trimmingCharacters(in: .whitespaces))
                    Task { await appState.connectManual(ip: manualIp, port: parsedPort) }
                }
                .buttonStyle(.bordered)
                .disabled(appState.isDiscovering)
            }

            DisclosureGroup(NSLocalizedString("connect.advanced_port", comment: ""), isExpanded: $showAdvanced) {
                TextField(NSLocalizedString("connect.port_placeholder", comment: ""), text: $manualPort)
                    .keyboardType(.numberPad)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(NxTheme.surfaceVariant)
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    .padding(.top, 6)
            }
            .font(.caption)
            .foregroundColor(NxTheme.onSurfaceVariant)

            if !appState.statusMessage.isEmpty {
                Text(appState.statusMessage)
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }
            if let err = appState.lastError {
                Text(err)
                    .font(.caption)
                    .foregroundColor(NxTheme.error)
            }
        }
        .nxCard()
    }

    private var settingsCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LocalizedStringKey("connect.section.preferences"))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            Picker(LocalizedStringKey("settings.theme"), selection: $appState.themeMode) {
                Text(LocalizedStringKey("settings.theme.system")).tag(NxTheme.Mode.system)
                Text(LocalizedStringKey("settings.theme.light")).tag(NxTheme.Mode.light)
                Text(LocalizedStringKey("settings.theme.dark")).tag(NxTheme.Mode.dark)
            }
            .pickerStyle(.segmented)

            HStack {
                Image(systemName: "signature")
                    .foregroundColor(NxTheme.onSurfaceVariant)
                Text(String(format: NSLocalizedString("settings.resign_days_fmt", comment: ""), appState.daysUntilResign))
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
                Spacer()
                Button(LocalizedStringKey("banner.resign_reset")) {
                    appState.markResignedToday()
                }
                .font(.caption.weight(.semibold))
            }
        }
        .nxCard()
    }

    private var helpDisclosureCard: some View {
        DisclosureGroup(NSLocalizedString("connect.help_title", comment: ""), isExpanded: $showHelp) {
            Text(LocalizedStringKey("connect.help_body"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 6)
        }
        .font(.subheadline.weight(.medium))
        .foregroundColor(NxTheme.onSurface)
        .nxCard()
    }

    private func infoRow(_ label: String, _ value: String) -> some View {
        HStack {
            Text(label)
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
            Spacer()
            Text(value)
                .font(.subheadline.weight(.medium))
                .foregroundColor(NxTheme.onSurface)
                .textSelection(.enabled)
        }
    }
}
