import SwiftUI

struct SettingsView: View {
    let model: AppModel

    var body: some View {
        Form {
            Section {
                AuthenticationGroup(title: "Shared access password", purpose: "Server setting for new devices.") {
                    if model.currentDevice != nil { SharedAccessControls(model: model, session: model.sessionID) }
                    else { Text("Connect to a server to manage access.").font(.footnote) }
                    Text("Changing this password does not disconnect devices already connected.").font(.footnote)
                }
                AuthenticationGroup(title: "Maximum file size", purpose: "Applies to every device on this server") {
                    if model.currentDevice != nil { FileLimitControls(model: model, session: model.sessionID) }
                    else { Text("Connect to a server to manage the maximum file size.").font(.footnote) }
                    Text("Existing files remain available. Transfers run while Ferry is open.").font(.footnote)
                }
            } header: {
                SettingsGroupHeader(group: "Access & integrations", scope: nil, section: "Authentication")
            }
        }
        .id(model.sessionID) // Password drafts and approvals never cross sessions.
        .navigationTitle("Settings")
    }
}

/// A task group's title and scope, above the first section it owns.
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
                if draft == nil { Text(FileLimitFormat.rangeMessage).font(.footnote).foregroundStyle(.red) }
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
