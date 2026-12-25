import SwiftUI

/// The action at the trailing end of the composer's field: a bare glyph, or Send's filled capsule. Its whole
/// 52 × 44 pt slot takes the tap.
struct ComposerActionStyle: ButtonStyle {
    var filled = false
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        label(configuration)
            .frame(width: 52, height: 44)
            .contentShape(.rect)
            .opacity(!isEnabled ? 0.4 : configuration.isPressed ? 0.6 : 1)
    }

    @ViewBuilder private func label(_ configuration: Configuration) -> some View {
        if filled {
            configuration.label.font(.system(size: 17, weight: .bold)).foregroundStyle(FerryTheme.onAccent)
                .frame(width: 40, height: 32).background(FerryTheme.accent, in: .capsule)
        } else {
            configuration.label.font(.system(size: 20))
        }
    }
}
