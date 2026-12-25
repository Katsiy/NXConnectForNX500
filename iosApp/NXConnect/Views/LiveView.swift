// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UIKit

private struct TouchRipple: Identifiable, Equatable {
    let id = UUID()
    let point: CGPoint
    let camX: Int
    let camY: Int
}

private struct RemoteKeyDef: Identifiable {
    var id: String { "\(keysym):\(labelKey)" }
    let label: String
    let labelKey: String
    let keysym: String
    let hold: Bool
    let accent: Bool

    init(_ label: String, _ keysym: String, hold: Bool = false, accent: Bool = false) {
        self.label = label
        self.labelKey = label
        self.keysym = keysym
        self.hold = hold
        self.accent = accent
    }

    init(localizedKey: String, _ keysym: String, hold: Bool = false, accent: Bool = false) {
        self.label = NSLocalizedString(localizedKey, comment: "")
        self.labelKey = localizedKey
        self.keysym = keysym
        self.hold = hold
        self.accent = accent
    }
}

/// Complete X11 keysym mapping mirroring `KeyMap.kt` (`web_root/js/keyinput.js`).
private enum FullRemoteKeyMap {
    static let escape = "Escape"
    static let light = "XF86TouchpadToggle"
    static let mfZoom = "XF86TouchpadOff"
    static let wifiKey = "XF86Mail"
    static let modeWifi = "F3"
    static let depth = "Henkan_Mode"

    static let modeP = "XF86MailForward"
    static let modeA = "XF86Save"
    static let modeS = "XF86Documents"
    static let modeM = "XF86Battery"
    static let modeSmart = "XF86Reply"
    static let modeScene = "XF86Send"
    static let modeSas = "XF86KbdBrightnessDown"
    static let modeCustom1 = "XF86WLAN"
    static let modeCustom2 = "XF86Bluetooth"

    static let driveSingle = "XF86Search"
    static let driveContiN = "XF86Go"
    static let driveContiH = "XF86Finance"
    static let driveTimer = "XF86Game"
    static let driveBracket = "XF86Shop"

    static let jog1CW = "XF86ScrollUp"
    static let jog1CCW = "XF86ScrollDown"
    static let jog2CW = "parenleft"
    static let jog2CCW = "parenright"

    static func captureKeys(profile: OsdCameraProfile) -> [RemoteKeyDef] {
        [
            RemoteKeyDef("ISO", CameraKeyMap.iso),
            RemoteKeyDef("WB", CameraKeyMap.wb),
            RemoteKeyDef(localizedKey: "live.key_meter", CameraKeyMap.meter),
            RemoteKeyDef(localizedKey: "live.key_af_mode", CameraKeyMap.afMode),
            RemoteKeyDef(localizedKey: "live.key_af_on", CameraKeyMap.afOn),
            RemoteKeyDef("Fn", CameraKeyMap.fn, accent: true),
            RemoteKeyDef(localizedKey: "live.key_ev", profile.evKeysym, hold: true, accent: true),
            RemoteKeyDef("AEL", CameraKeyMap.ael, hold: true, accent: true),
            RemoteKeyDef(localizedKey: "live.key_dof", depth),
            RemoteKeyDef(localizedKey: "live.key_single", driveSingle),
            RemoteKeyDef(localizedKey: "live.key_cont_n", driveContiN),
            RemoteKeyDef(localizedKey: "live.key_cont_h", driveContiH),
            RemoteKeyDef(localizedKey: "live.key_timer", driveTimer),
            RemoteKeyDef(localizedKey: "live.key_bracket", driveBracket),
            RemoteKeyDef(localizedKey: "live.key_rec", CameraKeyMap.rec),
        ]
    }

    static func modeKeys(profile: OsdCameraProfile) -> [RemoteKeyDef] {
        var keys: [RemoteKeyDef] = [
            RemoteKeyDef("P", modeP),
            RemoteKeyDef("A", modeA),
            RemoteKeyDef("S", modeS),
            RemoteKeyDef("M", modeM),
            RemoteKeyDef(localizedKey: "live.key_smart", modeSmart),
            RemoteKeyDef(localizedKey: "live.key_scene", modeScene),
            RemoteKeyDef("SAS", modeSas),
        ]
        if profile.hasCustomModes {
            keys.append(RemoteKeyDef(localizedKey: "live.key_c1", modeCustom1))
            keys.append(RemoteKeyDef(localizedKey: "live.key_c2", modeCustom2))
        }
        if profile.hasWifiMode {
            keys.append(RemoteKeyDef("Wi-Fi", modeWifi))
        }
        return keys
    }

    static func dialKeys() -> [RemoteKeyDef] {
        [
            RemoteKeyDef(localizedKey: "live.key_dial_minus", CameraKeyMap.jogCCW),
            RemoteKeyDef(localizedKey: "live.key_dial_plus", CameraKeyMap.jogCW),
            RemoteKeyDef(localizedKey: "live.key_sub_minus", jog1CCW),
            RemoteKeyDef(localizedKey: "live.key_sub_plus", jog1CW),
            RemoteKeyDef(localizedKey: "live.key_jog2_minus", jog2CCW),
            RemoteKeyDef(localizedKey: "live.key_jog2_plus", jog2CW),
            RemoteKeyDef(localizedKey: "live.key_wheel_minus", CameraKeyMap.wheelCCW),
            RemoteKeyDef(localizedKey: "live.key_wheel_plus", CameraKeyMap.wheelCW),
        ]
    }
}

struct LiveView: View {
    @EnvironmentObject private var appState: AppState
    @StateObject private var osd = OsdController()

    @State private var frameImage: UIImage?
    @State private var lowQuality = false
    @State private var streamActive = false
    @State private var fpsText = "—"
    @State private var errorMessage: String?
    @State private var silentMode = false
    @State private var isFiring = false

    // OSD overlay & touch-to-click state
    @State private var osdEnabled = false
    @State private var touchRipple: TouchRipple?
    @State private var touchRippleClearTask: Task<Void, Never>?

    // Bulb long-exposure timer state
    @State private var bulbRunning = false
    @State private var bulbStopping = false
    @State private var bulbAutoSec = 0 // 0 = Manual, 15 / 30 / 60
    @State private var bulbLcdOff = true
    @State private var bulbLcdWasTurnedOff = false
    @State private var bulbStartedAt: Date?
    @State private var bulbElapsedMs = 0
    @State private var bulbStatusText = ""
    @State private var bulbClient: NxCameraClient?
    @State private var bulbTask: Task<Void, Never>?

    // Remote keypad state
    @State private var showFullKeypad = false
    @State private var heldKeys: Set<String> = []

    @State private var streamTask: Task<Void, Never>?
    @State private var keepAliveTask: Task<Void, Never>?

    private var cameraProfile: OsdCameraProfile {
        OsdCameraProfile.of(model: appState.cameraInfo?.model)
    }

    var body: some View {
        NavigationStack {
            Group {
                if let client = appState.client, !client.isReframeOnly {
                    ScrollView {
                        VStack(spacing: 16) {
                            viewport(client: client)
                            streamControlsBar(client: client)
                            shutterControls(client: client)
                            bulbTimerBar(client: client)
                            remotePad(client: client)
                        }
                        .padding(.horizontal, 16)
                        .padding(.top, 12)
                        .padding(.bottom, 24)
                    }
                    .onAppear {
                        startStream(client: client)
                        startKeepAlive(client: client)
                        if osdEnabled && !osd.isRunning {
                            osd.start(client: client, modelHint: appState.cameraInfo?.model)
                        }
                    }
                    .onDisappear {
                        stopStream()
                        osd.stop()
                        touchRippleClearTask?.cancel()
                        touchRippleClearTask = nil
                        emergencyReleaseHeldKeys(client: client)
                        emergencyStopBulbOnDisappear()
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

    // MARK: - Aspect-Locked Viewport + OSD Overlay + Touch Injection

    private func viewport(client: NxCameraClient) -> some View {
        let profile = cameraProfile
        let frameW = osdEnabled ? osd.frameWidth : profile.osdFrameW
        let frameH = osdEnabled ? osd.frameHeight : profile.osdFrameH
        let aspect = CGFloat(frameW) / CGFloat(max(frameH, 1))

        return VStack(alignment: .leading, spacing: 6) {
            Color.clear
                .aspectRatio(aspect, contentMode: .fit)
                .overlay {
                    GeometryReader { geo in
                        ZStack {
                            Color.black

                            if let img = frameImage {
                                Image(uiImage: img)
                                    .resizable()
                                    .interpolation(.medium)
                                    .frame(width: geo.size.width, height: geo.size.height)
                            } else if !osdEnabled || osd.frame == nil {
                                VStack(spacing: 8) {
                                    ProgressView().tint(.white)
                                    Text(errorMessage ?? NSLocalizedString("live.connecting", comment: ""))
                                        .font(.caption)
                                        .foregroundColor(.white.opacity(0.8))
                                    Text("\(frameW)×\(frameH)")
                                        .font(.caption2.monospaced())
                                        .foregroundColor(.white.opacity(0.45))
                                }
                            }

                            // 1:1 aspect-locked transparent OSD mirror overlay
                            if osdEnabled, let osdImg = osd.frame {
                                Image(uiImage: osdImg)
                                    .resizable()
                                    .interpolation(.none)
                                    .frame(width: geo.size.width, height: geo.size.height)
                                    .allowsHitTesting(false)
                            }

                            // Touch-to-click ripple pulse
                            if let ripple = touchRipple {
                                TouchRippleOverlay(ripple: ripple)
                                    .allowsHitTesting(false)
                            }

                            // Status & FPS pill (top-trailing)
                            VStack {
                                HStack {
                                    if osdEnabled {
                                        HStack(spacing: 5) {
                                            Text(osd.usingZlib ? "OSD-Z" : "OSD")
                                                .font(.caption2.weight(.semibold).monospacedDigit())
                                            Text("\(osd.fps) fps")
                                                .font(.caption2.monospacedDigit())
                                            if osd.lastChangedBlocks > 0 {
                                                Text("Δ\(osd.lastChangedBlocks)")
                                                    .font(.caption2.monospacedDigit())
                                                    .foregroundColor(.white.opacity(0.78))
                                            }
                                        }
                                        .foregroundColor(NxTheme.secondary)
                                        .padding(.horizontal, 8)
                                        .padding(.vertical, 4)
                                        .background(Color.black.opacity(0.62))
                                        .clipShape(Capsule())
                                    }

                                    Spacer()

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
                                    .background(Color.black.opacity(0.62))
                                    .clipShape(Capsule())
                                }
                                .padding(8)
                                Spacer()
                            }
                            .allowsHitTesting(false)
                        }
                        .frame(width: geo.size.width, height: geo.size.height)
                        .contentShape(Rectangle())
                        .onTapGesture(coordinateSpace: .local) { pt in
                            handleViewportTap(pt, size: geo.size, frameW: frameW, frameH: frameH, client: client)
                        }
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(NxTheme.outlineVariant, lineWidth: 1)
                )

            HStack {
                Text(LocalizedStringKey("live.touch_hint"))
                    .font(.caption2)
                    .foregroundColor(NxTheme.onSurfaceVariant)
                Spacer()
                if let ripple = touchRipple {
                    Text("(\(ripple.camX), \(ripple.camY))")
                        .font(.caption2.monospacedDigit())
                        .foregroundColor(NxTheme.primary)
                } else if osdEnabled && !osd.status.isEmpty {
                    Text(osd.status)
                        .font(.caption2)
                        .foregroundColor(NxTheme.secondary)
                        .lineLimit(1)
                }
            }
        }
    }

    private func handleViewportTap(
        _ point: CGPoint,
        size: CGSize,
        frameW: Int,
        frameH: Int,
        client: NxCameraClient
    ) {
        let nx = min(max(point.x / max(size.width, 1), 0), 1)
        let ny = min(max(point.y / max(size.height, 1), 0), 1)
        let camX = min(max(Int((nx * Double(frameW - 1)).rounded()), 0), frameW - 1)
        let camY = min(max(Int((ny * Double(frameH - 1)).rounded()), 0), frameH - 1)

        let ripple = TouchRipple(point: point, camX: camX, camY: camY)
        touchRipple = ripple
        touchRippleClearTask?.cancel()
        touchRippleClearTask = Task {
            try? await Task.sleep(nanoseconds: 550_000_000)
            await MainActor.run {
                if self.touchRipple?.id == ripple.id {
                    self.touchRipple = nil
                }
            }
        }

        Task {
            do {
                try await client.mouseClick(x: camX, y: camY)
            } catch {
                await MainActor.run {
                    let fmt = NSLocalizedString("live.touch_failed_fmt", comment: "")
                    appState.showToast(String(format: fmt, error.localizedDescription))
                }
            }
            if osdEnabled {
                osd.pokeBurst()
            }
        }
    }

    // MARK: - OSD Toggle & Refresh Pill Bar

    private func streamControlsBar(client: NxCameraClient) -> some View {
        HStack(spacing: 10) {
            TogglePill(
                title: NSLocalizedString("live.osd_toggle", comment: ""),
                systemImage: "square.on.square",
                isActive: osdEnabled
            ) {
                osdEnabled.toggle()
                if osdEnabled {
                    osd.start(client: client, modelHint: appState.cameraInfo?.model)
                } else {
                    osd.stop()
                }
            }

            if osdEnabled {
                Button {
                    osd.reset()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "arrow.clockwise")
                            .font(.caption.weight(.semibold))
                        Text(LocalizedStringKey("live.osd_refresh"))
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                }
                .buttonStyle(.bordered)
            }

            Spacer()

            Text("\(cameraProfile.model ?? "NX") · \(osdEnabled ? osd.frameWidth : cameraProfile.osdFrameW)×\(osdEnabled ? osd.frameHeight : cameraProfile.osdFrameH)")
                .font(.caption2.monospacedDigit())
                .foregroundColor(NxTheme.onSurfaceVariant)
                .lineLimit(1)
        }
    }

    // MARK: - Shutter Controls

    private func shutterControls(client: NxCameraClient) -> some View {
        HStack(spacing: 16) {
            Button {
                sendKeyAndBurst(client, CameraKeyMap.s1)
            } label: {
                VStack(spacing: 3) {
                    Image(systemName: "scope")
                    Text(LocalizedStringKey("live.af_s1")).font(.caption2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
            }
            .buttonStyle(.bordered)
            .disabled(bulbRunning || bulbStopping)

            Button {
                guard !isFiring, !bulbRunning, !bulbStopping else { return }
                isFiring = true
                Task {
                    do {
                        try await client.fireShutterSequence()
                    } catch {
                        appState.showToast(error.localizedDescription)
                    }
                    isFiring = false
                    if osdEnabled { osd.pokeBurst() }
                }
            } label: {
                ZStack {
                    Circle()
                        .fill(NxTheme.shutterRed.opacity(bulbRunning ? 0.45 : 1.0))
                        .frame(width: 68, height: 68)
                    Circle()
                        .stroke(Color.white.opacity(0.85), lineWidth: 3)
                        .frame(width: 58, height: 58)
                    if isFiring {
                        ProgressView().tint(.white)
                    }
                }
            }
            .disabled(isFiring || bulbRunning || bulbStopping)

            Button {
                silentMode.toggle()
                Task {
                    try? await client.setShutterType(silent: silentMode)
                    if osdEnabled { osd.pokeBurst() }
                }
            } label: {
                VStack(spacing: 3) {
                    Image(systemName: silentMode ? "speaker.slash.fill" : "speaker.wave.2")
                    Text(LocalizedStringKey(silentMode ? "live.shutter_silent" : "live.shutter_normal"))
                        .font(.caption2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
            }
            .buttonStyle(.bordered)
        }
        .nxCard()
    }

    // MARK: - Bulb Long-Exposure Timer Bar

    private func bulbTimerBar(client: NxCameraClient) -> some View {
        let remainingMs: Int? = (bulbRunning && bulbAutoSec > 0)
            ? max(0, bulbAutoSec * 1_000 - bulbElapsedMs)
            : nil

        return VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                Text(LocalizedStringKey("live.bulb_title"))
                    .font(.caption.weight(.bold))
                    .foregroundColor(bulbRunning ? NxTheme.error : NxTheme.onSurface)

                Text(
                    remainingMs.map { "\(formatBulbDuration(bulbElapsedMs)) (−\(formatBulbDuration($0)))" }
                        ?? formatBulbDuration(bulbElapsedMs)
                )
                .font(.subheadline.weight(.semibold).monospacedDigit())
                .foregroundColor(bulbRunning ? NxTheme.shutterRed : NxTheme.onSurface)
                .padding(.horizontal, 10)
                .padding(.vertical, 4)
                .background(bulbRunning ? NxTheme.errorContainer : NxTheme.surfaceVariant)
                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))

                Spacer()

                if !bulbRunning {
                    Button {
                        startBulb(client: client)
                    } label: {
                        Text(LocalizedStringKey(bulbStopping ? "live.bulb_releasing" : "live.bulb_start"))
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .disabled(bulbStopping)
                } else {
                    Button {
                        stopBulb(autoTriggered: false)
                    } label: {
                        Text(LocalizedStringKey("live.bulb_stop"))
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(NxTheme.shutterRed)
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach([0, 15, 30, 60], id: \.self) { sec in
                        let selected = bulbAutoSec == sec
                        Button {
                            if !bulbRunning { bulbAutoSec = sec }
                        } label: {
                            Text(sec == 0 ? NSLocalizedString("live.bulb_manual", comment: "") : "\(sec)s")
                                .font(.caption2.weight(selected ? .semibold : .medium))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(selected ? NxTheme.secondaryContainer : NxTheme.surfaceLow)
                                .foregroundColor(selected ? NxTheme.secondary : NxTheme.onSurfaceVariant)
                                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                                        .stroke(selected ? NxTheme.secondary : NxTheme.outlineVariant, lineWidth: 1)
                                )
                        }
                        .buttonStyle(.plain)
                        .disabled(bulbRunning)
                    }

                    Button {
                        bulbLcdOff.toggle()
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: bulbLcdOff ? "moon.fill" : "sun.max")
                                .font(.caption2)
                            Text(LocalizedStringKey("live.bulb_lcd_off"))
                                .font(.caption2.weight(bulbLcdOff ? .semibold : .medium))
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(bulbLcdOff ? NxTheme.primaryContainer : NxTheme.surfaceLow)
                        .foregroundColor(bulbLcdOff ? NxTheme.primary : NxTheme.onSurfaceVariant)
                        .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .stroke(bulbLcdOff ? NxTheme.primary : NxTheme.outlineVariant, lineWidth: 1)
                        )
                    }
                    .buttonStyle(.plain)
                }
            }

            if !bulbStatusText.isEmpty {
                Text(bulbStatusText)
                    .font(.caption2)
                    .foregroundColor(bulbRunning ? NxTheme.error : NxTheme.onSurfaceVariant)
            }
        }
        .padding(14)
        .background(bulbRunning ? NxTheme.errorContainer.opacity(0.45) : NxTheme.surface)
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(bulbRunning ? NxTheme.error : NxTheme.outlineVariant, lineWidth: 1)
        )
    }

    private func startBulb(client: NxCameraClient) {
        guard !bulbRunning, !bulbStopping else { return }
        bulbRunning = true
        bulbClient = client
        bulbElapsedMs = 0
        bulbStartedAt = Date()
        let autoMs = bulbAutoSec > 0 ? bulbAutoSec * 1_000 : 0
        let turnOffLcd = bulbLcdOff
        bulbStatusText = NSLocalizedString("live.bulb_starting", comment: "")

        bulbTask = Task {
            do {
                try await client.startBulbExposure()
                try Task.checkCancellation()
                if turnOffLcd {
                    try? await client.setLCD(on: false)
                    await MainActor.run { self.bulbLcdWasTurnedOff = true }
                }
                await MainActor.run {
                    self.bulbStartedAt = Date()
                    self.bulbStatusText = NSLocalizedString("live.bulb_exposing", comment: "")
                }

                while !Task.isCancelled {
                    let elapsed = await MainActor.run { () -> Int in
                        guard self.bulbRunning, let started = self.bulbStartedAt else { return -1 }
                        let ms = max(0, Int(Date().timeIntervalSince(started) * 1_000))
                        self.bulbElapsedMs = ms
                        return ms
                    }
                    if elapsed < 0 { break }
                    if autoMs > 0 && elapsed >= autoMs {
                        await MainActor.run { self.stopBulb(autoTriggered: true) }
                        break
                    }
                    try await Task.sleep(nanoseconds: 50_000_000)
                }
            } catch is CancellationError {
                // Handled by stopBulb or emergencyStopBulbOnDisappear.
            } catch {
                let restore = await MainActor.run { () -> Bool in
                    let r = self.bulbLcdWasTurnedOff
                    self.bulbLcdWasTurnedOff = false
                    self.bulbRunning = false
                    self.bulbClient = nil
                    let fmt = NSLocalizedString("live.bulb_failed_fmt", comment: "")
                    self.bulbStatusText = String(format: fmt, error.localizedDescription)
                    return r
                }
                await Self.releaseBulbHardware(client: client, restoreLcd: restore)
            }
        }
    }

    private func stopBulb(autoTriggered: Bool) {
        guard bulbRunning, !bulbStopping else { return }
        bulbStopping = true
        bulbRunning = false
        let finalElapsed = bulbStartedAt.map { max(0, Int(Date().timeIntervalSince($0) * 1_000)) } ?? bulbElapsedMs
        let restoreLcd = bulbLcdWasTurnedOff
        bulbLcdWasTurnedOff = false
        let targetClient = bulbClient ?? appState.client
        bulbClient = nil
        bulbTask?.cancel()
        bulbTask = nil

        guard let targetClient = targetClient else {
            bulbStopping = false
            return
        }

        Task.detached(priority: .userInitiated) {
            await Self.releaseBulbHardware(client: targetClient, restoreLcd: restoreLcd)
            await MainActor.run {
                self.bulbElapsedMs = finalElapsed
                let fmtKey = autoTriggered ? "live.bulb_auto_stopped_fmt" : "live.bulb_stopped_fmt"
                let fmt = NSLocalizedString(fmtKey, comment: "")
                self.bulbStatusText = String(format: fmt, self.formatBulbDuration(finalElapsed))
                self.bulbStopping = false
                if self.osdEnabled { self.osd.pokeBurst() }
            }
        }
    }

    private func emergencyStopBulbOnDisappear() {
        guard bulbRunning || bulbLcdWasTurnedOff else { return }
        let restoreLcd = bulbLcdWasTurnedOff
        let targetClient = bulbClient ?? appState.client
        bulbRunning = false
        bulbLcdWasTurnedOff = false
        bulbStopping = false
        bulbClient = nil
        bulbTask?.cancel()
        bulbTask = nil
        guard let targetClient = targetClient else { return }

        // Detached task guarantees S2 -> 120ms -> S1 release even after view teardown.
        Task.detached(priority: .userInitiated) {
            await Self.releaseBulbHardware(client: targetClient, restoreLcd: restoreLcd)
        }
    }

    private static func releaseBulbHardware(client: NxCameraClient, restoreLcd: Bool) async {
        // CRITICAL SAFETY: Always release S2 BEFORE releasing S1!
        await client.stopBulbExposure()
        if restoreLcd {
            try? await client.setLCD(on: true)
        }
    }

    private func formatBulbDuration(_ ms: Int) -> String {
        let clamped = max(0, ms)
        let tenths = (clamped / 100) % 10
        let totalSec = clamped / 1_000
        let mins = totalSec / 60
        let secs = totalSec % 60
        return String(format: "%02d:%02d.%d", mins, secs, tenths)
    }

    // MARK: - Collapsible Full 30+ Key Remote Panel

    private func remotePad(client: NxCameraClient) -> some View {
        let profile = cameraProfile

        return VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(LocalizedStringKey("live.remote_pad"))
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showFullKeypad.toggle()
                    }
                } label: {
                    HStack(spacing: 4) {
                        Text(LocalizedStringKey(showFullKeypad ? "live.remote_full_hide" : "live.remote_full_show"))
                            .font(.caption.weight(.semibold))
                        Image(systemName: showFullKeypad ? "chevron.up" : "chevron.down")
                            .font(.caption2.weight(.semibold))
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(showFullKeypad ? NxTheme.primaryContainer : NxTheme.surfaceLow)
                    .foregroundColor(showFullKeypad ? NxTheme.primary : NxTheme.onSurface)
                    .clipShape(Capsule())
                }
                .buttonStyle(.plain)
            }

            // Navigation D-Pad & Playback
            padSectionHeader("live.remote_sec_nav")
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef("MENU", CameraKeyMap.menu))
                    keyButton(client, RemoteKeyDef("▲", CameraKeyMap.up))
                    keyButton(client, RemoteKeyDef("Fn", CameraKeyMap.fn, accent: true))
                }
                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef("◀", CameraKeyMap.left))
                    keyButton(client, RemoteKeyDef("OK", CameraKeyMap.ok, accent: true))
                    keyButton(client, RemoteKeyDef("▶", CameraKeyMap.right))
                }
                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_back", FullRemoteKeyMap.escape))
                    keyButton(client, RemoteKeyDef("▼", CameraKeyMap.down))
                    keyButton(client, RemoteKeyDef("AEL", CameraKeyMap.ael, hold: true, accent: true))
                }
                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_play", CameraKeyMap.playback))
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_del", CameraKeyMap.del))
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_zoom", FullRemoteKeyMap.mfZoom))
                }
            }

            if showFullKeypad {
                Divider()

                // Capture & Drive (15 keys)
                padSectionHeader("live.remote_sec_capture")
                keyGrid(client, items: FullRemoteKeyMap.captureKeys(profile: profile), columns: 3)

                Divider()

                // Mode & Dial (15–17 keys depending on model)
                padSectionHeader("live.remote_sec_mode")
                keyGrid(client, items: FullRemoteKeyMap.modeKeys(profile: profile), columns: 4)
                keyGrid(client, items: FullRemoteKeyMap.dialKeys(), columns: 4)

                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_light", FullRemoteKeyMap.light))
                    keyButton(client, RemoteKeyDef("Wi-Fi", FullRemoteKeyMap.wifiKey))
                }

                Text(LocalizedStringKey("live.remote_hold_tip"))
                    .font(.caption2)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            } else {
                Divider()
                HStack(spacing: 8) {
                    keyButton(client, RemoteKeyDef("ISO", CameraKeyMap.iso))
                    keyButton(client, RemoteKeyDef("WB", CameraKeyMap.wb))
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_ev", profile.evKeysym, hold: true, accent: true))
                    keyButton(client, RemoteKeyDef(localizedKey: "live.key_af_mode", CameraKeyMap.afMode))
                }
            }

            Divider()

            padSectionHeader("live.remote_sec_hw")
            LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible()), GridItem(.flexible()), GridItem(.flexible())], spacing: 8) {
                Button(LocalizedStringKey("live.lcd_off")) {
                    Task { try? await client.setLCD(on: false) }
                }
                .font(.caption2.weight(.medium))
                .buttonStyle(.bordered)
                .lineLimit(1)

                Button(LocalizedStringKey("live.lcd_on")) {
                    Task { try? await client.setLCD(on: true) }
                }
                .font(.caption2.weight(.medium))
                .buttonStyle(.bordered)
                .lineLimit(1)

                Button(LocalizedStringKey("live.led_off")) {
                    Task { try? await client.setLED(on: false) }
                }
                .font(.caption2.weight(.medium))
                .buttonStyle(.bordered)
                .lineLimit(1)

                Button(LocalizedStringKey("live.led_on")) {
                    Task { try? await client.setLED(on: true) }
                }
                .font(.caption2.weight(.medium))
                .buttonStyle(.bordered)
                .lineLimit(1)
            }
        }
        .nxCard()
    }

    private func padSectionHeader(_ key: String) -> some View {
        Text(LocalizedStringKey(key))
            .font(.caption.weight(.semibold))
            .foregroundColor(NxTheme.onSurfaceVariant)
    }

    private func keyGrid(_ client: NxCameraClient, items: [RemoteKeyDef], columns: Int) -> some View {
        let cols = Array(repeating: GridItem(.flexible(), spacing: 8), count: columns)
        return LazyVGrid(columns: cols, spacing: 8) {
            ForEach(items) { item in
                keyButton(client, item)
            }
        }
    }

    @ViewBuilder
    private func keyButton(_ client: NxCameraClient, _ item: RemoteKeyDef) -> some View {
        if item.hold {
            Button(action: {}) {
                Text(item.label)
                    .font(.caption.weight(item.accent ? .semibold : .medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9)
                    .padding(.horizontal, 4)
            }
            .buttonStyle(HoldKeyButtonStyle(accent: item.accent) { isPressed in
                handleKeyHold(client, keysym: item.keysym, down: isPressed)
            })
        } else {
            Button {
                sendKeyAndBurst(client, item.keysym)
            } label: {
                Text(item.label)
                    .font(.caption.weight(item.accent ? .semibold : .medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9)
                    .padding(.horizontal, 4)
                    .contentShape(Rectangle())
            }
            .modifier(RemoteKeyTapStyle(accent: item.accent))
        }
    }

    private func sendKeyAndBurst(_ client: NxCameraClient, _ keysym: String) {
        Task {
            try? await client.sendKey(keysym)
            if osdEnabled { osd.pokeBurst() }
        }
    }

    private func handleKeyHold(_ client: NxCameraClient, keysym: String, down: Bool) {
        if down {
            heldKeys.insert(keysym)
        } else {
            heldKeys.remove(keysym)
        }
        Task {
            if down {
                try? await client.keyDown(keysym)
            } else {
                try? await client.keyUp(keysym)
            }
            if osdEnabled { osd.pokeBurst() }
        }
    }

    private func emergencyReleaseHeldKeys(client: NxCameraClient) {
        guard !heldKeys.isEmpty else { return }
        let keys = Array(heldKeys)
        heldKeys.removeAll()
        Task.detached(priority: .userInitiated) {
            for k in keys {
                try? await client.keyUp(k)
            }
        }
    }

    // MARK: - Live MJPEG Stream (raw NWConnection TCP)

    private func restartStream(client: NxCameraClient) {
        streamTask?.cancel()
        startStream(client: client)
    }

    private func startStream(client: NxCameraClient) {
        streamTask?.cancel()
        let scale = lowQuality ? 2 : 1
        let quality = lowQuality ? 55 : 68

        streamTask = Task {
            // Wake camera input/liveview daemon without blocking stream start on timeout
            Task.detached(priority: .utility) {
                await client.keepAlive()
            }

            if client.caps.mjpeg, let url = client.mjpegURL(quality: quality, fps: 25, scale: scale) {
                let fpsTracker = FpsTracker()
                let frameGate = LatestFrameGate()
                while !Task.isCancelled {
                    do {
                        await MainActor.run {
                            self.errorMessage = NSLocalizedString("live.connecting", comment: "")
                        }
                        try await MjpegStreamClient.stream(
                            url: url,
                            onFrame: { data in
                                guard frameGate.tryEnter() else { return }
                                guard let ui = UIImage(data: data) else {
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
                            onStatus: { statusText in
                                DispatchQueue.main.async {
                                    if self.frameImage == nil {
                                        self.errorMessage = statusText
                                    }
                                }
                            }
                        )
                        try? await Task.sleep(nanoseconds: 250_000_000)
                    } catch is CancellationError {
                        break
                    } catch {
                        await MainActor.run {
                            self.streamActive = false
                            self.errorMessage = error.localizedDescription
                        }
                        if let data = try? await client.fetchSingleJpeg(quality: quality, scale: scale),
                           let ui = UIImage(data: data) {
                            await MainActor.run {
                                self.streamActive = true
                                self.frameImage = ui
                                self.fpsText = "poll"
                            }
                        }
                        try? await Task.sleep(nanoseconds: 600_000_000)
                    }
                }
            } else {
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

// MARK: - Helper Views & Styles

private struct TouchRippleOverlay: View {
    let ripple: TouchRipple
    @State private var expanded = false

    var body: some View {
        ZStack {
            Circle()
                .fill(NxTheme.primary.opacity(expanded ? 0.0 : 0.28))
            Circle()
                .stroke(NxTheme.primary.opacity(expanded ? 0.0 : 0.95), lineWidth: 2.5)
        }
        .frame(width: 34, height: 34)
        .scaleEffect(expanded ? 1.55 : 0.45)
        .position(ripple.point)
        .onAppear {
            withAnimation(.easeOut(duration: 0.48)) {
                expanded = true
            }
        }
    }
}

private struct TogglePill: View {
    let title: String
    let systemImage: String
    let isActive: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.caption.weight(.semibold))
                Text(title)
                    .font(.caption.weight(.semibold))
                    .lineLimit(1)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(isActive ? NxTheme.primaryContainer : NxTheme.surface)
            .foregroundColor(isActive ? NxTheme.primary : NxTheme.onSurface)
            .clipShape(Capsule())
            .overlay(
                Capsule()
                    .stroke(isActive ? NxTheme.primary : NxTheme.outlineVariant, lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
    }
}

private struct RemoteKeyTapStyle: ViewModifier {
    let accent: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if accent {
            content
                .buttonStyle(.plain)
                .foregroundColor(NxTheme.primary)
                .background(NxTheme.primaryContainer)
                .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .stroke(NxTheme.primary.opacity(0.65), lineWidth: 1)
                )
        } else {
            content
                .buttonStyle(.plain)
                .foregroundColor(NxTheme.onSurface)
                .background(NxTheme.surfaceLow)
                .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .stroke(NxTheme.outlineVariant, lineWidth: 1)
                )
        }
    }
}

private struct HoldKeyButtonStyle: ButtonStyle {
    let accent: Bool
    let onPressChange: (Bool) -> Void

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .foregroundColor(
                configuration.isPressed && accent ? .white
                    : (accent ? NxTheme.primary : NxTheme.onSurface)
            )
            .background(
                configuration.isPressed
                    ? (accent ? NxTheme.primary : NxTheme.surfaceVariant)
                    : (accent ? NxTheme.primaryContainer : NxTheme.surfaceLow)
            )
            .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 9, style: .continuous)
                    .stroke(
                        accent ? NxTheme.primary.opacity(0.65) : NxTheme.outlineVariant,
                        lineWidth: 1
                    )
            )
            .scaleEffect(configuration.isPressed ? 0.96 : 1.0)
            .animation(.easeOut(duration: 0.08), value: configuration.isPressed)
            .onChange(of: configuration.isPressed) { isPressed in
                onPressChange(isPressed)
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
