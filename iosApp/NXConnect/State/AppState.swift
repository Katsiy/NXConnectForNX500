// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation
import SwiftUI

/// Global observable application state (iOS 16+ `ObservableObject`).
@MainActor
final class AppState: ObservableObject {
    @Published var client: NxCameraClient?
    @Published var cameraInfo: CameraInfo?
    @Published var cameraStatus: CameraStatus?
    @Published var isDiscovering = false
    @Published var statusMessage: String = ""
    @Published var lastError: String?
    @Published var dismissLutConflictBanner = false

    @Published var themeMode: NxTheme.Mode {
        didSet {
            UserDefaults.standard.set(themeMode.rawValue, forKey: Self.themeKey)
        }
    }

    @Published var toastMessage: String?

    let tether = TetherCoordinator()

    private static let themeKey = "nx.theme_mode"
    private static let installDateKey = "nx.sideload.first_seen_ts"
    private static let remindDaysThreshold = 5
    private static let sideloadCycleDays = 7

    init() {
        let savedTheme = UserDefaults.standard.string(forKey: Self.themeKey)
        themeMode = savedTheme.flatMap(NxTheme.Mode.init(rawValue:)) ?? .system

        if UserDefaults.standard.double(forKey: Self.installDateKey) == 0 {
            UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Self.installDateKey)
        }
    }

    var isConnected: Bool { client != nil }

    var profile: FirmwareProfile {
        client?.profile ?? .unknown
    }

    /// Days remaining in the standard 7-day free Apple ID AltStore / Sideloadly provisioning window.
    var daysUntilResign: Int {
        let installed = Date(timeIntervalSince1970: UserDefaults.standard.double(forKey: Self.installDateKey))
        let elapsedDays = Int(Date().timeIntervalSince(installed) / 86_400)
        return max(0, Self.sideloadCycleDays - elapsedDays)
    }

    var shouldShowResignReminder: Bool {
        let installed = Date(timeIntervalSince1970: UserDefaults.standard.double(forKey: Self.installDateKey))
        let elapsedDays = Date().timeIntervalSince(installed) / 86_400
        return elapsedDays >= Double(Self.remindDaysThreshold)
    }

    func markResignedToday() {
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Self.installDateKey)
        showToast(NSLocalizedString("resign.marked_reset", comment: ""))
        objectWillChange.send()
    }

    func autoDiscover() async {
        guard !isDiscovering else { return }
        isDiscovering = true
        lastError = nil
        statusMessage = NSLocalizedString("discover.starting", comment: "")

        let found = await CameraDiscovery.discover { [weak self] msg in
            Task { @MainActor in
                self?.statusMessage = msg
            }
        }
        isDiscovering = false

        if let found = found {
            applyConnection(found)
        } else {
            lastError = NSLocalizedString("discover.not_found", comment: "")
            statusMessage = ""
        }
    }

    func connectManual(ip: String, port: Int?) async {
        let trimmed = ip.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            lastError = NSLocalizedString("connect.error.empty_ip", comment: "")
            return
        }
        guard !isDiscovering else { return }
        isDiscovering = true
        lastError = nil
        statusMessage = String(format: NSLocalizedString("discover.verifying_ip", comment: ""), trimmed)

        let found = await CameraDiscovery.verify(ip: trimmed, port: port)
        isDiscovering = false

        if let found = found {
            applyConnection(found)
        } else {
            lastError = String(format: NSLocalizedString("discover.ip_no_response", comment: ""), trimmed)
            statusMessage = ""
        }
    }

    func disconnect() {
        tether.stop()
        client = nil
        cameraInfo = nil
        cameraStatus = nil
        dismissLutConflictBanner = false
        statusMessage = NSLocalizedString("connect.disconnected", comment: "")
    }

    func refreshStatus() async {
        guard let client = client else { return }
        if let info = try? await client.fetchInfo() {
            cameraInfo = info
        }
        if !client.isReframeOnly, let status = try? await client.fetchStatus() {
            cameraStatus = status
        }
    }

    func syncCameraTime() async {
        guard let client = client else { return }
        do {
            let synced = try await client.syncTime()
            showToast(String(format: NSLocalizedString("connect.time_synced", comment: ""), synced))
        } catch {
            lastError = error.localizedDescription
        }
    }

    func showToast(_ message: String) {
        toastMessage = message
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_800_000_000)
            await MainActor.run {
                if self?.toastMessage == message {
                    self?.toastMessage = nil
                }
            }
        }
    }

    private func applyConnection(_ discovered: DiscoveredCamera) {
        CameraDiscovery.cachedIp = discovered.ip
        CameraDiscovery.cachedPort = discovered.port

        let newClient = NxCameraClient(
            ip: discovered.ip,
            port: discovered.port,
            isReframeOnly: discovered.isReframeOnly,
            caps: discovered.caps
        )
        client = newClient
        cameraInfo = discovered.info
        dismissLutConflictBanner = false
        statusMessage = "\(discovered.info.model ?? "NX Camera") · \(discovered.ip):\(discovered.port)"

        Task {
            await refreshStatus()
        }
    }
}
