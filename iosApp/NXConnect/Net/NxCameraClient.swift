// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// 100% pure-HTTP camera client for daemon v2 (port 80) and Reframe gallery (port 8181).
/// Zero SSH dependencies. Uses dedicated Wi-Fi-only `CameraSession`.
final class NxCameraClient: Sendable {
    let ip: String
    let port: Int
    let cgiPort: Int
    let isReframeOnly: Bool
    let caps: DaemonCaps
    private let session: URLSession

    var baseURL: String {
        port == 80 ? "http://\(ip)" : "http://\(ip):\(port)"
    }

    var cgiURL: String {
        cgiPort == 80 ? "http://\(ip)" : "http://\(ip):\(cgiPort)"
    }

    var profile: FirmwareProfile {
        isReframeOnly ? .pureReframe : caps.firmwareProfile
    }

    init(
        ip: String,
        port: Int = NxKnownNetwork.daemonPort,
        cgiPort: Int = NxKnownNetwork.cgiPort,
        isReframeOnly: Bool = false,
        caps: DaemonCaps = .legacyV1,
        session: URLSession = CameraSession.shared.session
    ) {
        self.ip = ip
        self.port = port
        self.cgiPort = cgiPort
        self.isReframeOnly = isReframeOnly
        self.caps = caps
        self.session = session
    }

    // MARK: - Core HTTP helpers

    func get(pathAndQuery: String, timeout: TimeInterval = 10.0) async throws -> (Data, HTTPURLResponse) {
        let full = "\(baseURL)\(pathAndQuery)"
        guard let url = URL(string: full) else { throw NxError.invalidURL(full) }
        var req = URLRequest(url: url, timeoutInterval: timeout)
        req.httpMethod = "GET"
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP response for \(pathAndQuery)")
        }
        return (data, http)
    }

    func post(
        pathAndQuery: String,
        body: Data = Data(),
        contentType: String = "application/octet-stream",
        timeout: TimeInterval = 15.0
    ) async throws -> (Data, HTTPURLResponse) {
        let full = "\(baseURL)\(pathAndQuery)"
        guard let url = URL(string: full) else { throw NxError.invalidURL(full) }
        var req = URLRequest(url: url, timeoutInterval: timeout)
        req.httpMethod = "POST"
        req.httpBody = body
        if !body.isEmpty {
            req.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP response for \(pathAndQuery)")
        }
        return (data, http)
    }

    // MARK: - Info & Capabilities

    func fetchCaps() async throws -> DaemonCaps {
        guard !isReframeOnly else { return .legacyV1 }
        let (data, http) = try await get(pathAndQuery: "/api/v1/caps", timeout: 2.5)
        guard http.statusCode == 200, !data.isEmpty else { return .legacyV1 }
        return DaemonCaps.parse(data: data)
    }

    func fetchInfo() async throws -> CameraInfo {
        let (data, http) = try await get(pathAndQuery: "/api/v1/camera/info", timeout: 3.5)
        guard http.statusCode == 200 else {
            throw NxError.httpStatus(http.statusCode, "info")
        }
        return CameraInfo.parse(data: data)
    }

    func fetchStatus() async throws -> CameraStatus {
        guard !isReframeOnly else { return CameraStatus() }
        let (data, http) = try await get(pathAndQuery: "/api/v1/camera/status", timeout: 3.5)
        guard http.statusCode == 200 else {
            throw NxError.httpStatus(http.statusCode, "status")
        }
        return CameraStatus.parse(data: data)
    }

    // MARK: - Gallery / Filesystem

    func listFolders() async throws -> [String] {
        let listing = try await listDir(path: "")
        guard listing.ok else {
            throw NxError.invalidResponse(listing.error ?? "Unable to list DCIM")
        }
        return listing.dirs.sorted(by: >)
    }

    func listMedia(folder: String) async throws -> [MediaEntry] {
        let listing = try await listDir(path: folder)
        guard listing.ok else {
            throw NxError.invalidResponse(listing.error ?? "Unable to list \(folder)")
        }
        return listing.files
            .filter { MediaEntry.isMediaFile($0.name) }
            .sorted { a, b in
                let sa = a.sequenceNumber ?? -1
                let sb = b.sequenceNumber ?? -1
                if sa != sb { return sa > sb }
                return a.name > b.name
            }
    }

    func listDir(path: String) async throws -> DirListing {
        let clean = path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))

        if isReframeOnly {
            return try await listReframeDir(cleanPath: clean)
        }

        // Primary: v2 daemon `/api/v1/fs/dirlist`
        if caps.fsApi {
            let q = NxURL.encodeQueryValue(clean)
            if let (data, http) = try? await get(pathAndQuery: "/api/v1/fs/dirlist?p=\(q)", timeout: 8.0),
               http.statusCode == 200,
               let parsed = Self.parseV2DirListing(data: data, fallbackPath: clean) {
                return parsed
            }
        }

        // Legacy fallback: 8080 busybox CGI
        let q = NxURL.encodeQueryValue(clean)
        guard let cgiReqURL = URL(string: "\(cgiURL)/cgi-bin/dirlist?p=\(q)") else {
            return DirListing(path: clean, dirs: [], files: [], ok: false, error: "Invalid CGI URL")
        }
        var req = URLRequest(url: cgiReqURL, timeoutInterval: 8.0)
        req.httpMethod = "GET"
        do {
            let (data, resp) = try await session.data(for: req)
            guard let http = resp as? HTTPURLResponse, http.statusCode == 200,
                  let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                  (obj["ok"] as? Bool) == true else {
                return DirListing(path: clean, dirs: [], files: [], ok: false, error: "Directory listing unavailable")
            }
            let dirs = (obj["dirs"] as? [String]) ?? []
            let files = ((obj["files"] as? [String]) ?? []).map {
                MediaEntry(folder: clean, name: $0, size: -1, mtime: nil)
            }
            return DirListing(path: (obj["path"] as? String) ?? clean, dirs: dirs, files: files, ok: true, error: nil)
        } catch {
            return DirListing(path: clean, dirs: [], files: [], ok: false, error: error.localizedDescription)
        }
    }

    private func listReframeDir(cleanPath: String) async throws -> DirListing {
        var dirs: [String] = []
        var files: [MediaEntry] = []
        var offset = 0
        var pages = 0

        while pages < 50 {
            pages += 1
            let enc = NxURL.encodeQueryValue(cleanPath)
            let (data, http) = try await get(pathAndQuery: "/api/v1/gallery/list?dir=\(enc)&offset=\(offset)", timeout: 8.0)
            guard (200...299).contains(http.statusCode),
                  let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
                return DirListing(path: cleanPath, dirs: [], files: [], ok: false, error: "HTTP \(http.statusCode)")
            }
            if let items = obj["items"] as? [[String: Any]] {
                for item in items {
                    guard let name = item["name"] as? String, !name.isEmpty else { continue }
                    if cleanPath.isEmpty {
                        dirs.append(name)
                    } else {
                        let bytes = (item["bytes"] as? Int64)
                            ?? (item["bytes"] as? Int).map(Int64.init)
                            ?? (item["bytes"] as? Double).map(Int64.init)
                            ?? -1
                        files.append(MediaEntry(folder: cleanPath, name: name, size: bytes, mtime: nil))
                    }
                }
            }
            let next = (obj["next"] as? Int) ?? (obj["next"] as? Double).map(Int.init) ?? -1
            if next < 0 || next <= offset { break }
            offset = next
        }
        return DirListing(path: cleanPath, dirs: dirs, files: files, ok: true, error: nil)
    }

    static func parseV2DirListing(data: Data, fallbackPath: String) -> DirListing? {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              (obj["ok"] as? Bool) == true else { return nil }
        let dirs = (obj["dirs"] as? [String]) ?? []
        var files: [MediaEntry] = []
        if let rawFiles = obj["files"] as? [Any] {
            for item in rawFiles {
                if let name = item as? String {
                    files.append(MediaEntry(folder: fallbackPath, name: name, size: -1, mtime: nil))
                } else if let dict = item as? [String: Any], let name = dict["name"] as? String {
                    let sz = (dict["size"] as? Int64)
                        ?? (dict["size"] as? Int).map(Int64.init)
                        ?? (dict["size"] as? Double).map(Int64.init)
                        ?? -1
                    let mt = (dict["mtime"] as? Int64)
                        ?? (dict["mtime"] as? Int).map(Int64.init)
                        ?? (dict["mtime"] as? Double).map(Int64.init)
                    files.append(MediaEntry(folder: fallbackPath, name: name, size: sz, mtime: mt))
                }
            }
        }
        return DirListing(
            path: (obj["path"] as? String) ?? fallbackPath,
            dirs: dirs,
            files: files,
            ok: true,
            error: nil
        )
    }

    /// Downloads a JPEG thumbnail or 1616×1080 embedded preview.
    /// Returns `nil` cleanly on HTTP `204 No Content` (missing/unready preview).
    func fetchThumb(relPath: String, large: Bool = false) async throws -> Data? {
        let enc = NxURL.encodeQueryValue(relPath)

        if isReframeOnly {
            let (data, http) = try await get(pathAndQuery: "/thumb?f=\(enc)", timeout: 15.0)
            if http.statusCode == 204 { return nil }
            guard http.statusCode == 200, !data.isEmpty, Self.looksLikeJpeg(data, http: http) else {
                return nil
            }
            return data
        }

        if caps.fsApi {
            let sz = large ? "large" : "small"
            let (data, http) = try await get(pathAndQuery: "/api/v1/fs/thumb?f=\(enc)&size=\(sz)", timeout: large ? 25.0 : 15.0)
            if http.statusCode == 204 { return nil }
            if (200...299).contains(http.statusCode), !data.isEmpty, Self.looksLikeJpeg(data, http: http) {
                return data
            }
            if relPath.lowercased().hasSuffix(".srw") {
                return nil
            }
        }

        // Legacy 8080 CGI fallback for JPGs
        let width = large ? 1024 : 400
        let quality = large ? 88 : 80
        guard let url = URL(string: "\(cgiURL)/cgi-bin/thumb?f=\(enc)&w=\(width)&q=\(quality)") else {
            return nil
        }
        let (data, resp) = try await session.data(from: url)
        guard let http = resp as? HTTPURLResponse else { return nil }
        if http.statusCode == 204 { return nil }
        guard http.statusCode == 200, !data.isEmpty, Self.looksLikeJpeg(data, http: http) else {
            return nil
        }
        return data
    }

    /// URL for full original file download (`%20`-encoded, never `+`).
    func fileURL(relPath: String) -> URL? {
        if isReframeOnly {
            let enc = NxURL.encodeQueryValue(relPath)
            return URL(string: "\(baseURL)/file?f=\(enc)")
        }
        let encodedPath = NxURL.encodeRelPath(relPath)
        return URL(string: "\(baseURL)/DCIM/\(encodedPath)")
    }

    /// Streams full file download to a temporary local file URL for low peak RAM.
    func downloadFile(relPath: String) async throws -> URL {
        guard let url = fileURL(relPath: relPath) else {
            throw NxError.invalidURL(relPath)
        }
        var req = URLRequest(url: url, timeoutInterval: 180.0)
        req.httpMethod = "GET"
        let (tmpURL, resp) = try await session.download(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP response downloading \(relPath)")
        }
        guard (200...299).contains(http.statusCode) else {
            try? FileManager.default.removeItem(at: tmpURL)
            throw NxError.httpStatus(http.statusCode, relPath)
        }
        return tmpURL
    }

    // MARK: - Live View / Remote Control

    func mjpegURL(quality: Int = 68, fps: Int = 25, scale: Int = 1) -> URL? {
        let q = min(max(quality, 25), 95)
        let f = min(max(fps, 1), 30)
        let s = min(max(scale, 1), 2)
        return URL(string: "\(baseURL)/api/v1/liveview/mjpeg?q=\(q)&fps=\(f)&scale=\(s)")
    }

    func fetchSingleJpeg(quality: Int = 70, scale: Int = 1) async throws -> Data? {
        let q = min(max(quality, 25), 95)
        let s = min(max(scale, 1), 2)
        let (data, http) = try await get(pathAndQuery: "/api/v1/liveview/jpeg?q=\(q)&scale=\(s)", timeout: 4.0)
        guard http.statusCode == 200, !data.isEmpty, Self.looksLikeJpeg(data, http: http) else {
            return nil
        }
        return data
    }

    /// Fetches incremental OSD mirror delta frame via `POST /api/v1/osd/get` (or `?z=1` when `useZlib`).
    ///
    /// Enforces the daemon `last_hashs[120]` invariant: `hashsParam` MUST be exactly 120 8-char
    /// lowercase hex hashes (960 chars). Returns empty `Data()` on HTTP 200 standby responses.
    /// Automatically inflates RFC 1950 zlib payloads when `X-OSD-Encoding: zlib` is returned.
    func fetchOsd(hashsParam: String, useZlib: Bool) async throws -> Data {
        guard !isReframeOnly else {
            throw NxError.notSupported("OSD mirror requires daemon")
        }
        guard hashsParam.count == OsdProtocol.maxBlocks * 8,
              hashsParam.utf8.allSatisfy({ ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }) else {
            throw NxError.invalidResponse(
                "OSD hashs must be \(OsdProtocol.maxBlocks) lowercase 8-char hex values"
            )
        }

        let path = useZlib ? "/api/v1/osd/get?z=1" : "/api/v1/osd/get"
        let full = "\(baseURL)\(path)"
        guard let url = URL(string: full) else { throw NxError.invalidURL(full) }

        var req = URLRequest(url: url, timeoutInterval: 5.0)
        req.httpMethod = "POST"
        req.cachePolicy = .reloadIgnoringLocalCacheData
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        req.setValue("keep-alive", forHTTPHeaderField: "Connection")
        req.httpBody = Data("hashs=\(hashsParam)".utf8)

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP response for \(path)")
        }
        guard (200...299).contains(http.statusCode) else {
            throw NxError.httpStatus(http.statusCode, "osd/get")
        }
        guard !data.isEmpty else { return Data() }

        if useZlib,
           let enc = http.value(forHTTPHeaderField: "X-OSD-Encoding"),
           enc.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == "zlib" {
            return try OsdProtocol.inflateZlib(data)
        }
        return data
    }

    /// Injects a virtual touch click at camera frame coordinates `(x, y)` (`mousemove`, `mousedown`, `mouseup`).
    func mouseClick(x: Int, y: Int) async throws {
        guard !isReframeOnly else {
            throw NxError.notSupported("Touch injection requires daemon")
        }
        let (_, h1) = try await get(pathAndQuery: "/api/v1/input/inject?mousemove=\(x)-\(y)", timeout: 4.0)
        if h1.statusCode >= 400 { throw NxError.httpStatus(h1.statusCode, "mousemove") }
        let (_, h2) = try await get(pathAndQuery: "/api/v1/input/inject?mousedown=1", timeout: 4.0)
        if h2.statusCode >= 400 { throw NxError.httpStatus(h2.statusCode, "mousedown") }
        let (_, h3) = try await get(pathAndQuery: "/api/v1/input/inject?mouseup=1", timeout: 4.0)
        if h3.statusCode >= 400 { throw NxError.httpStatus(h3.statusCode, "mouseup") }
    }

    func eventsURL(since: Int64? = nil) -> URL? {
        if let since = since, since >= 0 {
            return URL(string: "\(baseURL)/api/v1/fs/events?since=\(since)")
        }
        return URL(string: "\(baseURL)/api/v1/fs/events")
    }

    func sendKey(_ keysym: String) async throws {
        guard !isReframeOnly else { throw NxError.notSupported("Remote control requires daemon") }
        let enc = NxURL.encodeQueryValue(keysym)
        let (_, http) = try await get(pathAndQuery: "/api/v1/input/inject?key=\(enc)", timeout: 4.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, keysym) }
    }

    func keyDown(_ keysym: String) async throws {
        let enc = NxURL.encodeQueryValue(keysym)
        let (_, http) = try await get(pathAndQuery: "/api/v1/input/inject?keydown=\(enc)", timeout: 4.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, keysym) }
    }

    func keyUp(_ keysym: String) async throws {
        let enc = NxURL.encodeQueryValue(keysym)
        let (_, http) = try await get(pathAndQuery: "/api/v1/input/inject?keyup=\(enc)", timeout: 4.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, keysym) }
    }

    func keepAlive() async {
        guard !isReframeOnly else { return }
        _ = try? await get(pathAndQuery: "/api/v1/input/inject_keep_alive", timeout: 4.0)
    }

    /// Triggers S1 half-press hold -> S2 full-press -> release sequence (verified on NX500 hardware).
    func fireShutterSequence() async throws {
        try await keyDown(CameraKeyMap.s1)
        try await Task.sleep(nanoseconds: 450_000_000)
        do {
            try await sendKey(CameraKeyMap.s2)
            try await Task.sleep(nanoseconds: 1_200_000_000)
        } catch {
            try? await keyUp(CameraKeyMap.s1)
            throw error
        }
        try? await keyUp(CameraKeyMap.s1)
    }

    /// Starts a Bulb long exposure (`S1` down -> 450ms AF wait -> `S2` down).
    /// Always releases `S2 -> 120ms -> S1` if cancelled or if an error occurs before completion.
    func startBulbExposure() async throws {
        try Task.checkCancellation()
        try await keyDown(CameraKeyMap.s1)
        do {
            try await Task.sleep(nanoseconds: 450_000_000)
            try Task.checkCancellation()
            try await keyDown(CameraKeyMap.s2)
        } catch {
            await stopBulbExposure()
            throw error
        }
    }

    /// Safely releases Bulb shutter (`S2` up -> 120ms -> `S1` up). Never leaves shutter stuck down.
    func stopBulbExposure() async {
        try? await keyUp(CameraKeyMap.s2)
        try? await Task.sleep(nanoseconds: 120_000_000)
        try? await keyUp(CameraKeyMap.s1)
    }

    func setShutterType(silent: Bool) async throws {
        let path = silent ? "/api/v1/shutter/silent" : "/api/v1/shutter/normal"
        let (_, http) = try await get(pathAndQuery: path, timeout: 6.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, path) }
    }

    func setLCD(on: Bool) async throws {
        let path = on ? "/api/v1/lcd/on" : "/api/v1/lcd/off"
        let (_, http) = try await get(pathAndQuery: path, timeout: 4.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, path) }
    }

    func setLED(on: Bool) async throws {
        let path = on ? "/api/v1/led/on" : "/api/v1/led/off"
        let (_, http) = try await get(pathAndQuery: path, timeout: 4.0)
        if http.statusCode >= 400 { throw NxError.httpStatus(http.statusCode, path) }
    }

    // MARK: - Wall-clock sync (v2 HTTP only, zero SSH)

    func syncTime(date: Date = Date()) async throws -> String {
        guard caps.timeSync else {
            throw NxError.notSupported(NSLocalizedString("error.time_sync_v2_only", comment: ""))
        }
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = TimeZone.current
        fmt.dateFormat = "yyyy-MM-dd HH:mm:ss"
        let wall = fmt.string(from: date)
        let enc = NxURL.encodeQueryValue(wall)
        let (data, http) = try await post(pathAndQuery: "/api/v1/time/sync?wall=\(enc)", timeout: 5.0)
        guard (200...299).contains(http.statusCode) else {
            throw NxError.httpStatus(http.statusCode, "time/sync")
        }
        if let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            let ok = (obj["ok"] as? Bool) ?? false
            let msg = (obj["msg"] as? String) ?? wall
            if !ok { throw NxError.invalidResponse(msg) }
            return msg
        }
        return wall
    }

    private static func looksLikeJpeg(_ data: Data, http: HTTPURLResponse) -> Bool {
        if let ct = http.value(forHTTPHeaderField: "Content-Type")?.lowercased(),
           ct.contains("image/jpeg") || ct.contains("image/jpg") {
            return data.count >= 4 && data[0] == 0xFF && data[1] == 0xD8
        }
        return data.count >= 4 && data[0] == 0xFF && data[1] == 0xD8
    }
}
