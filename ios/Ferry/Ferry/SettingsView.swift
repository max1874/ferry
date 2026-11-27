import SwiftUI
import UniformTypeIdentifiers

struct SettingsView: View {
    let model: AppModel
    var prefs = LocalPreferences()
    @State private var pickingPhoto = false
    @State private var photoError: String?

    var body: some View {
        Form {
            Section {
                TextField("Display name", text: Binding(get: { prefs.alias }, set: { value in
                    // Bound bytes as well as visible characters (combining marks).
                    var bytes = value.utf8.prefix(64)
                    while !bytes.isEmpty, String(bytes: bytes, encoding: .utf8) == nil { bytes = bytes.dropLast() }
                    prefs.alias = String(decoding: bytes, as: UTF8.self)
                }))
                Button("Choose profile photo from Files") { pickingPhoto = true }
                if !prefs.photo.isEmpty { Button("Remove photo") { prefs.photo = Data() } }
                if let photoError { Text(photoError).foregroundStyle(.red) }
            } header: { Text("Local profile") } footer: {
                Text("Shown only in this device’s header. This does not change your device name or message sender. Choose a PNG or JPEG up to 2 MiB and 4096 pixels per side.")
            }
            LocalLockSection(lock: model.localLock)
            if model.currentDevice != nil { SharedAccessSection(model: model) }
            Section("Appearance") {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Preview").font(.caption).foregroundStyle(.secondary)
                    VStack(spacing: prefs.timelineSpacing) {
                        ChatText(text: AttributedString("Meet at the ferry?"), mine: false)
                        ChatText(text: AttributedString("See you at the pier."), mine: true)
                    }.font(prefs.textSize.font)
                }.padding(.vertical, 6)
                Picker("Theme", selection: prefs.$theme) {
                    Text("System").tag(LocalPreferences.Theme.system); Text("Light").tag(LocalPreferences.Theme.light); Text("Dark").tag(LocalPreferences.Theme.dark)
                }
                Picker("Message text size", selection: prefs.$textSize) {
                    Text("Small").tag(LocalPreferences.TextSize.small); Text("Standard").tag(LocalPreferences.TextSize.standard); Text("Large").tag(LocalPreferences.TextSize.large)
                }
                Picker("Timeline spacing", selection: prefs.$compact) { Text("Comfortable").tag(false); Text("Compact").tag(true) }
            }
            Section {
                Picker("Inline images", selection: prefs.$autoImages) { Text("Automatic").tag(true); Text("Tap to preview").tag(false) }
                Picker("Supported links", selection: prefs.$linkCards) { Text("Site card").tag(true); Text("Address only").tag(false) }
                Toggle("Group files from the same Send", isOn: prefs.$groupFiles)
            } header: { Text("Timeline content") } footer: {
                Text("Images over 8 MiB remain downloads. Website cards are created locally. YouTube thumbnails load only on request.")
            }
            Section {
                Toggle("Offer .txt for long pastes", isOn: prefs.$offerTextFile)
                if prefs.offerTextFile {
                    Picker("Long paste", selection: prefs.$askBeforeQueue) { Text("Ask before queuing").tag(true); Text("Queue directly").tag(false) }
                }
            } header: { Text("Composer") } footer: {
                Text("Over 65,536 UTF-8 bytes, a paste can become a queued file. Only Send publishes it. Search matches a .txt filename, not the text inside. With this off, shorten oversized text before sending.")
            }
            LabeledContent("Language — TO-DO", value: "English").foregroundStyle(.secondary).disabled(true)
        }
        .navigationTitle("Settings")
        .fileImporter(isPresented: $pickingPhoto, allowedContentTypes: [.png, .jpeg]) { result in
            do { prefs.photo = try ImageSample.profilePhoto(result.get()); photoError = nil }
            catch { photoError = error.localizedDescription }
        }
    }
}

private struct LocalLockSection: View {
    let lock: LocalLock
    @State private var current = ""
    @State private var replacement = ""
    @State private var feedback = ""
    @State private var busy = false

    var body: some View {
        Section {
            if lock.enabled {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Current local password").font(.caption).foregroundStyle(.secondary)
                    HStack {
                        SecureField("Current local password", text: $current, prompt: Text(verbatim: "********"))
                            .textContentType(.password)
                        Button("Remove", role: .destructive) { save(nil) }
                            .buttonStyle(.borderless).disabled(current.isEmpty)
                            .accessibilityLabel("Remove local password")
                    }
                }
            }
            SecureField("New local password", text: $replacement)
            Button(lock.enabled ? "Change local password" : "Set local password") { save(replacement) }
                .disabled(replacement.isEmpty || (lock.enabled && current.isEmpty))
            if !feedback.isEmpty { Text(feedback).font(.footnote) }
        } header: { Text("Local app lock") } footer: {
            Text("Ask for this password when opening FerryDrop on this device. This gate does not encrypt data or protect the server.")
        }
        .disabled(busy)
    }

    private func save(_ password: String?) {
        busy = true
        Task {
            defer { busy = false; current = ""; replacement = "" }
            do { try await lock.configure(current: current, replacement: password); feedback = lock.enabled ? "Local lock enabled." : "Local lock disabled." }
            catch { feedback = error.localizedDescription }
        }
    }
}

private struct SharedAccessSection: View {
    let model: AppModel
    @State private var required: Bool?
    @State private var password = ""
    @State private var feedback = ""
    @State private var busy = false

    var body: some View {
        Section {
            if let required { Text(required ? "New devices need a password." : "New devices may join without a password.") }
            SecureField("New shared access password", text: $password)
            Button("Save access setting") { Task { await request(password) } }.disabled(required == nil)
            if required == nil && !busy { Button("Read access setting") { Task { await request(nil) } } }
            if !feedback.isEmpty { Text(feedback).font(.footnote) }
        } header: { Text("Shared access password") } footer: {
            Text("Server setting for all new devices, separate from this app’s local lock. Save an empty password to allow joining without one.")
        }
        .disabled(busy)
        .task { await request(nil) }
    }

    private func request(_ value: String?) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do { required = try await model.sharedAccess(password: value); password = ""; feedback = value == nil ? "" : "Saved on server." }
        catch { feedback = error.localizedDescription }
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
