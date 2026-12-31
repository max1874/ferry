import SwiftUI

struct RootView: View {
    @Bindable var model: AppModel
    var prefs = LocalPreferences()
    @Environment(\.timeZone) private var systemTimeZone

    var body: some View {
        ZStack {
            FerryTheme.canvas.ignoresSafeArea()
            if model.localLock.locked { UnlockView(model: model) }
            else if model.phase == .setup || model.phase == .connecting {
                NavigationStack {
                    AccessView(model: model)
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) {
                                NavigationLink { SettingsView(model: model) } label: { Label("Settings", systemImage: "gearshape") }
                                    .disabled(model.phase == .connecting)
                            }
                        }
                }
            }
            else { TimelineView(model: model).id(model.sessionID) }
        }
        .background { SwitcherShield(enabled: model.localLock.enabled).frame(width: 0, height: 0) }
        .playbackBar(model.playback)
        .preferredColorScheme(prefs.theme.scheme)
        .onChange(of: model.localLock.locked) { _, locked in
            if !locked { Task { await model.resumeAfterUnlock() } }
        }
        .fullScreenCover(isPresented: Binding(get: { model.changingServer }, set: { if !$0 { model.cancelServerChange() } })) {
            ChangeServerView(model: model)
        }
        .modifier(ShareOutcomeAlert(model: model))
        .task { await model.start() }
        .environment(\.timeZone, TimeDisplay.effective(custom: prefs.customTimeZone,
                                                      device: prefs.deviceTimeZone, system: systemTimeZone))
    }
}

/// What became of shares after their sheet closed. Only a failure or something worth knowing appears.
private struct ShareOutcomeAlert: ViewModifier {
    let model: AppModel

    private var failed: [OutboxItem] { model.shareOutcomes.filter(\.failed) }
    private var title: String {
        let refused = model.shareOutcomes.count { if case .refused = $0.outcome { true } else { false } }
        return switch (failed.count, refused) {
        case (0, 0): "Your share was sent"
        case (0, 1): "Your share wasn’t sent"
        case (1, 0): "“\(failed[0].name)” wasn’t sent to \(failed[0].timelineName)"
        default: "\(failed.count + refused) shared items weren’t sent"
        }
    }
    private var message: String {
        var seen: Set<String> = []
        return model.shareOutcomes.compactMap { item in
            switch item.outcome {
            case .failed(let text), .notice(let text), .refused(let text): seen.insert(text).inserted ? text : nil
            case nil: nil
            }
        }.joined(separator: "\n")
    }

    func body(content: Content) -> some View {
        content.alert(title, isPresented: Binding(get: { !model.shareOutcomes.isEmpty && !model.localLock.locked }, set: { _ in })) {
            if failed.isEmpty {
                Button("OK") { model.removeShares() }
            } else {
                Button("Try Again") { model.retryShares() }
                Button("Don’t Send", role: .destructive) { model.removeShares() }
                Button("Not Now", role: .cancel) { model.postponeShares() }
            }
        } message: { Text(verbatim: message) }
    }
}

private struct AccessView: View {
    @Bindable var model: AppModel
    var replacingServer = false
    @FocusState private var focused: Field?
    @State private var confirmingChange = false
    @State private var pendingChange: UUID?
    private enum Field { case server, name, password }
    private var address: Binding<String> { replacingServer ? $model.newServerAddress : $model.serverAddress }
    private var deviceName: Binding<String> { replacingServer ? $model.newDeviceName : $model.deviceName }
    private var password: Binding<String> { replacingServer ? $model.newAccessPassword : $model.accessPassword }
    private var connecting: Bool { replacingServer ? model.serverChangeConnecting : model.phase == .connecting }
    private var error: String? { replacingServer ? model.serverChangeError : model.statusMessage }

    var body: some View {
        ScrollView {
            VStack(spacing: 28) {
                Spacer(minLength: 48)
                Image(systemName: "arrow.left.arrow.right.circle.fill")
                    .font(.system(size: 66, weight: .semibold)).foregroundStyle(.cyan.gradient)
                    .accessibilityHidden(true)
                VStack(spacing: 8) {
                    Text("FerryDrop").font(.largeTitle.bold())
                    Text("Your clipboard and files, across your own devices.")
                        .multilineTextAlignment(.center).foregroundStyle(FerryTheme.secondaryText)
                }
                GlassEffectContainer(spacing: 16) {
                    VStack(spacing: 16) {
                        TextField("Server address", text: address)
                            .textContentType(.URL).keyboardType(.URL).textInputAutocapitalization(.never)
                            .autocorrectionDisabled().focused($focused, equals: .server)
                            .accessibilityIdentifier(replacingServer ? "change-server-address" : "server-address")
                            .disabled(replacingServer && connecting)
                        TextField("Device name", text: deviceName)
                            .focused($focused, equals: .name).accessibilityIdentifier("device-name")
                            .disabled(replacingServer && connecting)
                        SecureField("Password (if enabled)", text: password)
                            .textContentType(.password)
                            .focused($focused, equals: .password).accessibilityIdentifier("access-password")
                            .disabled(replacingServer && connecting)
                        if let message = error {
                            Text(message).font(.footnote).foregroundStyle(FerryTheme.errorText).frame(maxWidth: .infinity, alignment: .leading)
                                .accessibilityIdentifier("access-error")
                        }
                        Button(action: connect) {
                            HStack { if connecting { ProgressView() }; Text("Connect").frame(maxWidth: .infinity) }
                        }
                        .ferryProminentAction().controlSize(.large)
                        .disabled(connecting)
                        .accessibilityIdentifier("connect-device")
                    }
                    .padding(22).glassEffect(.regular, in: .rect(cornerRadius: 28))
                }
            }
            .frame(maxWidth: 560)
            .padding(.horizontal, 24)
            .frame(maxWidth: .infinity)
            .clearOfFold(.leading)
        }
        .ferryScreen()
        .alert("Change server?", isPresented: $confirmingChange) {
            Button("Change", role: .destructive, action: confirmChange)
            Button("Cancel", role: .cancel) { pendingChange = nil }
        } message: { Text("This clears your current text draft, saved drafts from all timelines in this connection, and queued files. An upload already sent might still arrive.") }
    }

    private func connect() {
        focused = nil
        guard replacingServer else { Task { await model.connect() }; return }
        pendingChange = model.serverChangeID
        if model.requiresServerChangeConfirmation() {
            confirmingChange = true
        } else { confirmChange() }
    }

    private func confirmChange() {
        guard let request = pendingChange else { return }
        pendingChange = nil
        Task { await model.confirmServerChange(expected: request) }
    }
}

private struct ChangeServerView: View {
    @Bindable var model: AppModel
    var body: some View {
        NavigationStack {
            AccessView(model: model, replacingServer: true)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel") { model.cancelServerChange() }.accessibilityIdentifier("cancel-change-server")
                    }
                }
                .ferryScreen()
        }
    }
}
