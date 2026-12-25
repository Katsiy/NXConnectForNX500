// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI

struct TetherView: View {
    @EnvironmentObject private var appState: AppState

    var body: some View {
        TetherContentView(tether: appState.tether)
    }
}

private struct TetherContentView: View {
    @EnvironmentObject private var appState: AppState
    @ObservedObject var tether: TetherCoordinator

    var body: some View {
        NavigationStack {
            ZStack {
                if let client = appState.client, !client.isReframeOnly {
                    ScrollView {
                        VStack(spacing: 14) {
                            statusCard(client: client)
                            modeCard
                            statsCard
                            pocketHintCard
                        }
                        .padding(16)
                    }
                    .background(NxTheme.background)
                } else {
                    VStack(spacing: 10) {
                        Image(systemName: "arrow.down.circle")
                            .font(.largeTitle)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                        Text(LocalizedStringKey("tether.error.unsupported"))
                            .font(.subheadline)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                            .multilineTextAlignment(.center)
                            .padding()
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(NxTheme.background)
                }

                if tether.pocketDimEnabled && tether.isRunning {
                    pocketDimOverlay
                }
            }
            .navigationTitle(LocalizedStringKey("tab.tether"))
            .navigationBarTitleDisplayMode(.inline)
        }
    }

    private func statusCard(client: NxCameraClient) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Circle()
                    .fill(tether.isConnected ? NxTheme.ok : (tether.isRunning ? NxTheme.warn : NxTheme.outline))
                    .frame(width: 10, height: 10)
                Text(
                    tether.isConnected
                        ? NSLocalizedString("tether.status.listening", comment: "")
                        : (tether.isRunning
                            ? NSLocalizedString("tether.status.reconnecting", comment: "")
                            : NSLocalizedString("tether.status.stopped", comment: ""))
                )
                .font(.headline)
                .foregroundColor(NxTheme.onSurface)
                Spacer()
            }

            if let active = tether.activeFileName {
                HStack(spacing: 8) {
                    ProgressView().scaleEffect(0.8)
                    Text(active)
                        .font(.caption.monospaced())
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
            }

            if let err = tether.lastError {
                Text(err)
                    .font(.caption)
                    .foregroundColor(NxTheme.error)
            }

            HStack(spacing: 10) {
                Button {
                    if tether.isRunning {
                        tether.stop()
                    } else {
                        tether.start(client: client)
                    }
                } label: {
                    Label(
                        LocalizedStringKey(tether.isRunning ? "tether.stop" : "tether.start"),
                        systemImage: tether.isRunning ? "stop.fill" : "play.fill"
                    )
                    .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(tether.isRunning ? NxTheme.error : NxTheme.primary)
                .disabled(!client.caps.fsEvents)

                if tether.isRunning {
                    Button {
                        tether.setPocketDim(true)
                    } label: {
                        Image(systemName: "moon.fill")
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
        .nxCard()
    }

    private var modeCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LocalizedStringKey("tether.mode.title"))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            Picker("", selection: $tether.mode) {
                ForEach(AutoTransferMode.allCases) { m in
                    Text(m.label).tag(m)
                }
            }
            .pickerStyle(.segmented)

            Text(LocalizedStringKey("tether.mode.note"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
        }
        .nxCard()
    }

    private var statsCard: some View {
        VStack(spacing: 10) {
            HStack {
                statBox(title: NSLocalizedString("tether.stat.saved", comment: ""), value: "\(tether.transferredCount)", color: NxTheme.ok)
                statBox(title: NSLocalizedString("tether.stat.queued", comment: ""), value: "\(tether.queuedCount)", color: NxTheme.primary)
                statBox(title: NSLocalizedString("tether.stat.failed", comment: ""), value: "\(tether.failedCount)", color: tether.failedCount > 0 ? NxTheme.error : NxTheme.onSurfaceVariant)
            }
            if let last = tether.lastPhotoName {
                HStack {
                    Text(NSLocalizedString("tether.last_photo", comment: ""))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Spacer()
                    Text(last)
                        .font(.caption.monospaced())
                        .foregroundColor(NxTheme.onSurface)
                }
            }
        }
        .nxCard()
    }

    private var pocketHintCard: some View {
        VStack(alignment: .leading, spacing: 6) {
            Label(LocalizedStringKey("tether.ios_note_title"), systemImage: "info.circle")
                .font(.subheadline.weight(.medium))
                .foregroundColor(NxTheme.onSurface)
            Text(LocalizedStringKey("tether.ios_note_body"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
        }
        .nxCard()
    }

    private var pocketDimOverlay: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            VStack(spacing: 16) {
                Image(systemName: "moon.stars")
                    .font(.largeTitle)
                    .foregroundColor(.gray)
                Text(LocalizedStringKey("tether.pocket_active"))
                    .font(.headline)
                    .foregroundColor(.gray)
                Text("\(tether.transferredCount) saved · \(tether.queuedCount) queued")
                    .font(.subheadline.monospacedDigit())
                    .foregroundColor(.gray.opacity(0.8))
                Text(LocalizedStringKey("tether.pocket_tap"))
                    .font(.caption)
                    .foregroundColor(.gray.opacity(0.6))
                    .padding(.top, 12)
            }
        }
        .onTapGesture {
            tether.setPocketDim(false)
        }
    }

    private func statBox(title: String, value: String, color: Color) -> some View {
        VStack(spacing: 2) {
            Text(value)
                .font(.title2.bold().monospacedDigit())
                .foregroundColor(color)
            Text(title)
                .font(.caption2)
                .foregroundColor(NxTheme.onSurfaceVariant)
        }
        .frame(maxWidth: .infinity)
    }
}
