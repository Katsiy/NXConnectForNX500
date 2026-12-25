// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// Capability flags negotiated with the camera daemon via `GET /api/v1/caps`.
/// Matches Android `DaemonCaps.kt` and `camera-daemon/src/nx_ext.c`.
struct DaemonCaps: Equatable, Sendable {
    var version: Int = 1
    var daemon: String = "nx-rc-v1"
    var env: String = "unknown"
    var reframe: Bool = false
    var metol: Bool = false
    var companion: Bool = false
    var mjpeg: Bool = false
    var osdZ: Bool = false
    var fsApi: Bool = false
    var fsEvents: Bool = false
    var rawThumb: Bool = false
    var lut: Bool = false
    var shutterSound: Bool = false
    var hist: Bool = false
    var timeSync: Bool = false

    static let legacyV1 = DaemonCaps()

    var isV2: Bool { version >= 2 }

    var firmwareProfile: FirmwareProfile {
        if env == "reframe_companion" || (reframe && !metol && companion) {
            return .reframeCompanion
        }
        if env == "reframe_metol" || (reframe && metol) {
            return .reframeMetol
        }
        if env == "pure_metol" || env == "metol" || (metol && !reframe) {
            return .pureMetol
        }
        if env == "standalone" {
            return .unknown
        }
        return .unknown
    }

    var shortFeatureList: [String] {
        var features: [String] = []
        if mjpeg { features.append("MJPEG") }
        if osdZ { features.append("OSD-Z") }
        if rawThumb { features.append("RAW") }
        if lut { features.append("LUT") }
        if fsEvents { features.append("SSE") }
        if shutterSound { features.append("Sound") }
        if timeSync { features.append("Time") }
        return features
    }

    static func parse(data: Data) -> DaemonCaps {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return .legacyV1
        }
        let ver = (obj["version"] as? Int) ?? (obj["version"] as? Double).map(Int.init) ?? 1
        let defaultDaemon = ver >= 2 ? "nx-rc-v2" : "nx-rc-v1"
        return DaemonCaps(
            version: ver,
            daemon: (obj["daemon"] as? String) ?? defaultDaemon,
            env: ((obj["env"] as? String) ?? "unknown").lowercased(),
            reframe: (obj["reframe"] as? Bool) ?? false,
            metol: (obj["metol"] as? Bool) ?? false,
            companion: (obj["companion"] as? Bool) ?? false,
            mjpeg: (obj["mjpeg"] as? Bool) ?? false,
            osdZ: (obj["osd_z"] as? Bool) ?? false,
            fsApi: (obj["fs_api"] as? Bool) ?? false,
            fsEvents: (obj["fs_events"] as? Bool) ?? false,
            rawThumb: (obj["raw_thumb"] as? Bool) ?? false,
            lut: (obj["lut"] as? Bool) ?? false,
            shutterSound: (obj["shutter_sound"] as? Bool) ?? false,
            hist: (obj["hist"] as? Bool) ?? false,
            timeSync: (obj["time_sync"] as? Bool) ?? false
        )
    }
}
