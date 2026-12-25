// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UIKit

struct LiveView: View {
    @EnvironmentObject private var appState: AppState

    @State private var frameImage: UIImage?
    @State private var lowQuality = false
    @State private var streamActive = false
    @State private var fpsText = "—"
    @State private var errorMessage: String?
    @State private var silentMode = false
    @State private var isFiring = false
    @State private var streamTask: Task<Void, Never>?
    @State private var keepAliveTask: Task<Void, Never>?

    var body: some View {
        NavigationStack {
            Group {
                if let client = appState.client, !client.isReframeOnly {
                    ScrollView {
                        VStack(spacing: 14) {
                            viewport(client: client)
                            shutterControls(client: client)
                            remotePad(client: client)
                        }
                        .padding(16)
                    }
                    .onAppear {
                        startStream(client: client)
                        startKeepAlive(client: client)
                    }
                    .onDisappear {
                        stopStream()
                    }
                } else {
                    VStack(spacing: 10) {
                        Image(systemName: "viewfinder")
                            .font(.largeTitle)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                        Text(LocalizedStringKey("live.unavailable"))
                            .font(.subheadline)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .background(NxTheme.background)
            .navigationTitle(LocalizedStringKey("tab.live"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if let client = appState.client, !client.isReframeOnly {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button(lowQuality ? "LQ" : "HQ") {
                            lowQuality.toggle()
                            restartStream(client: client)
                        }
                        .font(.caption.weight(.bold))
                    }
                }
            }
        }
    }

    private func viewport(client: NxCameraClient) -> some View {
        ZStack(alignment: .topTrailing) {
            Color.black
                .aspectRatio(3.0 / 2.0, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

            if let img = frameImage {
                Image(uiImage: img)
                    .resizable()
                    .scaledToFit()
                    .aspectRatio(3.0 / 2.0, contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
            } else {
                VStack(spacing: 8) {
                    ProgressView().tint(.white)
                    Text(errorMessage ?? NSLocalizedString("live.connecting", comment: ""))
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.8))
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }

            HStack(spacing: 6) {
                Circle()
                    .fill(streamActive ? NxTheme.ok : NxTheme.warn)
                    .frame(width: 7, height: 7)
                Text("\(lowQuality ? "360p" : "480p") · \(fpsText)")
                    .font(.caption2.monospacedDigit())
                    .foregroundColor(.white)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Color.black.opacity(0.55))
            .clipShape(Capsule())
            .padding(8)
        }
        .aspectRatio(3.0 / 2.0, contentMode: .fit)
    }

    private func shutterControls(client: NxCameraClient) -> some View {
        HStack(spacing: 16) {
            Button {
                Task {
                    try? await client.sendKey(CameraKeyMap.s1)
                }
            } label: {
                VStack(spacing: 2) {
                    Image(systemName: "scope")
                    Text("AF / S1").font(.caption2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
            }
            .buttonStyle(.bordered)

            Button {
                guard !isFiring else { return }
                isFiring = true
                Task {
                    do {
                        try await client.fireShutterSequence()
                    } catch {
                        appState.showToast(error.localizedDescription)
                    }
                    isFiring = false
                }
            } label: {
                ZStack {
                    Circle()
                        .fill(NxTheme.shutterRed)
                        .frame(width: 66, height: 66)
                    Circle()
                        .stroke(Color.white.opacity(0.85), lineWidth: 3)
                        .frame(width: 56, height: 56)
                    if isFiring {
                        ProgressView().tint(.white)
                    }
                }
            }
            .disabled(isFiring)

            Button {
                silentMode.toggle()
                Task {
                    try? await client.setShutterType(silent: silentMode)
                }
            } label: {
                VStack(spacing: 2) {
                    Image(systemName: silentMode ? "speaker.slash.fill" : "speaker.wave.2")
                    Text(silentMode ? "Silent" : "Normal").font(.caption2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
            }
            .buttonStyle(.bordered)
        }
        .nxCard()
    }

    private func remotePad(client: NxCameraClient) -> some View {
        VStack(spacing: 12) {
            HStack(spacing: 12) {
                keyButton(client, "MENU", CameraKeyMap.menu)
                keyButton(client, "▲", CameraKeyMap.up)
                keyButton(client, "Fn", CameraKeyMap.fn)
            }
            HStack(spacing: 12) {
                keyButton(client, "◀", CameraKeyMap.left)
                keyButton(client, "OK", CameraKeyMap.ok, prominent: true)
                keyButton(client, "▶", CameraKeyMap.right)
            }
            HStack(spacing: 12) {
                keyButton(client, "PB", CameraKeyMap.playback)
                keyButton(client, "▼", CameraKeyMap.down)
                keyButton(client, "AEL", CameraKeyMap.ael)
            }
            Divider()
            HStack(spacing: 10) {
                keyButton(client, "ISO", CameraKeyMap.iso)
                keyButton(client, "WB", CameraKeyMap.wb)
                keyButton(client, "EV", CameraKeyMap.evKeysym(forModel: appState.cameraInfo?.model))
                keyButton(client, "AF", CameraKeyMap.afMode)
            }
            HStack(spacing: 10) {
                Button(LocalizedStringKey("live.lcd_off")) {
                    Task { try? await client.setLCD(on: false) }
                }
                .font(.caption.weight(.medium))
                .buttonStyle(.bordered)
                Button(LocalizedStringKey("live.lcd_on")) {
                    Task { try? await client.setLCD(on: true) }
                }
                .font(.caption.weight(.medium))
                .buttonStyle(.bordered)
                Button(LocalizedStringKey("live.led_off")) {
                    Task { try? await client.setLED(on: false) }
                }
                .font(.caption.weight(.medium))
                .buttonStyle(.bordered)
            }
        }
        .nxCard()
    }

    private func keyButton(_ client: NxCameraClient, _ label: String, _ keysym: String, prominent: Bool = false) -> some View {
        Button {
            Task {
                try? await client.sendKey(keysym)
            }
        } label: {
            Text(label)
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)
        }
        .modifier(KeyButtonStyle(prominent: prominent))
    }

    private func restartStream(client: NxCameraClient) {
        streamTask?.cancel()
        startStream(client: client)
    }

    private func startStream(client: NxCameraClient) {
        streamTask?.cancel()
        let scale = lowQuality ? 2 : 1
        let quality = lowQuality ? 55 : 68

        streamTask = Task {
            // Wake camera input/liveview daemon immediately before opening stream
            await client.keepAlive()

            if client.caps.mjpeg, let url = client.mjpegURL(quality: quality, fps: 25, scale: scale) {
                let fpsTracker = FpsTracker()
                let frameGate = LatestFrameGate()
                while !Task.isCancelled {
                    do {
                        await MainActor.run {
                            self.errorMessage = nil
                        }
                        try await MjpegStreamClient.stream(
                            url: url,
                            onFrame: { data in
                                // Drop stale frame if UI is still painting the previous one
                                guard frameGate.tryEnter() else { return }
                                let ui = UIImage(data: data)
                                guard let ui = ui else {
                                    frameGate.leave()
                                    return
                                }
                                let updatedFps = fpsTracker.recordFrame()
                                DispatchQueue.main.async {
                                    self.streamActive = true
                                    self.errorMessage = nil
                                    self.frameImage = ui
                                    if let fps = updatedFps {
                                        self.fpsText = fps
                                    }
                                    frameGate.leave()
                                }
                            },
                            onStatus: { code, _ in
                                if code != 200 {
                                    DispatchQueue.main.async {
                                        self.streamActive = false
                                        self.errorMessage = "MJPEG HTTP \(code)"
                                    }
                                }
                            }
                        )
                        // Clean EOF — reconnect softly if still visible
                        try? await Task.sleep(nanoseconds: 250_000_000)
                    } catch is CancellationError {
                        break
                    } catch {
                        await MainActor.run {
                            self.streamActive = false
                            self.errorMessage = error.localizedDescription
                        }
                        // Fallback once to single-frame JPEG so user still gets a picture if stream drops
                        if let data = try? await client.fetchSingleJpeg(quality: quality, scale: scale),
                           let ui = UIImage(data: data) {
                            await MainActor.run {
                                self.frameImage = ui
                                self.fpsText = "poll"
                            }
                        }
                        try? await Task.sleep(nanoseconds: 600_000_000)
                    }
                }
            } else {
                // Fallback: single-frame JPEG polling when MJPEG stream capability is absent
                while !Task.isCancelled {
                    if let data = try? await client.fetchSingleJpeg(quality: quality, scale: scale),
                       let ui = UIImage(data: data) {
                        await MainActor.run {
                            self.streamActive = true
                            self.errorMessage = nil
                            self.frameImage = ui
                            self.fpsText = "poll"
                        }
                    } else {
                        await MainActor.run {
                            self.streamActive = false
                            self.errorMessage = NSLocalizedString("live.mjpeg_v2_only", comment: "")
                        }
                    }
                    try? await Task.sleep(nanoseconds: 200_000_000)
                }
            }
            await MainActor.run {
                self.streamActive = false
            }
        }
    }

    private func startKeepAlive(client: NxCameraClient) {
        keepAliveTask?.cancel()
        keepAliveTask = Task {
            while !Task.isCancelled {
                await client.keepAlive()
                try? await Task.sleep(nanoseconds: 12_000_000_000)
            }
        }
    }

    private func stopStream() {
        streamTask?.cancel()
        streamTask = nil
        keepAliveTask?.cancel()
        keepAliveTask = nil
        streamActive = false
    }
}

private struct KeyButtonStyle: ViewModifier {
    let prominent: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if prominent {
            content.buttonStyle(.borderedProminent)
        } else {
            content.buttonStyle(.bordered)
        }
    }
}

private final class LatestFrameGate: @unchecked Sendable {
    private let lock = NSLock()
    private var busy = false

    func tryEnter() -> Bool {
        lock.lock(); defer { lock.unlock() }
        if busy { return false }
        busy = true
        return true
    }

    func leave() {
        lock.lock(); defer { lock.unlock() }
        busy = false
    }
}

private final class FpsTracker: @unchecked Sendable {
    private let lock = NSLock()
    private var frameCount = 0
    private var windowStart = Date()

    func recordFrame() -> String? {
        lock.lock(); defer { lock.unlock() }
        frameCount += 1
        let now = Date()
        let dt = now.timeIntervalSince(windowStart)
        if dt >= 1.0 {
            let label = String(format: "%.0f fps", Double(frameCount) / dt)
            frameCount = 0
            windowStart = now
            return label
        }
        return nil
    }
}
