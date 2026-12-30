import SwiftUI
import UIKit

/// A foreground share sheet. The containing app need not be running.
final class ShareViewController: UIViewController {
    private var model: ShareModel?
    private var finished = false

    override func viewDidLoad() {
        super.viewDidLoad()
        guard let context = extensionContext else { return }
        let items = context.inputItems.compactMap { $0 as? NSExtensionItem }
        var providers = items.flatMap { $0.attachments ?? [] }
        if providers.isEmpty, items.count == 1, let text = items.first?.attributedContentText?.string {
            providers = [NSItemProvider(object: text as NSString)]
        }
        let model = ShareModel(providers: providers) { [weak self] sent in self?.finish(sent) }
        self.model = model
        let host = UIHostingController(rootView: ShareView(model: model).ferryTextLimit())
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        let events = NotificationCenter.default
        events.addObserver(self, selector: #selector(resign), name: .NSExtensionHostWillResignActive, object: context)
        events.addObserver(self, selector: #selector(resume), name: .NSExtensionHostDidBecomeActive, object: context)
        events.addObserver(self, selector: #selector(background), name: .NSExtensionHostDidEnterBackground, object: context)
        model.start()
    }

    @objc private func resign() {
        view.isHidden = true
        model?.interrupt()
    }

    @objc private func resume() {
        guard !finished else { return }
        view.isHidden = false
    }

    @objc private func background() { finish(false) }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        finish(false)
    }

    private func finish(_ sent: Bool) {
        guard !finished else { return }
        finished = true
        NotificationCenter.default.removeObserver(self)
        model?.stop()
        if sent {
            extensionContext?.completeRequest(returningItems: nil)
        } else {
            extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
        }
    }
}

private struct ShareView: View {
    @Bindable var model: ShareModel
    @State private var password = ""

    private func unlock() {
        guard !password.isEmpty else { return }
        model.prepare(password: password)
        password = ""
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let error = model.error {
                    Section { Text(verbatim: error).foregroundStyle(FerryTheme.errorText) }
                }
                if model.needsPassword {
                    Section("Unlock FerryDrop") {
                        SecureField("Local password", text: $password).onSubmit(unlock)
                        Button("Unlock", action: unlock).disabled(password.isEmpty || model.busy)
                    }
                } else if let queue = model.queue {
                    Section {
                        if model.timelines.count == 1, let only = model.timelines.first {
                            LabeledContent("Timeline", value: only.name)
                        } else {
                            Picker("Timeline", selection: $model.selection) {
                                Text("Choose a timeline").tag(String?.none)
                                ForEach(model.timelines) { item in
                                    Text(verbatim: item.name).tag(Optional(item.id))
                                }
                            }
                            .pickerStyle(.menu)
                            .disabled(model.busy || model.attempted)
                        }
                        if let expiry = model.connection?.expiresIn {
                            LabeledContent("Expires after", value: MessageExpiry.label(expiry))
                        }
                    } header: {
                        Text(verbatim: model.connection?.origin ?? "").textCase(nil)
                    }
                    if let progress = model.progress {
                        ProgressView(value: progress.fraction) { Text(verbatim: progress.label) }
                    } else if model.busy {
                        ProgressView("Sending…")
                    }
                    if queue.confirmed > 0 {
                        Text("Sent: \(queue.confirmed)")
                    }
                    if queue.expiryIgnored {
                        Text(verbatim: MessageExpiry.ignored).foregroundStyle(FerryTheme.warningText)
                    }
                    if queue.downgraded > 0 {
                        Text("Photos sent as files: \(queue.downgraded). To keep larger photos as images, change Maximum image size in Settings → Timeline & sending.")
                    }
                    if let text = queue.text {
                        Section("Message") { Text(verbatim: text) }
                    } else if !queue.files.isEmpty {
                        Section(queue.expiryIgnored ? "Not sent" : "Files") {
                            ForEach(queue.files) { file in
                                LabeledContent(file.name, value: FileLimitFormat.formatLimit(file.size))
                            }
                        }
                    }
                } else if model.busy {
                    ProgressView("Preparing…")
                } else {
                    Button("Retry") { model.start() }
                }
            }
            .overlay {
                if model.sent, let name = model.destination?.name {
                    ContentUnavailableView {
                        Label("Sent to \(name)", systemImage: "checkmark.circle.fill").foregroundStyle(.primary, .green)
                    }
                    .background(FerryTheme.canvas)
                    .onAppear { AccessibilityNotification.Announcement("Sent to \(name)").post() }
                }
            }
            .navigationTitle("FerryDrop")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if !model.sent {
                    if let queue = model.queue, queue.finished {
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Done") { model.finish(queue.isEmpty) }
                        }
                    } else {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") {
                                if model.busy && model.attempted { model.interrupt() }
                                else { model.finish(false) }
                            }
                        }
                        if !model.busy, model.queue != nil {
                            ToolbarItem(placement: .confirmationAction) {
                                Button(model.attempted ? "Retry" : "Send") { model.send() }.disabled(model.selection == nil)
                            }
                        }
                    }
                }
            }
        }
    }
}
