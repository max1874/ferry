import SwiftUI

struct RootView: View {
    @Bindable var model: AppModel
    var prefs = LocalPreferences()

    var body: some View {
        ZStack {
            if model.localLock.locked { UnlockView(model: model) }
            else if model.changingServer || model.phase == .setup || model.phase == .connecting {
                NavigationStack {
                    AccessView(model: model)
                        .settingsDestination(model: model)
                        .toolbar {
                            if model.changingServer {
                                ToolbarItem(placement: .cancellationAction) {
                                    Button("Cancel") { Task { await model.cancelServerChange() } }
                                        .accessibilityIdentifier("cancel-change-server")
                                }
                            } else {
                                // Over a session, Settings stays in the chat's menu; only first setup links it here.
                                ToolbarItem(placement: .topBarTrailing) { SettingsLink() }
                            }
                        }
                }
            } else { TimelineView(model: model) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // Above every screen and its top bar, so playback outlives moving between them.
        .playbackBar(model.playback)
        .background {
            LinearGradient(colors: [Color(.systemBackground), Color.accentColor.opacity(0.08)],
                           startPoint: .top, endPoint: .bottomTrailing).ignoresSafeArea()
        }
        .background { SwitcherShield(enabled: model.localLock.enabled) }
        .preferredColorScheme(prefs.theme.scheme)
        // Turned off in Settings, where no row shows it: end the playback only the bar was carrying.
        .onChange(of: prefs.playBar) { _, on in
            if !on, let owner = model.playback.owner, !owner.local, owner.row == nil { model.playback.stop() }
        }
    }
}

enum SettingsRoute: Hashable { case settings }

extension View {
    func settingsDestination(model: AppModel) -> some View {
        navigationDestination(for: SettingsRoute.self) { _ in SettingsView(model: model) }
    }
}

struct SettingsLink: View {
    var body: some View {
        NavigationLink(value: SettingsRoute.settings) { Label("Settings", systemImage: "gearshape") }
    }
}

private struct AccessView: View {
    @Bindable var model: AppModel
    @FocusState private var focused: Field?
    @State private var confirmingChange = false
    private enum Field { case server, name, password }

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
                        .multilineTextAlignment(.center).foregroundStyle(.secondary)
                }
                GlassEffectContainer(spacing: 16) {
                    VStack(spacing: 16) {
                        TextField("Server address", text: $model.serverAddress)
                            .textContentType(.URL).keyboardType(.URL).textInputAutocapitalization(.never)
                            .autocorrectionDisabled().focused($focused, equals: .server)
                            .accessibilityIdentifier("server-address")
                        TextField("Device name", text: $model.deviceName)
                            .focused($focused, equals: .name).accessibilityIdentifier("device-name")
                        SecureField("Password (if enabled)", text: $model.accessPassword)
                            .textContentType(.password)
                            .focused($focused, equals: .password).accessibilityIdentifier("access-password")
                        if let message = model.statusMessage {
                            Text(message).font(.footnote).foregroundStyle(.red).frame(maxWidth: .infinity, alignment: .leading)
                                .accessibilityIdentifier("access-error")
                        }
                        Button {
                            focused = nil
                            // Connecting elsewhere replaces this session and its unsent work; only then ask.
                            if model.changingServer && model.hasUnsentWork { confirmingChange = true }
                            else { Task { await model.connect() } }
                        } label: {
                            HStack { if model.phase == .connecting { ProgressView() }; Text("Connect").frame(maxWidth: .infinity) }
                        }
                        .buttonStyle(.glassProminent).controlSize(.large)
                        .disabled(model.phase == .connecting)
                        .accessibilityIdentifier("connect-device")
                    }
                    .padding(22).glassEffect(.regular, in: .rect(cornerRadius: 28))
                }
            }
            .frame(maxWidth: 560)
            .padding(.horizontal, 24)
            .frame(maxWidth: .infinity)
        }
        .alert("Change server?", isPresented: $confirmingChange) {
            Button("Change", role: .destructive) { Task { await model.connect() } }
            Button("Cancel", role: .cancel) {}
        } message: { Text("This clears the unsent draft and queued files. An upload already sent might still arrive.") }
    }
}
