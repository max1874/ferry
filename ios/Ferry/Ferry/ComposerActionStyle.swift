import SwiftUI

/// The action at the trailing end of the composer's field: a bare glyph, or Send's filled circle. Its whole
/// 48 × 48 pt slot takes the tap.
struct ComposerActionStyle: ButtonStyle {
    var filled = false
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        label(configuration)
            .frame(width: 48, height: 48)
            .contentShape(.rect)
            .opacity(!isEnabled ? 0.4 : configuration.isPressed ? 0.6 : 1)
    }

    @ViewBuilder private func label(_ configuration: Configuration) -> some View {
        if filled {
            configuration.label.font(.system(size: 17, weight: .bold)).foregroundStyle(Color(uiColor: .systemBackground))
                .frame(width: 36, height: 36).background(Color(uiColor: .label), in: .circle)
        } else {
            configuration.label.font(.system(size: 20))
        }
    }
}
