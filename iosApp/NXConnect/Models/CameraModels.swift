// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

enum NxKnownNetwork {
    static let daemonPort = 80
    static let reframePort = 8181
    static let cgiPort = 8080

    static let apSubnets = ["192.168.43.", "192.168.1.", "192.168.0.", "10.0.0.", "192.168.4."]
    static let apHosts = [1, 90, 100, 2, 10]
    static let commonDhcpHosts = [2, 20, 30, 39, 50, 100, 103, 104, 105]
    static let knownIps = ["192.168.0.105", "192.168.0.103", "192.168.43.90", "192.168.43.1"]
}

enum NxError: LocalizedError {
    case invalidURL(String)
    case httpStatus(Int, String)
    case invalidResponse(String)
    case notSupported(String)
    case noWiFi
    case photoPermissionDenied
    case cancelled

    var errorDescription: String? {
        switch self {
        case .invalidURL(let url): return "Invalid URL: \(url)"
        case .httpStatus(let code, let detail):
            return detail.isEmpty ? "HTTP \(code)" : "HTTP \(code): \(detail)"
        case .invalidResponse(let msg): return msg
        case .notSupported(let msg): return msg
        case .noWiFi: return NSLocalizedString("error.no_wifi", comment: "")
        case .photoPermissionDenied: return NSLocalizedString("error.photo_permission", comment: "")
        case .cancelled: return "Cancelled"
        }
    }
}

/// Percent-encoding strictly matching RFC 3986 unreserved + optional slash preservation.
/// Uses `%20` for spaces (never `+`), matching camera daemon & Reframe expectations.
enum NxURL {
    private static let queryAllowed: CharacterSet = {
        var set = CharacterSet.alphanumerics
        set.insert(charactersIn: "-._~")
        return set
    }()

    private static let pathSegmentAllowed: CharacterSet = {
        var set = CharacterSet.alphanumerics
        set.insert(charactersIn: "-._~")
        return set
    }()

    static func encodeQueryValue(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: queryAllowed) ?? value
    }

    static func encodeRelPath(_ relPath: String) -> String {
        relPath
            .split(separator: "/", omittingEmptySubsequences: true)
            .map { seg in
                let s = String(seg)
                return s.addingPercentEncoding(withAllowedCharacters: pathSegmentAllowed) ?? s
            }
            .joined(separator: "/")
    }

    static func formatBytes(_ bytes: Int64) -> String {
        guard bytes >= 0 else { return "—" }
        let gb: Double = 1024 * 1024 * 1024
        let mb: Double = 1024 * 1024
        let kb: Double = 1024
        let b = Double(bytes)
        if b >= gb { return String(format: "%.2f GB", b / gb) }
        if b >= mb { return String(format: "%.1f MB", b / mb) }
        if b >= kb { return String(format: "%.0f KB", b / kb) }
        return "\(bytes) B"
    }
}

struct CameraInfo: Equatable, Sendable {
    var model: String?
    var firmware: String?
    var mac: String?
    var batteryPercent: Int?
    var sdTotalBytes: Int64?
    var sdAvailableBytes: Int64?
    var uptimeSeconds: Int64?
    var cameraEpochSeconds: Int64?
    var raw: String = ""

    static func parse(data: Data) -> CameraInfo {
        let raw = String(data: data, encoding: .utf8) ?? ""
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return CameraInfo(raw: raw)
        }
        func strAny(_ keys: String...) -> String? {
            for k in keys {
                if let s = obj[k] as? String, !s.isEmpty { return s }
            }
            return nil
        }
        func intAny(_ keys: String...) -> Int? {
            for k in keys {
                if let v = obj[k] as? Int { return v }
                if let v = obj[k] as? Double { return Int(v) }
            }
            return nil
        }
        func int64Any(_ keys: String...) -> Int64? {
            for k in keys {
                if let v = obj[k] as? Int64 { return v }
                if let v = obj[k] as? Int { return Int64(v) }
                if let v = obj[k] as? Double { return Int64(v) }
            }
            return nil
        }
        let batt = intAny("battery_percent", "batteryPercent", "battery").flatMap { (0...100).contains($0) ? $0 : nil }
        return CameraInfo(
            model: strAny("model", "camera", "modelName"),
            // Always prefer fw_ver over version (matches camera daemon & Reframe contracts).
            firmware: strAny("fw_ver", "firmware", "version", "firmwareVersion"),
            mac: strAny("mac_address", "mac", "macAddress"),
            batteryPercent: batt,
            sdTotalBytes: int64Any("sd_total_bytes"),
            sdAvailableBytes: int64Any("sd_available_bytes"),
            uptimeSeconds: int64Any("uptime_seconds"),
            cameraEpochSeconds: int64Any("camera_epoch_seconds"),
            raw: raw
        )
    }
}

struct CameraStatus: Equatable, Sendable {
    var batteryPercent: Int?
    var batteryLevel: Int?
    var charging: Bool?
    var mode: String?
    var drive: String?
    var hevc: String?

    static func parse(data: Data) -> CameraStatus {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return CameraStatus()
        }
        let rawPct = (obj["battery_percent"] as? Int) ?? (obj["batteryPercent"] as? Int)
        return CameraStatus(
            batteryPercent: rawPct.flatMap { $0 >= 0 ? $0 : nil },
            batteryLevel: (obj["battery_level"] as? Int) ?? (obj["batteryLevel"] as? Int),
            charging: (obj["battery_charging"] as? Bool) ?? (obj["charging"] as? Bool),
            mode: obj["mode"] as? String,
            drive: obj["drive"] as? String,
            hevc: obj["hevc"] as? String
        )
    }
}

struct DirListing: Sendable {
    var path: String
    var dirs: [String]
    var files: [MediaEntry]
    var ok: Bool
    var error: String?
}

struct MediaEntry: Identifiable, Hashable, Sendable {
    let folder: String
    let name: String
    let size: Int64
    let mtime: Int64?

    var id: String { relPath }

    var relPath: String {
        folder.isEmpty ? name : "\(folder)/\(name)"
    }

    var ext: String {
        guard let idx = name.lastIndex(of: ".") else { return "" }
        return String(name[name.index(after: idx)...]).lowercased()
    }

    var stem: String {
        guard let idx = name.lastIndex(of: ".") else { return name }
        return String(name[..<idx])
    }

    var isRaw: Bool { ext == "srw" }
    var isJpeg: Bool { ext == "jpg" || ext == "jpeg" }
    var isVideo: Bool { ext == "mp4" || ext == "mov" }

    var sequenceNumber: Int? {
        let digits = stem.filter { $0.isNumber }
        return digits.isEmpty ? nil : Int(digits)
    }

    static func isMediaFile(_ name: String) -> Bool {
        guard let idx = name.lastIndex(of: ".") else { return false }
        let e = String(name[name.index(after: idx)...]).lowercased()
        return e == "jpg" || e == "jpeg" || e == "srw" || e == "mp4"
    }
}

struct PhotoEvent: Identifiable, Equatable, Sendable {
    let id: Int64
    let dir: String
    let name: String
    let size: Int64
    let mtime: Int64
    let kind: String

    var relPath: String { dir.isEmpty ? name : "\(dir)/\(name)" }
    var stem: String {
        guard let idx = name.lastIndex(of: ".") else { return name }
        return String(name[..<idx])
    }
    var isJpeg: Bool { kind.lowercased() == "jpg" || kind.lowercased() == "jpeg" }
    var isRaw: Bool { kind.lowercased() == "srw" || kind.lowercased() == "raw" }
    var isVideo: Bool { kind.lowercased() == "mp4" || kind.lowercased() == "video" }
}

enum AutoTransferMode: String, CaseIterable, Identifiable, Sendable {
    case jpgOnly = "jpg_only"
    case jpgAndRaw = "jpg_and_raw"
    case previewOnly = "preview_only"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .jpgOnly: return NSLocalizedString("tether.mode.jpg", comment: "")
        case .jpgAndRaw: return NSLocalizedString("tether.mode.jpg_raw", comment: "")
        case .previewOnly: return NSLocalizedString("tether.mode.preview", comment: "")
        }
    }

    func matches(_ event: PhotoEvent) -> Bool {
        switch self {
        case .jpgOnly: return event.isJpeg
        case .jpgAndRaw: return event.isJpeg || event.isRaw
        case .previewOnly: return event.isJpeg || event.isRaw
        }
    }
}

/// X11 keysyms matching camera daemon `web_root/js/keyinput.js` and Android `KeyMap.kt`.
enum CameraKeyMap {
    static let up = "KP_Up"
    static let down = "KP_Down"
    static let left = "KP_Left"
    static let right = "KP_Right"
    static let ok = "KP_Enter"
    static let menu = "Menu"
    static let del = "KP_Delete"
    static let s1 = "Super_L"
    static let s2 = "Super_R"
    static let fn = "XF86HomePage"
    static let playback = "XF86Tools"
    static let ael = "XF86Favorites"
    static let rec = "XF86WebCam"
    static let iso = "XF86Launch7"
    static let wb = "XF86Launch6"
    static let afMode = "XF86TaskPane"
    static let afOn = "XF86Launch9"
    static let meter = "Hiragana_Katakana"
    static let jogCW = "XF86AudioNext"
    static let jogCCW = "XF86AudioPrev"
    static let wheelCW = "Left"
    static let wheelCCW = "Right"

    static func evKeysym(forModel model: String?) -> String {
        guard let m = model?.uppercased(), m.contains("NX1") else {
            return "XF86Reload"
        }
        return "XF86WWW"
    }
}

struct DiscoveredCamera: Identifiable, Equatable, Sendable {
    var id: String { "\(ip):\(port)" }
    let ip: String
    let port: Int
    let info: CameraInfo
    let caps: DaemonCaps
    let isReframeOnly: Bool

    var profile: FirmwareProfile {
        isReframeOnly ? .pureReframe : caps.firmwareProfile
    }
}
