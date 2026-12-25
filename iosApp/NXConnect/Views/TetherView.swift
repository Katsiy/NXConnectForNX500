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

    @State private var showLatestPreview = false
    @State private var showLog = false

    private static let timeFormatter: DateFormatter = {
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.dateFormat = "HH:mm:ss"
        return fmt
    }()

    var body: some View {
        NavigationStack {
            ZStack {
                if let client = appState.client, !client.isReframeOnly {
                    ScrollView {
                        VStack(spacing: 14) {
                            statusCard(client: client)
                            latestShotCard
                            modeCard
                            statsCard
                            logCard
                            pocketHintCard
                        }
                        .padding(16)
                        .padding(.bottom, 28)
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
            .fullScreenCover(isPresented: $showLatestPreview) {
                latestPreviewSheet
            }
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

    private var latestShotCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label(LocalizedStringKey("tether.latest.title"), systemImage: "photo")
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(NxTheme.onSurface)
                Spacer()
                if let time = tether.latestPhotoTime {
                    Text(Self.timeFormatter.string(from: time))
                        .font(.caption.monospacedDigit())
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
            }

            if let image = tether.latestPhotoImage {
                ZStack(alignment: .bottomTrailing) {
                    Color(uiColor: .secondarySystemBackground)
                        .frame(maxWidth: .infinity)
                        .frame(height: 210)
                        .overlay {
                            Image(uiImage: image)
                                .resizable()
                                .scaledToFill()
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))

                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                        .font(.caption2.weight(.bold))
                        .foregroundColor(.white)
                        .padding(6)
                        .background(Color.black.opacity(0.6))
                        .clipShape(Circle())
                        .padding(8)
                }
                .contentShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .onTapGesture {
                    showLatestPreview = true
                }

                if let name = tether.latestPhotoImageName ?? tether.lastPhotoName {
                    HStack {
                        Text(name)
                            .font(.caption.monospaced())
                            .foregroundColor(NxTheme.onSurface)
                            .lineLimit(1)
                            .truncationMode(.middle)
                        Spacer()
                        if let time = tether.latestPhotoTime {
                            Text(Self.timeFormatter.string(from: time))
                                .font(.caption2.monospaced())
                                .foregroundColor(NxTheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
                HStack(spacing: 10) {
                    Image(systemName: "camera.viewfinder")
                        .font(.title3)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Text(LocalizedStringKey("tether.latest.empty"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Spacer()
                }
                .padding(.vertical, 14)
                .padding(.horizontal, 12)
                .background(NxTheme.surfaceLow)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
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

    private var logCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showLog.toggle()
                    }
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: showLog ? "chevron.down" : "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundColor(NxTheme.onSurfaceVariant)
                        Text(LocalizedStringKey("tether.log.title"))
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(NxTheme.onSurface)
                        if !tether.eventLog.isEmpty {
                            Text("\(tether.eventLog.count)")
                                .font(.caption2.weight(.semibold).monospacedDigit())
                                .foregroundColor(NxTheme.onSurfaceVariant)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(NxTheme.surfaceVariant)
                                .clipShape(Capsule())
                        }
                        Spacer()
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                if !tether.eventLog.isEmpty {
                    Button(LocalizedStringKey("tether.log.clear")) {
                        tether.clearLog()
                    }
                    .font(.caption.weight(.semibold))
                    .foregroundColor(NxTheme.primary)
                }
            }

            if showLog {
                if tether.eventLog.isEmpty {
                    Text(LocalizedStringKey("tether.log.empty"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                        .padding(.vertical, 4)
                } else {
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 6) {
                            ForEach(tether.eventLog.reversed()) { entry in
                                HStack(alignment: .top, spacing: 8) {
                                    Text(Self.timeFormatter.string(from: entry.timestamp))
                                        .font(.caption2.monospaced())
                                        .foregroundColor(NxTheme.onSurfaceVariant)
                                    Circle()
                                        .fill(logColor(entry.level))
                                        .frame(width: 6, height: 6)
                                        .padding(.top, 4)
                                    Text(entry.message)
                                        .font(.caption2.monospaced())
                                        .foregroundColor(entry.level == .error ? NxTheme.error : NxTheme.onSurface)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                }
                            }
                        }
                        .padding(10)
                    }
                    .frame(maxHeight: 220)
                    .background(NxTheme.surfaceLow)
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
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
                Text(String(format: NSLocalizedString("tether.pocket_stats_fmt", comment: ""), tether.transferredCount, tether.queuedCount))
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

    private var latestPreviewSheet: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if let image = tether.latestPhotoImage {
                ZoomableImageView(image: image)
                    .ignoresSafeArea()
            }

            VStack {
                HStack {
                    Button {
                        showLatestPreview = false
                    } label: {
                        Image(systemName: "xmark")
                            .font(.headline)
                            .foregroundColor(.white)
                            .padding(10)
                            .background(Color.black.opacity(0.55))
                            .clipShape(Circle())
                    }

                    Spacer()

                    VStack(alignment: .trailing, spacing: 2) {
                        if let name = tether.latestPhotoImageName ?? tether.lastPhotoName {
                            Text(name)
                                .font(.subheadline.weight(.semibold))
                                .foregroundColor(.white)
                        }
                        if let time = tether.latestPhotoTime {
                            Text(Self.timeFormatter.string(from: time))
                                .font(.caption2.monospaced())
                                .foregroundColor(.white.opacity(0.8))
                        }
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.45))
                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                }
                .padding()

                Spacer()
            }
        }
    }

    private func logColor(_ level: TetherLogEntry.Level) -> Color {
        switch level {
        case .info: return NxTheme.primary
        case .success: return NxTheme.ok
        case .warning: return NxTheme.warn
        case .error: return NxTheme.error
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
