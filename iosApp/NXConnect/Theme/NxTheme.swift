// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UIKit

/// Neutral Day/Night palette mirroring Android v1.2.0 (`#F6F6F4` warm paper / `#0E0E10` matte charcoal).
enum NxTheme {
    enum Mode: String, CaseIterable, Identifiable {
        case system
        case light
        case dark

        var id: String { rawValue }

        var colorScheme: ColorScheme? {
            switch self {
            case .system: return nil
            case .light: return .light
            case .dark: return .dark
            }
        }
    }

    static func adaptive(light: UInt32, dark: UInt32) -> Color {
        Color(uiColor: UIColor { traits in
            let hex = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(
                red: CGFloat((hex >> 16) & 0xFF) / 255.0,
                green: CGFloat((hex >> 8) & 0xFF) / 255.0,
                blue: CGFloat(hex & 0xFF) / 255.0,
                alpha: 1.0
            )
        })
    }

    static let background = adaptive(light: 0xF6F6F4, dark: 0x0E0E10)
    static let surface = adaptive(light: 0xFFFFFF, dark: 0x1A1A1D)
    static let surfaceLow = adaptive(light: 0xF2F2EF, dark: 0x141416)
    static let surfaceVariant = adaptive(light: 0xEAEAE5, dark: 0x27272B)
    static let onSurface = adaptive(light: 0x18181A, dark: 0xF2F2F4)
    static let onSurfaceVariant = adaptive(light: 0x5A5A60, dark: 0xA1A1AA)
    static let outline = adaptive(light: 0xC8C8C3, dark: 0x4A4A52)
    static let outlineVariant = adaptive(light: 0xE3E3DE, dark: 0x2C2C31)

    static let primary = adaptive(light: 0xB34F22, dark: 0xE88D5A)
    static let primaryContainer = adaptive(light: 0xFBE8DF, dark: 0x472414)
    static let secondary = adaptive(light: 0x2B6E6B, dark: 0x6EC4BF)
    static let secondaryContainer = adaptive(light: 0xDCEFED, dark: 0x183836)
    static let tertiary = adaptive(light: 0x9E6B15, dark: 0xEAB95A)
    static let tertiaryContainer = adaptive(light: 0xF7EBD3, dark: 0x42300E)
    static let error = adaptive(light: 0xC93636, dark: 0xF27474)
    static let errorContainer = adaptive(light: 0xFDE4E4, dark: 0x4F1C1C)
    static let ok = adaptive(light: 0x177549, dark: 0x4CD68A)
    static let warn = adaptive(light: 0x925E12, dark: 0xEAB95A)
    static let shutterRed = adaptive(light: 0xD93838, dark: 0xFF5252)
}

struct NxCardModifier: ViewModifier {
    var cornerRadius: CGFloat = 14

    func body(content: Content) -> some View {
        content
            .padding(14)
            .background(NxTheme.surface)
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .stroke(NxTheme.outlineVariant, lineWidth: 1)
            )
    }
}

extension View {
    func nxCard(cornerRadius: CGFloat = 14) -> some View {
        modifier(NxCardModifier(cornerRadius: cornerRadius))
    }
}
