import SwiftUI
import UIKit

/// Palette contract and update checks: docs/design-system.md (repository root).
/// Surfaces are the system's grouped backgrounds (Decided, Max, 2026-12-12), so iOS keeps its own
/// appearance, Increase Contrast and Liquid Glass compositing. Native controls keep their system colors;
/// only app-owned roles below are explicit. Media viewers, QR codes, tag hues and the playback bar keep their own colors.
enum FerryTheme {
    static let accent = Color("AccentColor")
    static let canvasUIColor = UIColor.systemGroupedBackground
    static let secondaryUIColor = adaptive(0x535B67, 0xB8BDC7, increasedLight: 0x394455, increasedDark: 0xE0E7F1)
    static let canvas = Color(uiColor: canvasUIColor)
    static let panel = Color(uiColor: .secondarySystemGroupedBackground)
    static let inset = Color(uiColor: .tertiarySystemGroupedBackground)
    static let input = panel
    static let outgoing = color(0xE9EDF5, 0x292E39)
    static let selected = color(0xCDD7E8, 0x363B49)
    static let divider = color(0xDFE1E5, 0x36383D)
    static let outline = color(0x7B8089, 0x7B7F89, increasedLight: 0x4B5B70, increasedDark: 0xB8C7DB)
    static let primaryText = color(0x22252B, 0xF1F2F4)
    /// Only filled cyan actions use this pair. Other buttons keep their native label rendering.
    static let onAccent = color(0xFFFFFF, 0x043544)
    static let secondaryText = Color(uiColor: secondaryUIColor)
    static let errorText = color(0xB42318, 0xFFB4AB)
    static let warningText = color(0x805000, 0xFFD083)
    /// Behind a note over a photo, the same in either appearance: solid, so it holds over any image.
    static let viewerNote = Color(red: 62 / 255, green: 63 / 255, blue: 68 / 255)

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
    /// keep the system's scroll-edge glass.
    func ferryScreen() -> some View {
        background(FerryTheme.canvas.ignoresSafeArea())
    }

    /// Text grows to about twice its default size, as on Android. Past that a phone row holds a word or two.
    func ferryTextLimit() -> some View {
        background(TextLimit())
    }

    /// Apply inside a Form/List, so the native rows and section structure remain in charge of layout.
    func ferryRows() -> some View {
        listRowBackground(FerryTheme.panel).listRowSeparatorTint(FerryTheme.divider)
    }

    /// Filled primary actions carry the accent and a readable label; each call site keeps its native
    /// size and state. The tint is local so switches and menu-picker values keep their system colors.
    func ferryProminentAction() -> some View {
        buttonStyle(.glassProminent).tint(FerryTheme.accent).foregroundStyle(FerryTheme.onAccent)
    }

    /// Standalone editors need their own field surface and essential boundary.
    func ferryInput() -> some View {
        background(FerryTheme.input, in: .rect(cornerRadius: 12))
            .overlay {
                RoundedRectangle(cornerRadius: 12).strokeBorder(FerryTheme.outline, lineWidth: 1)
                    .allowsHitTesting(false)
            }
    }
}

/// A wide window keeps rows as wide as the timeline, a fold keeps them after it; otherwise the system's margins.
private nonisolated struct FormMargins: Equatable {
    var leading: CGFloat?
    var trailing: CGFloat?

    init() {}
    init(_ view: GeometryProxy) {
        let fold = view.foldInsets.leading, spare = (view.size.width - 760) / 2
        if fold > 0 { leading = fold } else if spare > 20 { leading = spare; trailing = spare }
    }
}

/// Set on the window: system menus are drawn there and ignore a view's `dynamicTypeSize`.
private struct TextLimit: UIViewRepresentable {
    final class Probe: UIView {
        override init(frame: CGRect) {
            super.init(frame: frame)
            NotificationCenter.default.addObserver(self, selector: #selector(apply), name: UIContentSizeCategory.didChangeNotification, object: nil)
        }

        required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            apply()
        }

        @objc private func apply() {
            guard let window else { return }
            // The screen still reports the size chosen in iOS Settings.
            let system = window.screen.traitCollection.preferredContentSizeCategory, limit = UIContentSizeCategory.accessibilityLarge
            window.traitOverrides.preferredContentSizeCategory = system > limit ? limit : system
        }
    }

    func makeUIView(context: Context) -> Probe { Probe() }
    func updateUIView(_ view: Probe, context: Context) {}
}

/// Native Forms retain their section headers, row sizing, pickers and accessibility behavior.
struct FerryForm<Content: View>: View {
    @ViewBuilder var content: () -> Content
    @State private var margins = FormMargins()

    var body: some View {
        Form { content().ferryRows() }
            .contentMargins(.leading, margins.leading, for: .scrollContent)
            .contentMargins(.trailing, margins.trailing, for: .scrollContent)
            .onGeometryChange(for: FormMargins.self) { FormMargins($0) } action: { margins = $0 }
            .scrollContentBackground(.hidden)
            .ferryScreen()
    }
}

/// Navigation uses the same row treatment as Forms.
struct FerryNavigationList<Content: View>: View {
    @ViewBuilder var content: () -> Content

    var body: some View {
        List { content().ferryRows() }
            .scrollContentBackground(.hidden)
            .ferryScreen()
    }
}
