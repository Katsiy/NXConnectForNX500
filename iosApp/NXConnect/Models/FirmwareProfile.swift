// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// 4-state camera firmware ecosystem profile (+ unknown fallback), matching Android `FirmwareProfile.kt`.
enum FirmwareProfile: String, Equatable, Sendable {
    case pureReframe
    case reframeCompanion
    case pureMetol
    case reframeMetol
    case unknown

    var isReframeOnly: Bool { self == .pureReframe }

    var supportsRemote: Bool { self != .pureReframe }

    var supportsLut: Bool {
        self == .pureMetol || self == .reframeMetol || self == .unknown
    }

    var hasLutConflictWarning: Bool { self == .reframeMetol }

    var displayName: String {
        switch self {
        case .pureReframe: return NSLocalizedString("profile.pure_reframe", comment: "")
        case .reframeCompanion: return NSLocalizedString("profile.reframe_companion", comment: "")
        case .pureMetol: return NSLocalizedString("profile.pure_metol", comment: "")
        case .reframeMetol: return NSLocalizedString("profile.reframe_metol", comment: "")
        case .unknown: return NSLocalizedString("profile.unknown", comment: "")
        }
    }
}
