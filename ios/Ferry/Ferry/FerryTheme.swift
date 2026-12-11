import SwiftUI
import UIKit

/// Palette contract and update checks: docs/design-system.md (repository root).
/// App-owned surfaces share a neutral hierarchy in either appearance. Native controls and Liquid Glass
/// keep their system rendering; media viewers, QR codes, tag hues and the playback bar keep their own colors.
enum FerryTheme {
    static let accent = Color("AccentColor")
    static let canvasUIColor = adaptive(0xF4F5F7, 0x20242B)
    static let secondaryUIColor = adaptive(0x556173, 0xBEC9D8, increasedLight: 0x394455, increasedDark: 0xE0E7F1)
    static let canvas = Color(uiColor: canvasUIColor)
    static let navigation = color(0xE9EDF2, 0x181C22)
    static let panel = color(0xFFFFFF, 0x2B313B)
    static let inset = color(0xF8FAFC, 0x252B34)
    static let input = color(0xFFFFFF, 0x181E26)
    static let outgoing = color(0xE5EEF8, 0x293E55)
    static let selected = color(0xDEEAF8, 0x284867)
    static let divider = color(0xC8D0DB, 0x566274)
    static let outline = color(0x758297, 0x8696AE, increasedLight: 0x4B5B70, increasedDark: 0xB8C7DB)
    static let primaryText = color(0x202733, 0xF2F5F9)
    /// Only filled cyan actions use this pair. Other buttons keep their native label rendering.
    static let onAccent = color(0xFFFFFF, 0x043544)
    static let secondaryText = Color(uiColor: secondaryUIColor)
    static let errorText = color(0xB42318, 0xFFB4AB)
    static let warningText = color(0x805000, 0xFFD083)

    private static func color(_ light: UInt32, _ dark: UInt32,
                              increasedLight: UInt32? = nil, increasedDark: UInt32? = nil) -> Color {
        Color(uiColor: adaptive(light, dark, increasedLight: increasedLight, increasedDark: increasedDark))
    }

    private static func adaptive(_ light: UInt32, _ dark: UInt32,
                                 increasedLight: UInt32? = nil, increasedDark: UInt32? = nil) -> UIColor {
        func rgb(_ hex: UInt32) -> UIColor {
            UIColor(red: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255,
                    blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
        }
        let lightColor = rgb(light), darkColor = rgb(dark)
        let highLight = rgb(increasedLight ?? light), highDark = rgb(increasedDark ?? dark)
        return UIColor { traits in
            if traits.accessibilityContrast == .high {
                return traits.userInterfaceStyle == .dark ? highDark : highLight
            }
            return traits.userInterfaceStyle == .dark ? darkColor : lightColor
        }
    }
}

extension View {
    /// A local container background, never a process-wide UIKit appearance override. Navigation bars
    /// retain the system's automatic visibility and glass controls.
    func ferryScreen(_ background: Color = FerryTheme.canvas) -> some View {
        self.background(background.ignoresSafeArea())
            .toolbarBackground(FerryTheme.navigation, for: .navigationBar)
    }

    /// Apply inside a Form/List, so the native rows and section structure remain in charge of layout.
    func ferryRows() -> some View {
        listRowBackground(FerryTheme.panel).listRowSeparatorTint(FerryTheme.divider)
    }

    /// Filled primary actions share a readable label; each call site keeps its native size and state.
    func ferryProminentAction() -> some View {
        buttonStyle(.glassProminent).foregroundStyle(FerryTheme.onAccent)
    }

    func ferryInput() -> some View {
        background(FerryTheme.input, in: .rect(cornerRadius: 12))
            .overlay {
                RoundedRectangle(cornerRadius: 12).strokeBorder(FerryTheme.outline, lineWidth: 1)
                    .allowsHitTesting(false)
            }
    }
}

/// Native Forms retain their section headers, row sizing, pickers and accessibility behavior.
struct FerryForm<Content: View>: View {
    @ViewBuilder var content: () -> Content

    var body: some View {
        Form { content().ferryRows() }
            .scrollContentBackground(.hidden)
            .ferryScreen()
    }
}

/// Navigation uses the same row treatment against a quieter chrome surface.
struct FerryNavigationList<Content: View>: View {
    @ViewBuilder var content: () -> Content

    var body: some View {
        List { content().ferryRows() }
            .scrollContentBackground(.hidden)
            .ferryScreen(FerryTheme.navigation)
    }
}
