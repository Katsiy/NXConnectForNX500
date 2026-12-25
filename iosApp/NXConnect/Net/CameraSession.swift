// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation
import Network

/// Dedicated Wi-Fi-only HTTP session & live Wi-Fi path monitor.
/// Prevents iOS from routing requests to a no-internet camera AP over cellular data.
final class CameraSession: ObservableObject {
    static let shared = CameraSession()

    let session: URLSession
    let streamSession: URLSession

    @Published private(set) var isOnWiFi: Bool = false
    @Published private(set) var isExpensive: Bool = false
    @Published private(set) var interfaceDescription: String = "Checking…"

    private let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
    private let monitorQueue = DispatchQueue(label: "com.nxwa.nxconnect.wifi-monitor")

    private init() {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        config.allowsConstrainedNetworkAccess = false
        config.allowsExpensiveNetworkAccess = true
        config.waitsForConnectivity = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpMaximumConnectionsPerHost = 6
        config.timeoutIntervalForRequest = 10.0
        config.timeoutIntervalForResource = 180.0
        session = URLSession(configuration: config)

        let streamConfig = URLSessionConfiguration.ephemeral
        streamConfig.allowsCellularAccess = false
        streamConfig.allowsConstrainedNetworkAccess = false
        streamConfig.allowsExpensiveNetworkAccess = true
        streamConfig.waitsForConnectivity = false
        streamConfig.requestCachePolicy = .reloadIgnoringLocalCacheData
        streamConfig.httpMaximumConnectionsPerHost = 4
        streamConfig.timeoutIntervalForRequest = 35.0
        streamConfig.timeoutIntervalForResource = 0
        streamSession = URLSession(configuration: streamConfig)

        startMonitor()
    }

    private func startMonitor() {
        monitor.pathUpdateHandler = { [weak self] path in
            let onWifi = path.status == .satisfied && path.usesInterfaceType(.wifi)
            let expensive = path.isExpensive
            let ifaceName = path.availableInterfaces.first(where: { $0.type == .wifi })?.name ?? (onWifi ? "en0" : "none")
            DispatchQueue.main.async {
                self?.isOnWiFi = onWifi
                self?.isExpensive = expensive
                self?.interfaceDescription = onWifi ? "Wi-Fi (\(ifaceName))" : "No Wi-Fi"
            }
        }
        monitor.start(queue: monitorQueue)
    }

    deinit {
        monitor.cancel()
        session.invalidateAndCancel()
        streamSession.invalidateAndCancel()
    }
}
