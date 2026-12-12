import SwiftUI
import UIKit
import XCTest
@testable import Ferry

/// Checks the actual adaptive colors and bundled accent. Native glass compositing and row propagation
/// still need simulator screenshots; these ratios only cover the opaque app-owned surfaces.
@MainActor final class FerryThemeTests: XCTestCase {
    func testTextAndControlOutlinesRemainReadableInBothAppearances() throws {
        for style in [UIUserInterfaceStyle.light, .dark] {
            for contrast in [UIAccessibilityContrast.normal, .high] {
                let traits = UITraitCollection(traitsFrom: [
                    UITraitCollection(userInterfaceStyle: style),
                    UITraitCollection(accessibilityContrast: contrast)
                ])
                let backgrounds = [FerryTheme.canvas, FerryTheme.panel, FerryTheme.inset, FerryTheme.input, FerryTheme.outgoing, FerryTheme.selected]
                for background in backgrounds {
                    for text in [FerryTheme.primaryText, FerryTheme.secondaryText, FerryTheme.errorText, FerryTheme.warningText] {
                        XCTAssertGreaterThanOrEqual(try ratio(UIColor(text), UIColor(background), traits), 4.5)
                    }
                }
                for background in [FerryTheme.input, FerryTheme.canvas, FerryTheme.inset] {
                    XCTAssertGreaterThanOrEqual(try ratio(UIColor(FerryTheme.outline), UIColor(background), traits), 3)
                }
                // Decorative edges must not compete with essential field boundaries. A selected
                // navigation row also needs a clearer fill than those understated separators.
                for background in [FerryTheme.canvas, FerryTheme.panel, FerryTheme.inset, FerryTheme.outgoing] {
                    XCTAssertLessThan(try ratio(UIColor(FerryTheme.divider), UIColor(background), traits),
                                      try ratio(UIColor(FerryTheme.outline), UIColor(background), traits))
                }
                XCTAssertGreaterThan(try ratio(UIColor(FerryTheme.selected), UIColor(FerryTheme.panel), traits),
                                     try ratio(UIColor(FerryTheme.divider), UIColor(FerryTheme.panel), traits))
                let accent = UIColor(FerryTheme.accent)
                XCTAssertGreaterThanOrEqual(try ratio(accent, UIColor(FerryTheme.selected), traits), 3,
                                           "The navigation checkmark stays distinguishable on the selected row.")
                XCTAssertGreaterThanOrEqual(try ratio(UIColor(FerryTheme.onAccent), accent, traits), 4.5)
                XCTAssertGreaterThanOrEqual(try ratio(accent, UIColor(FerryTheme.canvas), traits), 4.5)
            }
        }
    }

    func testIncreaseContrastStrengthensSecondaryTextAndControlOutlines() throws {
        for style in [UIUserInterfaceStyle.light, .dark] {
            let normal = UITraitCollection(traitsFrom: [
                UITraitCollection(userInterfaceStyle: style), UITraitCollection(accessibilityContrast: .normal)
            ])
            let increased = UITraitCollection(traitsFrom: [
                UITraitCollection(userInterfaceStyle: style), UITraitCollection(accessibilityContrast: .high)
            ])
            for foreground in [FerryTheme.secondaryText, FerryTheme.outline] {
                let plain = try ratio(UIColor(foreground), UIColor(FerryTheme.canvas), normal)
                let stronger = try ratio(UIColor(foreground), UIColor(FerryTheme.canvas), increased)
                XCTAssertGreaterThan(stronger, plain)
            }
        }
    }

    private func ratio(_ foreground: UIColor, _ background: UIColor, _ traits: UITraitCollection) throws -> Double {
        let first = try luminance(foreground, traits), second = try luminance(background, traits)
        return (max(first, second) + 0.05) / (min(first, second) + 0.05)
    }

    private func luminance(_ color: UIColor, _ traits: UITraitCollection) throws -> Double {
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0, alpha: CGFloat = 0
        XCTAssertTrue(color.resolvedColor(with: traits).getRed(&red, green: &green, blue: &blue, alpha: &alpha))
        XCTAssertEqual(alpha, 1, accuracy: 0.001, "These ratios apply only to opaque surfaces.")
        func linear(_ channel: CGFloat) -> Double {
            let value = Double(channel)
            return value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linear(red) + 0.7152 * linear(green) + 0.0722 * linear(blue)
    }
}
