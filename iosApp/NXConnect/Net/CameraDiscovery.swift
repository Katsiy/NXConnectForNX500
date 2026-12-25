// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Darwin
import Foundation

/// Multicast-free camera discovery for AltStore / Sideloadly free Apple ID provisioning.
///
/// Order:
///  1. Cached `last_ip` (port 80 daemon /caps + /info, or port 8181 Reframe /hello).
///  2. Local IPv4 / subnet from POSIX `getifaddrs()` (requires NO entitlement).
///  3. Gateway (`.1`), AP hosts (`.1, .90, .100, .2, .10`), common DHCP hosts, and documented IPs.
///  4. Bounded concurrent `/24` HTTP sweep (max 24 in flight, 1.0 s timeout).
enum CameraDiscovery {
    private static let lastIpKey = "nx.last_ip"
    private static let lastPortKey = "nx.last_port"
    private static let maxConcurrency = 24

    static var cachedIp: String? {
        get { UserDefaults.standard.string(forKey: lastIpKey) }
        set { UserDefaults.standard.set(newValue, forKey: lastIpKey) }
    }

    static var cachedPort: Int {
        get {
            let p = UserDefaults.standard.integer(forKey: lastPortKey)
            return p > 0 ? p : NxKnownNetwork.daemonPort
        }
        set { UserDefaults.standard.set(newValue, forKey: lastPortKey) }
    }

    /// Reads the active IPv4 address on Wi-Fi (`en0` preferred) via `getifaddrs()`.
    /// Works on free Apple IDs with zero special entitlements.
    static func localWiFiIPv4() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        var fallback: String?
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let current = ptr {
            defer { ptr = current.pointee.ifa_next }
            let flags = Int32(current.pointee.ifa_flags)
            guard (flags & IFF_UP) != 0, (flags & IFF_LOOPBACK) == 0,
                  let addr = current.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET) else { continue }

            let name = String(cString: current.pointee.ifa_name)
            var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            var sinAddr = addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
            guard inet_ntop(AF_INET, &sinAddr, &buf, socklen_t(INET_ADDRSTRLEN)) != nil else { continue }
            let ip = String(cString: buf)
            if ip.hasPrefix("169.254.") { continue } // skip link-local

            if name == "en0" {
                return ip
            }
            if fallback == nil && (name.hasPrefix("en") || ip.hasPrefix("192.168.") || ip.hasPrefix("10.")) {
                fallback = ip
            }
        }
        return fallback
    }

    static func subnetPrefix(of ipv4: String) -> String? {
        let parts = ipv4.split(separator: ".")
        guard parts.count == 4 else { return nil }
        return "\(parts[0]).\(parts[1]).\(parts[2])."
    }

    /// Directly verifies an explicit IP (and optional port).
    static func verify(
        ip rawIp: String,
        port: Int? = nil,
        session: URLSession = CameraSession.shared.session
    ) async -> DiscoveredCamera? {
        let ip = rawIp.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !ip.isEmpty else { return nil }

        if let port = port {
            if port == NxKnownNetwork.reframePort {
                return await probeReframe(ip: ip, port: port, timeout: 2.2, session: session)
            }
            return await probeDaemon(ip: ip, port: port, timeout: 2.2, session: session)
        }
        return await probeHost(ip: ip, timeout: 2.0, session: session)
    }

    /// Runs full multicast-free discovery: cached IP -> priority hosts -> bounded `/24` sweep.
    static func discover(
        session: URLSession = CameraSession.shared.session,
        onProgress: @escaping @Sendable (String) -> Void = { _ in }
    ) async -> DiscoveredCamera? {
        var seen = Set<String>()

        // 1) Last connected IP
        if let last = cachedIp?.trimmingCharacters(in: .whitespacesAndNewlines), !last.isEmpty {
            seen.insert(last)
            onProgress(String(format: NSLocalizedString("discover.checking_cache", comment: ""), last))
            let cachedP = cachedPort
            if let found = await verify(ip: last, port: cachedP == NxKnownNetwork.daemonPort ? nil : cachedP, session: session) {
                return found
            }
            if let found = await probeHost(ip: last, timeout: 1.5, session: session) {
                return found
            }
        }

        // 2) Priority hosts on current subnet (gateway + AP defaults + common DHCP hosts)
        let localIp = localWiFiIPv4()
        let prefix = localIp.flatMap(subnetPrefix(of:))

        var priority: [String] = []
        if let prefix = prefix {
            let hosts = NxKnownNetwork.apHosts + NxKnownNetwork.commonDhcpHosts
            for h in hosts {
                let candidate = "\(prefix)\(h)"
                if candidate != localIp && seen.insert(candidate).inserted {
                    priority.append(candidate)
                }
            }
        } else {
            for sub in NxKnownNetwork.apSubnets {
                for h in NxKnownNetwork.apHosts {
                    let candidate = "\(sub)\(h)"
                    if seen.insert(candidate).inserted {
                        priority.append(candidate)
                    }
                }
            }
        }
        for known in NxKnownNetwork.knownIps where seen.insert(known).inserted {
            priority.append(known)
        }

        if !priority.isEmpty {
            onProgress(String(format: NSLocalizedString("discover.priority_scan", comment: ""), priority.count))
            if let found = await sweep(ips: priority, timeout: 1.2, session: session) {
                return found
            }
        }

        // 3) Full bounded /24 HTTP sweep on active Wi-Fi subnet
        if let prefix = prefix {
            var subnet: [String] = []
            for h in 1...254 {
                let candidate = "\(prefix)\(h)"
                if candidate != localIp && seen.insert(candidate).inserted {
                    subnet.append(candidate)
                }
            }
            if !subnet.isEmpty {
                onProgress(String(format: NSLocalizedString("discover.subnet_scan", comment: ""), "\(prefix)0/24"))
                if let found = await sweep(ips: subnet, timeout: 1.0, session: session) {
                    return found
                }
            }
        }

        return nil
    }

    private static func sweep(
        ips: [String],
        timeout: TimeInterval,
        session: URLSession
    ) async -> DiscoveredCamera? {
        var idx = 0
        while idx < ips.count {
            let end = min(idx + maxConcurrency, ips.count)
            let chunk = Array(ips[idx..<end])
            idx = end

            let found: DiscoveredCamera? = await withTaskGroup(of: DiscoveredCamera?.self) { group in
                for ip in chunk {
                    group.addTask {
                        await probeHost(ip: ip, timeout: timeout, session: session)
                    }
                }
                for await result in group {
                    if let cam = result {
                        group.cancelAll()
                        return cam
                    }
                }
                return nil
            }
            if let found = found {
                return found
            }
        }
        return nil
    }

    private static func probeHost(
        ip: String,
        timeout: TimeInterval,
        session: URLSession
    ) async -> DiscoveredCamera? {
        if let daemon = await probeDaemon(ip: ip, port: NxKnownNetwork.daemonPort, timeout: timeout, session: session) {
            return daemon
        }
        return await probeReframe(ip: ip, port: NxKnownNetwork.reframePort, timeout: timeout, session: session)
    }

    private static func probeDaemon(
        ip: String,
        port: Int,
        timeout: TimeInterval,
        session: URLSession
    ) async -> DiscoveredCamera? {
        let base = port == 80 ? "http://\(ip)" : "http://\(ip):\(port)"
        guard let infoURL = URL(string: "\(base)/api/v1/camera/info") else { return nil }
        var infoReq = URLRequest(url: infoURL, timeoutInterval: timeout)
        infoReq.httpMethod = "GET"

        guard let (infoData, infoResp) = try? await session.data(for: infoReq),
              let http = infoResp as? HTTPURLResponse,
              http.statusCode == 200,
              !infoData.isEmpty,
              let infoText = String(data: infoData, encoding: .utf8),
              infoText.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("{") else {
            return nil
        }

        let info = CameraInfo.parse(data: infoData)

        var caps = DaemonCaps.legacyV1
        if let capsURL = URL(string: "\(base)/api/v1/caps") {
            var capsReq = URLRequest(url: capsURL, timeoutInterval: min(timeout + 0.5, 2.0))
            capsReq.httpMethod = "GET"
            if let (capsData, capsResp) = try? await session.data(for: capsReq),
               let capsHttp = capsResp as? HTTPURLResponse,
               capsHttp.statusCode == 200,
               !capsData.isEmpty {
                caps = DaemonCaps.parse(data: capsData)
            }
        }

        return DiscoveredCamera(ip: ip, port: port, info: info, caps: caps, isReframeOnly: false)
    }

    /// Probes Reframe wireless gallery on port 8181. Rejects `service: "rvf"` (RVF-only mode).
    private static func probeReframe(
        ip: String,
        port: Int,
        timeout: TimeInterval,
        session: URLSession
    ) async -> DiscoveredCamera? {
        let base = "http://\(ip):\(port)"
        guard let helloURL = URL(string: "\(base)/api/v1/camera/hello") else { return nil }
        var helloReq = URLRequest(url: helloURL, timeoutInterval: timeout)
        helloReq.httpMethod = "GET"

        guard let (helloData, helloResp) = try? await session.data(for: helloReq),
              let http = helloResp as? HTTPURLResponse,
              http.statusCode == 200,
              !helloData.isEmpty,
              let helloObj = (try? JSONSerialization.jsonObject(with: helloData)) as? [String: Any],
              let model = helloObj["model"] as? String, !model.isEmpty else {
            return nil
        }

        // Native RVF mode returns 404 RVF_ONLY for gallery/thumb/file.
        if let service = helloObj["service"] as? String,
           service.caseInsensitiveCompare("rvf") == .orderedSame {
            return nil
        }

        var info = CameraInfo.parse(data: helloData)
        if let infoURL = URL(string: "\(base)/api/v1/camera/info") {
            var infoReq = URLRequest(url: infoURL, timeoutInterval: min(timeout + 0.4, 2.0))
            if let (infoData, infoResp) = try? await session.data(for: infoReq),
               let infoHttp = infoResp as? HTTPURLResponse,
               infoHttp.statusCode == 200,
               !infoData.isEmpty {
                info = CameraInfo.parse(data: infoData)
            }
        }

        return DiscoveredCamera(
            ip: ip,
            port: port,
            info: info,
            caps: .legacyV1,
            isReframeOnly: true
        )
    }
}
