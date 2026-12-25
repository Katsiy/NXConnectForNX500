// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// 100% pure-HTTP Metol LUT client (`/api/v1/lut/*`), zero SSH.
/// Matches `camera-daemon/src/nx_ext.c` strict whitelist rules.
enum NxLutClient {
    static let tableBytes = NxLutCodec.tableBytes
    static let slotBytes = NxLutCodec.slotBytes

    enum Domain: String, CaseIterable, Identifiable, Sendable {
        case std
        case vlog
        var id: String { rawValue }
    }

    struct LutItem: Identifiable, Equatable, Sendable {
        let name: String
        let domain: Domain
        let favorite: Bool
        let active: Bool

        var id: String { "\(domain.rawValue):\(name)" }
    }

    struct CameraLutState: Equatable, Sendable {
        var supported: Bool = false
        var activeLabel: String?
        var stockPresent: Bool = false
        var standard: [LutItem] = []
        var vlog: [LutItem] = []
        var trashFiles: [String] = []

        var activeBaseName: String? {
            guard let raw = activeLabel?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
                return nil
            }
            if raw.hasPrefix("strength:") {
                return String(raw.dropFirst("strength:".count).prefix(while: { $0 != "@" }))
            }
            if raw.hasPrefix("mix:") || raw.hasPrefix("blend:") {
                return nil
            }
            return raw
        }
    }

    static func isValidImportName(_ name: String) -> Bool {
        NxLutCodec.isValidImportName(name)
    }

    static func isValidNativeBin(_ data: Data) -> Bool {
        NxLutCodec.isValidNativeSlot(data)
    }

    static func fetchState(client: NxCameraClient) async throws -> CameraLutState {
        let (data, http) = try await client.get(pathAndQuery: "/api/v1/lut/state", timeout: 8.0)
        guard http.statusCode == 200,
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw NxError.httpStatus(http.statusCode, "lut/state")
        }
        guard (obj["supported"] as? Bool) == true else {
            return CameraLutState(supported: false)
        }
        let activeLabel = (obj["active"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        let activeBase: String?
        if let raw = activeLabel {
            if raw.hasPrefix("strength:") {
                activeBase = String(raw.dropFirst("strength:".count).prefix(while: { $0 != "@" }))
            } else if raw.hasPrefix("mix:") || raw.hasPrefix("blend:") {
                activeBase = nil
            } else {
                activeBase = raw
            }
        } else {
            activeBase = nil
        }

        var stdItems: [LutItem] = []
        var seenStd = Set<String>()
        if let rawStd = obj["standard"] as? [[String: Any]] {
            for item in rawStd {
                guard let name = (item["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !name.isEmpty, !name.hasPrefix("_"),
                      seenStd.insert(name).inserted else { continue }
                stdItems.append(LutItem(
                    name: name,
                    domain: .std,
                    favorite: (item["fav"] as? Bool) ?? false,
                    active: name == activeBase
                ))
            }
        }
        var seenVlog = Set<String>()
        let vlogItems = ((obj["vlog"] as? [String]) ?? [])
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && !$0.hasPrefix("_") && seenVlog.insert($0).inserted }
            .map { LutItem(name: $0, domain: .vlog, favorite: false, active: $0 == activeBase) }
        let trash = ((obj["trash"] as? [String]) ?? [])
            .filter { $0.hasSuffix(".bin") || $0.hasSuffix(".cube") }
            .sorted()

        return CameraLutState(
            supported: true,
            activeLabel: activeLabel,
            stockPresent: (obj["stock"] as? Bool) ?? false,
            standard: stdItems,
            vlog: vlogItems,
            trashFiles: trash
        )
    }

    /// Downloads a native 17³ CrCbY LUT slot (19,652 B or 19,712 B) from daemon v2 HTTP.
    /// Automatically compiles `.cube` responses when `X-LUT-Format: cube` is returned.
    static func downloadLutSlot(client: NxCameraClient, name: String, domain: Domain) async throws -> Data {
        guard NxLutCodec.isValidLutName(name) else {
            throw NxError.invalidResponse("Invalid LUT name: \(name)")
        }
        let (data, fmt) = try await downloadFile(client: client, name: name, domain: domain)
        if fmt.caseInsensitiveCompare("cube") == .orderedSame {
            guard let text = String(data: data, encoding: .utf8) ?? String(data: data, encoding: .ascii) else {
                throw NxError.invalidResponse("Unable to decode camera .cube response.")
            }
            let cube = try NxLutCodec.parseCube(text)
            return NxLutCodec.compileCubeToNativeSlot(cube)
        }
        return try NxLutCodec.normalizeToSlot(data)
    }

    /// Downloads camera factory `_stock_A17.bin` table if present, returning `nil` when absent.
    static func downloadStockA17(client: NxCameraClient) async -> Data? {
        guard let (data, http) = try? await client.get(
            pathAndQuery: "/api/v1/lut/file?domain=stock",
            timeout: 8.0
        ), http.statusCode == 200, NxLutCodec.isValidNativeSlot(data) else {
            return nil
        }
        return try? NxLutCodec.normalizeToSlot(data)
    }

    static func downloadFile(client: NxCameraClient, name: String, domain: Domain) async throws -> (Data, String) {
        let encName = NxURL.encodeQueryValue(name)
        let (data, http) = try await client.get(
            pathAndQuery: "/api/v1/lut/file?name=\(encName)&domain=\(domain.rawValue)",
            timeout: 12.0
        )
        guard http.statusCode == 200 else {
            throw NxError.httpStatus(http.statusCode, "lut/file")
        }
        let fmt = http.value(forHTTPHeaderField: "X-LUT-Format") ?? "bin"
        return (data, fmt)
    }

    static func apply(client: NxCameraClient, name: String, strengthPct: Int = 100) async throws -> String {
        let pct = min(max(strengthPct, 0), 100)
        if pct == 0 { return try await off(client: client) }
        let enc = NxURL.encodeQueryValue(name)
        return try await postOp(client: client, path: "/api/v1/lut/apply?name=\(enc)&strength=\(pct)")
    }

    static func off(client: NxCameraClient) async throws -> String {
        try await postOp(client: client, path: "/api/v1/lut/off")
    }

    static func toggleFav(client: NxCameraClient, name: String) async throws -> String {
        let enc = NxURL.encodeQueryValue(name)
        return try await postOp(client: client, path: "/api/v1/lut/fav?name=\(enc)")
    }

    static func move(client: NxCameraClient, name: String, direction: String) async throws -> String {
        let enc = NxURL.encodeQueryValue(name)
        return try await postOp(client: client, path: "/api/v1/lut/move?name=\(enc)&dir=\(direction)")
    }

    static func trash(client: NxCameraClient, name: String) async throws -> String {
        let enc = NxURL.encodeQueryValue(name)
        return try await postOp(client: client, path: "/api/v1/lut/del?name=\(enc)")
    }

    static func restore(client: NxCameraClient, fileName: String) async throws -> String {
        let enc = NxURL.encodeQueryValue(fileName)
        return try await postOp(client: client, path: "/api/v1/lut/restore?file=\(enc)")
    }

    /// Uploads a validated native `.bin` slot (19,652 B or 19,712 B) over daemon v2 HTTP.
    static func uploadLutSlot(
        client: NxCameraClient,
        name: String,
        slotBytes: Data,
        domain: Domain = .std
    ) async throws -> String {
        guard NxLutCodec.isValidImportName(name) else {
            throw NxError.invalidResponse("Name must be 1–24 chars (A–Z, a–z, 0–9, _, -), not starting with _ or .")
        }
        let normalized = try NxLutCodec.normalizeToSlot(slotBytes)
        let enc = NxURL.encodeQueryValue(name)
        let (data, http) = try await client.post(
            pathAndQuery: "/api/v1/lut/upload?name=\(enc)&domain=\(domain.rawValue)",
            body: normalized,
            contentType: "application/octet-stream",
            timeout: 15.0
        )
        return try parseOp(data, statusCode: http.statusCode)
    }

    static func upload(client: NxCameraClient, name: String, domain: Domain, binData: Data) async throws -> String {
        try await uploadLutSlot(client: client, name: name, slotBytes: binData, domain: domain)
    }

    private static func postOp(client: NxCameraClient, path: String) async throws -> String {
        let (data, http) = try await client.post(pathAndQuery: path, timeout: 15.0)
        return try parseOp(data, statusCode: http.statusCode)
    }

    private static func parseOp(_ data: Data, statusCode: Int) throws -> String {
        if let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            let ok = (obj["ok"] as? Bool) ?? (200...299).contains(statusCode)
            let msg = (obj["msg"] as? String) ?? (ok ? "OK" : "HTTP \(statusCode)")
            if !ok { throw NxError.invalidResponse(msg) }
            return msg
        }
        guard (200...299).contains(statusCode) else {
            throw NxError.httpStatus(statusCode, "lut op failed")
        }
        return "OK"
    }
}
