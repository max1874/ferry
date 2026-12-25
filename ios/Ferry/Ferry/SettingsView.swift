import SwiftUI
import UniformTypeIdentifiers

struct SettingsView: View {
    let model: AppModel
    var prefs = LocalPreferences()
    @State private var aliasDraft = ""
    @State private var pickingPhoto = false
    @State private var photoSession: UUID?
    @State private var photoDraft: PhotoDraft?
    @Environment(\.scenePhase) private var scenePhase
    @State private var photoError: String?
    @State private var previewLimits = false
    @State private var imageLimitDraft: Int64?

    private var serverSharingSettings: some View {
        Group {
            Section {
                if model.currentDevice != nil { FileLimitControls(model: model, session: model.sessionID) }
                else { Text("Connect to a server to manage the maximum file size.").font(.footnote) }
                Text("Existing files remain available. Transfers run while Ferry is open.").font(.footnote)
            } header: { SettingsSectionHeader(title: "Maximum file size", scope: "Server") }
            Section {
                if model.currentDevice == nil {
                    Text("Connect to a server to manage the maximum image size.").font(.footnote)
                } else if model.supportsImageLimit {
                    ImageLimitControls(model: model, session: model.sessionID, draft: $imageLimitDraft)
                } else {
                    Text("Update the Ferry server to set maximum image size.").font(.footnote)
                }
                Text("Photos above this limit are sent as ordinary files, with the same bytes, name and type. Maximum file size still applies. Existing messages keep their presentation.").font(.footnote)
                Text("Larger image previews use more memory and bandwidth. Supported formats and pixel limits still apply.").font(.footnote)
            } header: { SettingsSectionHeader(title: "Maximum image size", scope: "Server") }
            Section {
                if model.currentDevice != nil { LinkPreviewControls(model: model).id(model.sessionID) }
                else { Text("Connect to a server to manage link previews.").font(.footnote) }
                Text("Off (the default) shows link addresses only. On, your Ferry server contacts the sites that links from any device point to.").font(.footnote)
            } header: { SettingsSectionHeader(title: "Link previews", scope: "Server") }
        }
    }

    var body: some View {
        FerryForm {
            Section {
                LocalProfileAvatar(photo: prefs.photo, size: 96)
                    .frame(maxWidth: .infinity).padding(.vertical, 4)
                TextField("Display name", text: Binding(get: { aliasDraft }, set: { aliasDraft = LocalPreferences.boundedName($0) }))
                Button("Save display name") { prefs.alias = aliasDraft.trimmingCharacters(in: .whitespacesAndNewlines); model.shareProfile(photo: false) }
                    .disabled(aliasDraft.trimmingCharacters(in: .whitespacesAndNewlines) == prefs.alias)
                Button("Choose profile photo from Files") { photoSession = model.sessionID; pickingPhoto = true }
                if !prefs.photo.isEmpty { Button("Remove photo") { prefs.photo = Data(); model.shareProfile(name: false) } }
                if let photoError { Text(photoError).foregroundStyle(FerryTheme.errorText) }
                if let issue = model.profileShareIssue {
                    Text(issue).foregroundStyle(FerryTheme.errorText)
                    Button("Retry sharing profile") { model.shareProfile() }
                }
                if model.currentDevice != nil && (!model.supportsSenderNames || !model.supportsSenderPhotos) {
                    Text("This server does not support sharing every profile setting yet. Your choices are saved on this device.").font(.footnote)
                }
            } header: {
                SettingsGroupHeader(group: "Profile & appearance", scope: "This device", section: "Local profile")
            } footer: {
                Text("Your display name and photo are shared beside this device’s messages when the server supports them. The original device name stays visible. Choose a PNG or JPEG up to 2 MiB and 4096 pixels per side.")
            }
            NotificationSettingsSection(model: model)
            Section {
                Picker("Theme", selection: prefs.$theme) {
                    Text("System").tag(LocalPreferences.Theme.system)
                    Text("Light").tag(LocalPreferences.Theme.light)
                    Text("Dark").tag(LocalPreferences.Theme.dark)
                }
                Picker("Message text size", selection: prefs.$textSize) {
                    Text("Small").tag(LocalPreferences.TextSize.small)
                    Text("Standard").tag(LocalPreferences.TextSize.standard)
                    Text("Large").tag(LocalPreferences.TextSize.large)
                }
                Picker("Timeline spacing", selection: prefs.$compact) { Text("Comfortable").tag(false); Text("Compact").tag(true) }
                Toggle("Show storage indicator", isOn: prefs.$showStorageIndicator)
                Picker("Indicator style", selection: prefs.$storageStyle) {
                    Text("Ring (default)").tag(StorageIndicatorStyle.ring)
                    Text("Continuous line").tag(StorageIndicatorStyle.line)
                    Text("Segments").tag(StorageIndicatorStyle.segments)
                }.disabled(!prefs.showStorageIndicator)
                Text("Interface language: English").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                VStack(alignment: .leading, spacing: 8) {
                    Text("Preview").font(.caption).foregroundStyle(FerryTheme.secondaryText)
                    VStack(spacing: prefs.timelineSpacing) {
                        ChatText(text: AttributedString("Meet at the ferry?")).messageBubble(mine: false)
                        ChatText(text: AttributedString("See you at the pier.")).messageBubble(mine: true)
                    }.font(prefs.textSize.font)
                }.padding(.vertical, 6)
            } header: { SettingsSectionHeader(title: "Appearance", scope: "This device") }
            TimeDisplaySettings()
            Section {
                Toggle("Group files sent together", isOn: prefs.$groupFiles)
                Toggle("YouTube video previews", isOn: prefs.$autoYouTubeThumbnails).disabled(!model.linkPreviews)
                Text("Needs link previews on for this server. YouTube titles come through your Ferry server. Thumbnails load directly from i.ytimg.com, sharing your IP address and the video ID.").font(.footnote)
                Picker("Inline images", selection: prefs.$autoImages) {
                    Text("Preview automatically").tag(true); Text("Tap to preview").tag(false)
                }
                DisclosureGroup("Preview limits & privacy", isExpanded: $previewLimits) {
                    Text("New photos use the maximum image size saved when they are sent. Older messages keep the legacy 8 MiB preview limit. Supported formats and pixel limits still apply. When link previews are on, the server fetches previews and video titles. Video thumbnails load from i.ytimg.com, sharing this device’s IP address and video ID.").font(.footnote)
                }
                TimelineContentPreview(automaticImages: prefs.autoImages, groupFiles: prefs.groupFiles,
                    linkCards: model.linkPreviews, videoPreviews: prefs.autoYouTubeThumbnails,
                    imageLimit: imageLimitDraft ?? (model.supportsImageLimit ? model.maxImageBytes : Int64(FileInfo.previewLimit)))
            } header: {
                SettingsGroupHeader(group: "Timeline & sending", scope: "This device · All timelines", section: "Timeline content")
            } footer: { Text("The example uses 2 MiB and 24 MiB photos. Change Maximum image size below to see how each new photo would be shown.") }
            Section {
                Toggle("Favorites", isOn: prefs.$favorites)
                Text("Off hides stars and the Favorites screen here. Other devices still see your stars.").font(.footnote)
                Toggle("Tags", isOn: prefs.$tags).onChange(of: prefs.tags) { model.timelineFeaturesChanged() }
                Text("Off hides tag pills, Tags menus, the Tags screen and the tag filter here. Tags stay on the server.").font(.footnote)
                Toggle("Inline audio and video", isOn: prefs.$inlineMedia).onChange(of: prefs.inlineMedia) { _, enabled in if !enabled { model.playback.stop() } }
                Text("Off shows audio and video as plain files to save, without a player.").font(.footnote)
                Toggle("Play bar", isOn: prefs.$playBar).onChange(of: prefs.playBar) { model.playback.stop() }
                Text("Playback continues above every screen while you scroll or move around. Off: scrolling its message away or leaving the screen stops it.").font(.footnote)
                Toggle("Compact media controls", isOn: prefs.$compactMedia)
                Text("Off puts Play in its own button under the file instead of a circle at the end of its bar.").font(.footnote)
                Toggle("Expiring messages", isOn: prefs.$expiringMessages)
                Text("Off hides the expiry timer, so new messages don’t expire. Badges stay on expiring messages: the server still deletes them.").font(.footnote)
                Toggle("Auto-cleanup", isOn: prefs.$autoCleanup)
                Text("Off hides Auto-cleanup in ⋯ and beside the timeline name. Auto-cleanup set on the server keeps running.").font(.footnote)
            } header: { SettingsSectionHeader(title: "Timeline features", scope: "This device · All timelines") } footer: {
                Text("Off hides a feature on this device only. Nothing changes on the server.")
            }
            Section {
                Toggle("Offer .txt for long pasted text", isOn: prefs.$offerTextFile)
                if prefs.offerTextFile {
                    Picker("Pasted text over 64 KiB", selection: prefs.$askBeforeQueue) {
                        Text("Ask before queuing a .txt").tag(true)
                        Text("Queue a .txt directly").tag(false)
                    }
                }
            } header: { SettingsSectionHeader(title: "Writing and sending", scope: "This device · All timelines") }
            footer: { Text("Pasting never sends. Choosing a file keeps the existing draft.") }
            serverSharingSettings
            Section {
                Text("Ask for this password when opening FerryDrop on this device. This gate does not encrypt data or protect the server.").font(.footnote)
                LocalLockControls(lock: model.localLock)
                Text("Creating, regenerating or revoking API or AI tokens requires this password again. Notification previews will be hidden whenever the lock is enabled.").font(.footnote)
                Text("On iOS, this lock activates whenever Ferry goes to the background and discards the reply draft.").font(.footnote)
            } header: {
                SettingsGroupHeader(group: "Access & integrations", scope: "This device", section: "Local app lock")
            }
            Section {
                AuthenticationGroup(title: "Shared access password", purpose: "Server setting for new devices, separate from this device’s local lock.") {
                    if model.currentDevice != nil { SharedAccessControls(model: model, session: model.sessionID) }
                    else { Text("Connect to a server to manage access.").font(.footnote) }
                    Text("Changing this password does not disconnect devices already connected.").font(.footnote)
                }
                AuthenticationGroup(title: "Integrations", purpose: "API tokens on this server") {
                    IntegrationsSettings(model: model)
                }
            } header: {
                SettingsSectionHeader(title: "Authentication", scope: "Server")
            }
        }
        .id(model.sessionID) // Password drafts and approvals never cross sessions.
        .navigationTitle("Settings")
        .onAppear { aliasDraft = prefs.alias }
        .fileImporter(isPresented: $pickingPhoto, allowedContentTypes: [.png, .jpeg]) { result in
            guard photoSession == model.sessionID, !model.localLock.locked else { return }
            do {
                photoDraft = PhotoDraft(image: try ImageSample.profilePhotoSource(result.get()))
                photoError = nil
            } catch { photoError = "Photo not saved. \(error.localizedDescription)" }
        }
        .sheet(item: $photoDraft) { draft in
            PhotoEditorView(draft: draft, save: { photo in
                if photoSession == model.sessionID, !model.localLock.locked {
                    prefs.photo = photo; photoError = nil; model.shareProfile(name: false)
                }
                photoDraft = nil
            }, cancel: { photoDraft = nil })
            .interactiveDismissDisabled()
        }
        .onChange(of: model.sessionID) { photoDraft = nil; photoSession = nil; pickingPhoto = false }
        .onChange(of: model.localLock.locked) { _, locked in if locked { photoDraft = nil; photoSession = nil; pickingPhoto = false } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { photoDraft = nil; photoSession = nil; pickingPhoto = false } }
    }
}

/// Scope belongs beside the affected subsection, not the task group's title.
private struct SettingsGroupHeader: View {
    let group: LocalizedStringKey
    let scope: LocalizedStringKey?
    let section: LocalizedStringKey

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(group).font(.title3.bold()).foregroundStyle(.primary).accessibilityAddTraits(.isHeader)
                .textCase(nil).padding(.top, 18)
            SettingsSectionHeader(title: section, scope: scope)
        }
    }
}

struct SettingsSectionHeader: View {
    let title: LocalizedStringKey
    let scope: LocalizedStringKey?

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text(title)
            if let scope { Text(scope).font(.caption).foregroundStyle(FerryTheme.secondaryText) }
        }.textCase(nil)
    }
}

private struct AuthenticationGroup<Controls: View>: View {
    let title: LocalizedStringKey
    let purpose: LocalizedStringKey
    @ViewBuilder var controls: () -> Controls

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.headline).accessibilityAddTraits(.isHeader)
            Text(purpose).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            controls()
        }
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
                        .textContentType(.newPassword).accessibilityIdentifier("shared-access-password")
                    if required {
                        Button("Remove", role: .destructive) { password = ""; confirmingRemoval = true }
                            .accessibilityLabel("Remove shared access password")
                            .accessibilityIdentifier("remove-shared-password")
                            .confirmationDialog("Remove the shared access password?", isPresented: $confirmingRemoval, titleVisibility: .visible) {
                                Button("Remove shared password", role: .destructive) { if self.required == true { request("") } }
                                Button("Cancel", role: .cancel) {}
                            } message: { Text("New devices will be able to join without a password.") }
                    }
                }
                Button(required ? "Change" : "Set") { if !blank { request(password) } }
                    .disabled(blank).accessibilityIdentifier("save-shared-password")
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
                // Leaving the active phase (Control Center, the app switcher) drops the answer, not the request:
                // the read that follows on return shows the server's state, so there is nothing to report here.
                required = nil; password = ""; feedback = error is CancellationError ? "" : error.localizedDescription
            }
            operation = nil
        }
    }
}

/// The server-wide maximum file size. The slider and the field edit one draft; only Save writes, against the value
/// this device last read from the server, so two devices never silently overwrite each other.
/// The server-wide switch. Turning it on asks first, since it reaches links that other devices sent.
private struct LinkPreviewControls: View {
    let model: AppModel
    @State private var confirming = false
    @State private var saving = false
    @State private var issue: String?

    var body: some View {
        Toggle("Link previews", isOn: Binding(get: { model.linkPreviews }, set: { enabled in
            if enabled { confirming = true } else { save(false) }
        }))
        .disabled(saving)
        .confirmationDialog("Turn on link previews for this server?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Turn On for Every Device") { save(true) }
            Button("Cancel", role: .cancel) { }
        } message: { Text("Your Ferry server will contact the sites that visible links point to, for links sent from any device on this server. Those sites receive your server’s IP address and the requested path and query, and a one-time link, such as a sign-in or password-reset link, may be used up by the preview request.") }
        .task { try? await model.refreshLinkPreviews() } // Another device may have changed it.
        if let issue { Text(issue).font(.footnote).foregroundStyle(FerryTheme.errorText) }
    }

    private func save(_ enabled: Bool) {
        saving = true; issue = nil
        Task {
            defer { saving = false }
            do { try await model.refreshLinkPreviews(set: enabled) }
            catch is CancellationError {}
            catch { issue = "Link previews were not changed. \(error.localizedDescription)" }
        }
    }
}

private struct FileLimitControls: View {
    static let changed = "The maximum file size was changed on another device. Review it and save again."
    let model: AppModel
    let session: UUID
    @Environment(\.scenePhase) private var scenePhase
    @State private var ready = false
    @State private var number = ""
    @State private var unit = FileLimitFormat.Unit.megabytes
    @State private var feedback = ""
    @State private var operation: Task<Void, Never>?
    /// Only the newest read or save may change these controls; leaving or backgrounding retires it.
    @State private var generation = UUID()

    private var draft: Int64? { FileLimitFormat.parse(number, unit: unit) }

    var body: some View {
        controls.disabled(operation != nil)
            .onAppear { request(nil) }
            .onDisappear { reset() }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { reset() }
                else if phase == .active && !ready { request(nil) }
            }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Current limit: \(FileLimitFormat.formatLimit(model.maxFileBytes)) per file")
            if ready {
                Slider(value: Binding(get: { FileLimitFormat.fraction(for: draft ?? model.maxFileBytes) },
                                      set: { show(FileLimitFormat.bytes(at: $0)) }), in: 0...1)
                    .accessibilityLabel("Maximum file size")
                    .accessibilityValue(draft.map { FileLimitFormat.formatLimit($0) } ?? "Invalid size")
                HStack {
                    TextField("Size", text: $number)
                        .keyboardType(.numbersAndPunctuation) // A "." in every locale; the field never takes ",".
                        .accessibilityLabel("Maximum file size number")
                    Picker("Unit", selection: $unit) {
                        ForEach(FileLimitFormat.Unit.allCases) { unit in Text(unit.rawValue).tag(unit) }
                    }.labelsHidden()
                    Button("Save") { if let draft { request(draft) } }.disabled(draft == nil)
                }
                if draft == nil { Text(FileLimitFormat.rangeMessage).font(.footnote).foregroundStyle(FerryTheme.errorText) }
            } else if operation != nil { ProgressView("Reading maximum file size…") }
            else { Button("Read maximum file size") { request(nil) } }
            if !feedback.isEmpty { Text(feedback).font(.footnote) }
        }.buttonStyle(.borderless)
    }

    private func show(_ bytes: Int64) {
        let field = FileLimitFormat.editable(bytes)
        number = field.text; unit = field.unit
    }

    private func reset() {
        operation?.cancel(); operation = nil; generation = UUID()
        ready = false; number = ""; feedback = ""
    }

    /// nil reads the server's value; a size saves it against the value last read (`AppModel.maxFileBytes`).
    private func request(_ value: Int64?) {
        guard operation == nil, value == nil || ready else { return }
        let ticket = UUID()
        generation = ticket; feedback = ""
        operation = Task {
            defer { if generation == ticket { operation = nil } }
            do {
                try Task.checkCancellation()
                guard session == model.sessionID else { throw CancellationError() }
                let result: (bytes: Int64, note: String)
                if let value { result = try await save(value) }
                else { let bytes = try await model.readFileLimit(); result = (bytes, "") }
                guard generation == ticket, !Task.isCancelled else { return }
                ready = true; show(result.bytes); feedback = result.note
            } catch {
                guard generation == ticket, !Task.isCancelled else { return }
                if value == nil { ready = false } // A failed save keeps the draft for another try.
                feedback = error.localizedDescription
            }
        }
    }

    /// After a conflict nothing changed: show what the server holds now and let the user decide again.
    private func save(_ value: Int64) async throws -> (bytes: Int64, note: String) {
        do {
            let saved = try await model.saveFileLimit(value)
            return (saved, "Saved on server.")
        } catch let conflict as FerryAPIError where conflict.code == "file_limit_changed" {
            do {
                let current = try await model.readFileLimit()
                return (current, Self.changed)
            } catch { throw TransferIssue("\(Self.changed) \(error.localizedDescription)") }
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
            Text(label).font(.caption).foregroundStyle(FerryTheme.secondaryText)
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


struct UnlockView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var password = ""
    @State private var errorText = ""
    @State private var operation: Task<Void, Never>?

    var body: some View {
        VStack(spacing: 16) {
            Label("FerryDrop is locked", systemImage: "lock.fill").font(.title2.bold())
            SecureField("Local password", text: $password).textFieldStyle(.roundedBorder).onSubmit(unlock)
            if !errorText.isEmpty { Text(errorText).foregroundStyle(FerryTheme.errorText) }
            Button("Unlock", action: unlock).ferryProminentAction().disabled(password.isEmpty || operation != nil)
        }
        .frame(maxWidth: 360).padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .clearOfFold([.leading, .top])
        .onDisappear { reset() }
        .onChange(of: scenePhase) { _, phase in if phase != .active { reset() } }
    }
    private func reset() { operation?.cancel(); operation = nil; password = ""; errorText = "" }
    private func unlock() {
        guard operation == nil, !password.isEmpty else { return }
        let value = password; password = ""; errorText = ""
        operation = Task {
            defer { operation = nil }
            do { try await model.localLock.unlock(value) }
            catch { if !Task.isCancelled { errorText = error.localizedDescription } }
        }
    }
}
