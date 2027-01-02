import Observation
import SwiftUI
import UIKit

/// Floating share confirmation with no sheet chrome and no extra button. Clears iOS's hosting card across every
/// lifecycle hook so only a gentle scrim and centered Liquid Glass capsule appear over the source app, confirms
/// everyday LAN shares on screen, and hands slower or offline transfers to `ShareOutbox` automatically.
final class ShareViewController: UIViewController {
    private let state = ShareCapsuleState()
    private var work: Task<Void, Never>?
    private var handedOver = false
    private var finished = false
    private var appeared: AsyncStream<Void>.Continuation?
    private var onScreen: Task<Void, Never>?

    override func viewDidLoad() {
        super.viewDidLoad()
        isModalInPresentation = true
        view.backgroundColor = .clear
        view.isOpaque = false
        let (stream, continuation) = AsyncStream.makeStream(of: Void.self)
        appeared = continuation
        onScreen = Task { for await _ in stream {} }

        let host = UIHostingController(rootView: ShareCapsuleView(state: state) { [weak self] in
            self?.dismissIfFinished()
        })
        host.view.backgroundColor = .clear
        host.view.isOpaque = false
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)

        let events = NotificationCenter.default
        events.addObserver(self, selector: #selector(background), name: .NSExtensionHostDidEnterBackground, object: extensionContext)

        let providers = Self.providers(from: extensionContext)
        work = Task { [weak self] in
            guard let self else { return }
            let outcome = await ShareIntake().run(providers) { [weak self] in
                Task { @MainActor [weak self] in self?.handedOver = true }
            }
            guard !self.finished, !Task.isCancelled else { return }
            self.state.progress = outcome
            await self.onScreen?.value
            let hold: Duration = switch outcome {
            case .sent: .milliseconds(650)
            case .continuing: .milliseconds(850)
            case .failed: .milliseconds(1800)
            case .sending: .zero
            }
            try? await Task.sleep(for: hold)
            self.finish()
        }
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        clearHostChrome()
    }

    override func viewIsAppearing(_ animated: Bool) {
        super.viewIsAppearing(animated)
        clearHostChrome()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        clearHostChrome()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        clearHostChrome()
        appeared?.finish()
        appeared = nil
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        clearHostChrome()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        appeared?.finish()
        appeared = nil
    }

    /// iOS/iPadOS wraps a share extension inside modal sheet/drop-shadow containers whose opaque card and
    /// visual-effect backdrop flash white during presentation and dismissal. Strip chrome from every ancestor
    /// and non-descendant sibling backdrop while leaving our own SwiftUI capsule subtree untouched.
    private func clearHostChrome() {
        view.backgroundColor = .clear
        view.isOpaque = false
        view.layer.backgroundColor = nil
        presentationController?.containerView?.backgroundColor = .clear

        var ancestor = view.superview
        while let current = ancestor {
            current.backgroundColor = .clear
            current.isOpaque = false
            current.layer.backgroundColor = nil
            current.layer.shadowOpacity = 0
            for sibling in current.subviews where sibling !== view && !view.isDescendant(of: sibling) && !sibling.isDescendant(of: view) {
                if sibling is UIVisualEffectView || (sibling.backgroundColor != nil && sibling.backgroundColor != .clear) {
                    sibling.isHidden = true
                    sibling.alpha = 0
                }
            }
            ancestor = current.superview
        }

        if let window = view.window {
            window.backgroundColor = .clear
            window.isOpaque = false
        }
    }

    @objc private func background() {
        guard !finished else { return }
        if handedOver {
            finish()
            return
        }
        // Let `ShareIntake.run` finish recording the refusal and notification before closing the extension.
        appeared?.finish()
        appeared = nil
        work?.cancel()
        Task { [weak self] in
            await self?.work?.value
            self?.finish()
        }
    }

    private func dismissIfFinished() {
        guard state.progress.isFinished else { return }
        finish()
    }

    private func finish() {
        guard !finished else { return }
        finished = true
        appeared?.finish()
        appeared = nil
        NotificationCenter.default.removeObserver(self)
        work?.cancel()
        clearHostChrome()
        // Always complete rather than cancel: iOS follows a cancelled share with a lingering empty sheet.
        extensionContext?.completeRequest(returningItems: nil)
    }

    private static func providers(from context: NSExtensionContext?) -> [NSItemProvider] {
        let items = context?.inputItems.compactMap { $0 as? NSExtensionItem } ?? []
        var providers = items.flatMap { $0.attachments ?? [] }
        if providers.isEmpty, items.count == 1, let text = items.first?.attributedContentText?.string {
            providers = [NSItemProvider(object: text as NSString)]
        }
        return providers
    }
}

@MainActor @Observable
private final class ShareCapsuleState {
    var progress: ShareProgress = .sending
}

private struct ShareCapsuleView: View {
    @Environment(\.colorScheme) private var colorScheme
    let state: ShareCapsuleState
    let dismiss: () -> Void

    var body: some View {
        ZStack(alignment: .center) {
            Group {
                if UIDevice.current.userInterfaceIdiom == .phone {
                    Color.black.opacity(colorScheme == .dark ? 0.36 : 0.16)
                } else {
                    Color.clear
                }
            }
            .ignoresSafeArea()
            .contentShape(Rectangle())
            .onTapGesture(perform: dismiss)
            HStack(spacing: 10) {
                switch state.progress {
                case .sending:
                    ProgressView()
                case .sent:
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(Color("AccentColor"))
                case .continuing:
                    Image(systemName: "arrow.up.circle.fill")
                        .foregroundStyle(Color("AccentColor"))
                case .failed:
                    Image(systemName: "exclamationmark.circle.fill")
                        .foregroundStyle(Color(uiColor: .systemRed))
                }
                Text(state.progress.text)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)
            }
            .transaction { $0.animation = nil }
            .font(.headline)
            .padding(.horizontal, 22)
            .padding(.vertical, 14)
            .frame(minHeight: 54)
            .glassEffect(.regular, in: .capsule)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("share-confirmation")
            .padding(.horizontal, 24)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .dynamicTypeSize(...DynamicTypeSize.accessibility2)
        .sensoryFeedback(trigger: state.progress) { _, now in
            switch now {
            case .sent, .continuing: .success
            case .failed: .error
            case .sending: nil
            }
        }
        .onChange(of: state.progress) { _, now in
            AccessibilityNotification.Announcement(now.text).post()
        }
    }
}
