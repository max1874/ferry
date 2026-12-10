import SwiftUI
import UIKit

/// A SwiftUI overlay alone sits *under* presented sheets. Cover the scene's
/// app window synchronously for the switcher, without presenting a controller,
/// stealing key-window status, or treating a transient picker as an app exit.
struct SwitcherShield: UIViewRepresentable {
    let enabled: Bool
    func makeUIView(context: Context) -> Anchor { Anchor() }
    func updateUIView(_ view: Anchor, context: Context) { view.enabled = enabled; view.sync() }

    final class Anchor: UIView {
        var enabled = false
        private let cover = UIView()

        override func didMoveToWindow() {
            super.didMoveToWindow()
            cover.removeFromSuperview()
            let center = NotificationCenter.default
            center.removeObserver(self)
            guard let scene = window?.windowScene else { return }
            center.addObserver(self, selector: #selector(willDeactivate(_:)), name: UIScene.willDeactivateNotification, object: scene)
            center.addObserver(self, selector: #selector(didBackground(_:)), name: UIScene.didEnterBackgroundNotification, object: scene)
            center.addObserver(self, selector: #selector(didActivate(_:)), name: UIScene.didActivateNotification, object: scene)
            sync()
        }

        func sync() {
            guard enabled, let scene = window?.windowScene else { active(); return }
            switch scene.activationState {
            case .foregroundActive: active()
            case .foregroundInactive: inactive()
            default: backgrounded()
            }
        }

        @objc private func willDeactivate(_ note: Notification) { inactive() }
        @objc private func didBackground(_ note: Notification) { backgrounded() }
        @objc private func didActivate(_ note: Notification) { active() }
        private func inactive() { shield(allowPicker: true) }
        private func backgrounded() { shield(allowPicker: false) }
        private func active() { cover.removeFromSuperview() }

        private func shield(allowPicker: Bool) {
            guard enabled, let window else { return }
            cover.backgroundColor = FerryTheme.canvasUIColor
            cover.isUserInteractionEnabled = false
            cover.frame = window.bounds
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            // A system document picker may temporarily make the scene inactive.
            // Shield what's beneath it rather than obscuring the picker itself.
            if allowPicker, let picker = findPicker(window.rootViewController) {
                var layer: UIView? = picker.viewIfLoaded
                while let current = layer, current.superview !== window { layer = current.superview }
                if let layer { window.insertSubview(cover, belowSubview: layer); return }
            }
            window.addSubview(cover)
        }

        private func findPicker(_ controller: UIViewController?) -> UIDocumentPickerViewController? {
            guard let controller else { return nil }
            if let picker = controller as? UIDocumentPickerViewController { return picker }
            if let picker = findPicker(controller.presentedViewController) { return picker }
            for child in controller.children { if let picker = findPicker(child) { return picker } }
            return nil
        }
    }
}
