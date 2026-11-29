import SwiftUI
import UniformTypeIdentifiers

struct SettingsView: View {
    let model: AppModel
    var prefs = LocalPreferences()
    @Environment(\.dismiss) private var dismiss
    @State private var pickingPhoto = false
    @State private var photoError: String?
    @State private var previewLimits = false

    // Same task groups, order and scopes as the Web and Android Settings.
    var body: some View {
        Form {
            Section {
                LocalProfileAvatar(photo: prefs.photo, size: 96)
                    .frame(maxWidth: .infinity).padding(.vertical, 4)
                TextField("Display name", text: Binding(get: { prefs.alias }, set: { value in
                    // Bound bytes as well as visible characters (combining marks).
                    var bytes = value.utf8.prefix(64)
                    while !bytes.isEmpty, String(bytes: bytes, encoding: .utf8) == nil { bytes = bytes.dropLast() }
                    prefs.alias = String(decoding: bytes, as: UTF8.self)
                }))
                Button("Choose profile photo from Files") { pickingPhoto = true }
                if !prefs.photo.isEmpty { Button("Remove photo") { prefs.photo = Data() } }
                if let photoError { Text(photoError).foregroundStyle(.red) }
                if let issue = model.photoShareIssue { Text(issue).foregroundStyle(.red) }
                if let issue = model.nameShareIssue { Text(issue).foregroundStyle(.red) }
            } header: {
                SettingsGroupHeader(group: "Profile & appearance", scope: "This device", section: "Local profile")
            } footer: {
                Text("Your display name and photo are shared: other devices on this server see them beside this device’s messages, and Devices shows the name next to the device name. Clearing them removes them from the server. Neither changes your device name or message sender. Choose a PNG or JPEG up to 2 MiB and 4096 pixels per side.")
            }
            Section("Appearance") {
                Picker("Theme", selection: prefs.$theme) {
                    Text("System").tag(LocalPreferences.Theme.system); Text("Light").tag(LocalPreferences.Theme.light); Text("Dark").tag(LocalPreferences.Theme.dark)
                }
                Picker("Message text size", selection: prefs.$textSize) {
                    Text("Small").tag(LocalPreferences.TextSize.small); Text("Standard").tag(LocalPreferences.TextSize.standard); Text("Large").tag(LocalPreferences.TextSize.large)
                }
                Picker("Timeline spacing", selection: prefs.$compact) { Text("Comfortable").tag(false); Text("Compact").tag(true) }
                Toggle("Show storage indicator", isOn: prefs.$showStorageIndicator)
                Picker("Indicator style", selection: prefs.$storageStyle) {
                    Text("Ring (default)").tag(StorageIndicatorStyle.ring)
                    Text("Continuous line").tag(StorageIndicatorStyle.line)
                    Text("Segments").tag(StorageIndicatorStyle.segments)
                }.disabled(!prefs.showStorageIndicator)
                Text("Interface language: English").font(.footnote).foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 8) {
                    Text("Preview").font(.caption).foregroundStyle(.secondary)
                    VStack(spacing: prefs.timelineSpacing) {
                        ChatText(text: AttributedString("Meet at the ferry?")).messageBubble(mine: false)
                        ChatText(text: AttributedString("See you at the pier.")).messageBubble(mine: true)
                    }.font(prefs.textSize.font)
                }.padding(.vertical, 6)
            }
            Section {
                Toggle("Group files from the same send", isOn: prefs.$groupFiles)
                Toggle("Show a play bar while audio or video plays", isOn: prefs.$playBar)
                Text("Playback continues above every screen while you scroll or move around. Off: scrolling its message away or leaving the screen stops it.")
                    .font(.footnote).foregroundStyle(.secondary)
                Picker("Inline images", selection: prefs.$autoImages) { Text("Preview automatically").tag(true); Text("Tap to preview").tag(false) }
                Picker("Supported links", selection: prefs.$linkCards) { Text("Automatic previews").tag(true); Text("Address only").tag(false) }
                Toggle("Show YouTube video previews", isOn: prefs.$autoYouTubeThumbnails)
                    .disabled(!prefs.linkCards)
                Text("Ferry contacts linked sites for previews; this device loads YouTube thumbnails.").font(.footnote).foregroundStyle(.secondary)
                DisclosureGroup("Preview limits & privacy", isExpanded: $previewLimits) {
                    Text("Images over 8 MiB remain downloads. For visible links, your Ferry server fetches website previews and YouTube video titles. Video thumbnails load directly from i.ytimg.com, sharing your IP address and the video ID. Turn off YouTube video previews to skip both titles and thumbnails. Address only makes no preview requests.")
                        .font(.footnote)
                }
                TimelineContentPreview(automaticImages: prefs.autoImages, groupFiles: prefs.groupFiles,
                                       linkCards: prefs.linkCards, videoPreviews: prefs.autoYouTubeThumbnails)
            } header: {
                SettingsGroupHeader(group: "Timeline & sending", scope: "This device · All timelines", section: "Timeline content")
            }
            Section {
                Toggle("Offer .txt for long pasted text", isOn: prefs.$offerTextFile)
                if prefs.offerTextFile {
                    Picker("Pasted text over 64 KiB", selection: prefs.$askBeforeQueue) {
                        Text("Ask before queuing a .txt").tag(true); Text("Queue a .txt directly").tag(false)
                    }
                }
            } header: { Text("Writing and sending") } footer: {
                Text("Pasting never sends. Files are searchable by name only.")
            }
            NotificationSettingsSection(model: model)
            Section {
                AuthenticationGroup(title: "Local app lock", purpose: "Ask for this password when opening FerryDrop on this device. This gate does not encrypt data or protect the server.") {
                    LocalLockControls(lock: model.localLock)
                }
                AuthenticationGroup(title: "Shared access password", purpose: "Server setting for new devices, separate from this device’s local lock.") {
                    if model.currentDevice != nil { SharedAccessControls(model: model, session: model.sessionID) }
                    else { Text("Connect to a server to manage access.").font(.footnote) }
                }
            } header: {
                SettingsGroupHeader(group: "Access & integrations", scope: nil, section: "Authentication")
            }
            Section("Integrations") {
                IntegrationsSettings(model: model) { status in
                    // Leave Settings first; the chat owns the switch and any discard confirmation.
                    dismiss()
                    model.openAgent(status)
                }
            }
        }
        .id(model.sessionID) // Password drafts and approvals never cross sessions.
        .onChange(of: prefs.photo) { model.shareProfile(photo: true, name: false) }
        .onChange(of: prefs.alias) { model.shareProfile(photo: false, name: true) }
        .navigationTitle("Settings")
        .fileImporter(isPresented: $pickingPhoto, allowedContentTypes: [.png, .jpeg]) { result in
            do { prefs.photo = try ImageSample.profilePhoto(result.get()); photoError = nil }
            catch { photoError = error.localizedDescription }
        }
        .sheet(isPresented: Binding(get: { model.integrations.manager != nil }, set: { if !$0 { model.integrations.closeTokens() } })) {
            TokenManagerSheet(model: model)
        }
        .onAppear {
            guard model.currentDevice != nil else { return }
            model.integrations.refreshAI(model: model)
            model.loadTimelines()
        }
        .onDisappear { model.integrations.closeTokens() }
    }
}

/// A task group's title and who its settings apply to, above its first section.
private struct SettingsGroupHeader: View {
    let group: LocalizedStringKey
    let scope: LocalizedStringKey?
    let section: LocalizedStringKey

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .firstTextBaseline) {
                Text(group).font(.title3.bold()).foregroundStyle(.primary).accessibilityAddTraits(.isHeader)
                Spacer()
                if let scope { Text(scope).font(.caption) }
            }
            .textCase(nil)
            .padding(.top, 18)
            Text(section)
        }
    }
}

private struct AuthenticationGroup<Controls: View>: View {
    let title: LocalizedStringKey
    let purpose: LocalizedStringKey
    @ViewBuilder var controls: () -> Controls

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.headline).accessibilityAddTraits(.isHeader)
            Text(purpose).font(.footnote).foregroundStyle(.secondary)
            controls()
        }
    }
}

private struct LocalLockControls: View {
    let lock: LocalLock
    private enum Step { case edit, authorizeChange(String), authorizeRemoval }
    @Environment(\.scenePhase) private var scenePhase
    @State private var step = Step.edit
    @State private var entry = ""
    @State private var feedback = ""
    @State private var operation: Task<Void, Never>?

    private var needsCurrent: Bool { if case .edit = step { false } else { true } }
    private var removing: Bool { if case .authorizeRemoval = step { true } else { false } }
    private var label: String { needsCurrent ? "Current local password" : "New local password" }
    private var blankReplacement: Bool { entry.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(label).font(.caption).foregroundStyle(.secondary)
            HStack {
                SecureField(label, text: $entry, prompt: lock.enabled ? Text(verbatim: "********") : nil)
                    .textContentType(needsCurrent ? .password : .newPassword)
                if lock.enabled {
                    Button("Remove", role: .destructive, action: remove)
                        .disabled(removing && entry.isEmpty).accessibilityLabel("Remove local password")
                }
            }
            if !removing {
                Button(lock.enabled ? "Change local password" : "Set local password", action: change)
                    .disabled(needsCurrent ? entry.isEmpty : blankReplacement)
            }
            if needsCurrent { Button("Cancel", role: .cancel) { reset() } }
            if !feedback.isEmpty { Text(feedback).font(.footnote) }
        }
        .buttonStyle(.borderless).disabled(operation != nil)
        .onDisappear { reset() }
        .onChange(of: scenePhase) { _, phase in if phase == .background { reset() } }
    }

    private func change() {
        switch step {
        case .edit:
            guard !blankReplacement else { return }
            if lock.enabled { step = .authorizeChange(entry); entry = ""; feedback = "Enter your current password to confirm the change." }
            else { apply(current: "", replacement: entry) }
        case .authorizeChange(let replacement):
            if !entry.isEmpty { apply(current: entry, replacement: replacement) }
        case .authorizeRemoval: break
        }
    }

    private func remove() {
        guard lock.enabled else { return }
        if removing {
            if !entry.isEmpty { apply(current: entry, replacement: nil) }
        } else { step = .authorizeRemoval; entry = ""; feedback = "Enter your current password to remove the local lock." }
    }

    private func apply(current: String, replacement: String?) {
        guard operation == nil else { return }
        entry = ""; step = .edit; feedback = ""
        operation = Task {
            do {
                try Task.checkCancellation()
                try await lock.configure(current: current, replacement: replacement)
                try Task.checkCancellation()
                feedback = lock.enabled ? "Local lock enabled." : "Local lock disabled."
            } catch {
                guard !Task.isCancelled else { return }
                feedback = error.localizedDescription
            }
            operation = nil
        }
    }

    private func reset() {
        operation?.cancel(); operation = nil; step = .edit; entry = ""; feedback = ""
    }
}

private struct SharedAccessControls: View {
    let model: AppModel
    let session: UUID
    @Environment(\.scenePhase) private var scenePhase
    @State private var required: Bool?
    @State private var password = ""
    @State private var feedback = ""
    @State private var operation: Task<Void, Never>?
    @State private var confirmingRemoval = false

    private var blank: Bool { password.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        controls.disabled(operation != nil)
            .onAppear { request(nil) }
            .onDisappear { reset() }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { reset() }
                else if phase == .active && required == nil { request(nil) }
            }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let required {
                Text(required ? "New devices need a password." : "New devices may join without a password.")
                HStack {
                    SecureField("New shared access password", text: $password, prompt: required ? Text(verbatim: "********") : nil)
                        .textContentType(.newPassword)
                    if required {
                        Button("Remove", role: .destructive) { password = ""; confirmingRemoval = true }
                            .accessibilityLabel("Remove shared access password")
                            .confirmationDialog("Remove the shared access password?", isPresented: $confirmingRemoval, titleVisibility: .visible) {
                                Button("Remove shared password", role: .destructive) { if self.required == true { request("") } }
                                Button("Cancel", role: .cancel) {}
                            } message: { Text("New devices will be able to join without a password. This does not change this device’s local lock.") }
                    }
                }
                Button(required ? "Change" : "Set") { if !blank { request(password) } }.disabled(blank)
            } else if operation != nil { ProgressView("Reading access setting…") }
            else { Button("Read access setting") { request(nil) } }
            if !feedback.isEmpty { Text(feedback).font(.footnote) }
        }.buttonStyle(.borderless)
    }

    private func reset() {
        operation?.cancel(); operation = nil; confirmingRemoval = false
        required = nil; password = ""; feedback = ""
    }

    private func request(_ value: String?) {
        guard operation == nil, value == nil || required != nil else { return }
        password = ""; feedback = ""
        operation = Task {
            do {
                try Task.checkCancellation()
                guard session == model.sessionID else { throw CancellationError() }
                let confirmed = try await model.sharedAccess(password: value)
                try Task.checkCancellation()
                required = confirmed; password = ""; feedback = value == nil ? "" : "Saved on server."
            } catch {
                guard !Task.isCancelled else { return }
                required = nil; password = ""; feedback = error.localizedDescription
            }
            operation = nil
        }
    }
}

struct UnlockView: View {
    let model: AppModel
    @State private var password = ""
    @State private var errorText = ""
    @State private var busy = false

    var body: some View {
        VStack(spacing: 16) {
            Label("FerryDrop is locked", systemImage: "lock.fill").font(.title2.bold())
            SecureField("Local password", text: $password).textFieldStyle(.roundedBorder).onSubmit { unlock() }
            if !errorText.isEmpty { Text(errorText).foregroundStyle(.red) }
            Button("Unlock") { unlock() }.buttonStyle(.glassProminent).disabled(password.isEmpty || busy)
        }.frame(maxWidth: 360).padding(24)
    }

    private func unlock() {
        guard !busy, !password.isEmpty else { return }
        busy = true
        Task {
            defer { busy = false; password = "" }
            do { try await model.localLock.unlock(password) }
            catch { errorText = error.localizedDescription }
        }
    }
}
