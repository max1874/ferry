import Observation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

nonisolated enum TokenAction: Equatable, Sendable { case create, regenerate, revoke }
struct TokenManager {
    let id = UUID()
    var rows: [IntegrationToken]?
    var loading = true
    var action: TokenAction?
    var target: IntegrationToken?
    var busy = false
    var sent = false
    var issued: IssuedToken?
    var status: String?
    var title: String {
        if let issued { return "API token for \(issued.token.name)" }
        switch action {
        case .create: return "Generate API token"
        case .regenerate: return "Regenerate API token"
        case .revoke: return "Revoke API token"
        case nil: return "API tokens"
        }
    }
}

@MainActor @Observable final class IntegrationsPanel {
    private(set) var manager: TokenManager?
    private(set) var notice: String?
    private var tokenJob: Task<Void, Never>?
    func reset() { closeTokens(); notice = nil }

    func openTokens(model: AppModel) {
        guard model.isActive, !model.localLock.locked, model.currentDevice != nil, manager == nil else { return }
        manager = TokenManager()
        notice = nil
        loadTokens(model: model)
    }

    func loadTokens(model: AppModel) {
        guard let current = manager, !current.busy else { return }
        var loading = TokenManager()
        loading.status = "Loading tokens…"
        manager = loading
        let session = model.sessionID, id = loading.id
        tokenJob?.cancel()
        tokenJob = Task {
            do {
                let all = try await model.settingsRequest { try await $0.integrations(endpoint: $1, token: $2) }
                guard session == model.sessionID, manager?.id == id else { return }
                let rows = all
                manager?.rows = rows; manager?.loading = false
                manager?.status = rows.isEmpty ? "No API tokens yet." : nil
            } catch {
                guard session == model.sessionID, manager?.id == id else { return }
                manager?.loading = false
                manager?.status = (error as? FerryAPIError)?.status == 404
                    ? "Token management is not available on this server. Check for a Ferry server update."
                    : "Could not load tokens. Check the connection and refresh the list."
            }
        }
    }

    func review(_ action: TokenAction, target: IntegrationToken? = nil) {
        guard var current = manager, let rows = current.rows, !current.busy, current.issued == nil else { return }
        if let target { guard rows.contains(target) else { return } } else if action != .create { return }
        current.action = action; current.target = target; current.status = nil; current.sent = false
        manager = current
    }

    func cancelReview() {
        guard var current = manager, !current.busy, !current.sent else { return }
        current.action = nil; current.target = nil; current.status = nil
        manager = current
    }

    /// With a local lock set, check the current local password on this device first; it is never
    /// sent to Ferry. Then send the one write. A dropped reply may follow a committed write, so a
    /// failure never retries it.
    func apply(model: AppModel, name: String, scope: TokenScope, password: String) {
        guard let current = manager, let action = current.action, let rows = current.rows, !current.busy,
              model.isActive, !model.localLock.locked else { return }
        let expectedName = action != .create ? current.target?.name ?? "" : name.trimmingCharacters(in: .whitespacesAndNewlines)
        let expectedScope: TokenScope = action != .create ? current.target?.scope ?? .read : scope
        guard !expectedName.isEmpty, expectedName.count <= 64, IntegrationJSON.redact(expectedName) == expectedName,
              (action == .create) == (current.target == nil),
              !expectedName.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) else {
            manager?.status = "Choose a name that does not contain a token, and a valid access scope."
            return
        }
        let session = model.sessionID, target = current.target
        var checking = current
        checking.busy = true; checking.status = "Checking the local password…"
        manager = checking
        let id = checking.id
        tokenJob = Task {
            if model.localLock.enabled {
                do { try await model.localLock.verifyCurrent(password) } catch {
                    guard session == model.sessionID, manager?.id == id else { return }
                    var back = current
                    back.status = "Could not verify the local password. Nothing was sent."
                    manager = back
                    return
                }
                guard session == model.sessionID, manager?.id == id else { return }
            }
            let progress: String = switch action {
            case .create: "Generating token…"
            case .regenerate: "Regenerating token…"
            case .revoke: "Revoking token…"
            }
            manager?.sent = true
            manager?.status = progress
            do {
                switch action {
                case .revoke:
                    guard let target else { throw TransferIssue("Unexpected token.") }
                    try await model.settingsRequest { try await $0.revokeIntegration(endpoint: $1, token: $2, id: target.id) }
                    guard session == model.sessionID, manager?.id == id else { return }
                    let remaining = rows.filter { $0.id != target.id }
                    manager = TokenManager(rows: remaining, loading: false, status: "Token revoked.")
                case .create, .regenerate:
                    let issued: IssuedToken
                    if action == .create {
                        issued = try await model.settingsRequest {
                            try await $0.createIntegration(endpoint: $1, token: $2, name: expectedName, scope: expectedScope, timeline: nil)
                        }
                    } else {
                        guard let target else { throw TransferIssue("Unexpected token.") }
                        issued = try await model.settingsRequest { try await $0.regenerateIntegration(endpoint: $1, token: $2, id: target.id) }
                    }
                    guard session == model.sessionID, manager?.id == id else { return }
                    var row = issued.token
                    row.deviceID = model.currentDevice?.id
                    guard !(action == .create && rows.contains { $0.id == row.id }), action == .create || row.id == target?.id,
                          row.name == expectedName, row.scope == expectedScope else {
                        throw TransferIssue("Unexpected token.")
                    }
                    manager = TokenManager(rows: rows.filter { $0.id != row.id } + [row], loading: false, issued: issued)
                }
            } catch {
                guard session == model.sessionID, manager?.id == id else { return }
                let api = error as? FerryAPIError
                let known: String? = api?.code == "integration_limit" ? "The token limit for this device has been reached." : nil
                let lead = action != .create && api?.status == 404 ? "This token is no longer available." : "Change not confirmed."
                manager = TokenManager(rows: nil, loading: false,
                                       status: known ?? lead + " Refresh the list before making another change. If you missed a new token, regenerate it.")
            }
        }
    }

    /// Leave the reveal step. The secret is dropped from memory and cannot be shown again.
    func finishReveal() {
        guard manager?.issued != nil else { return }
        manager?.issued = nil; manager?.status = nil
    }

    func closeIfRevealing() { if manager?.issued != nil { closeTokens() } }

    /// Closing (or leaving the app) drops any shown secret and in-flight write.
    func closeTokens() {
        guard let current = manager else { return }
        tokenJob?.cancel(); tokenJob = nil
        notice = current.sent && current.issued == nil && current.busy
            ? "A change was submitted. Check the token list before making another change." : nil
        manager = nil
    }
}

struct IntegrationsSettings: View {
    let model: AppModel
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("API tokens").font(.headline)
            Text("Give apps access to shared timelines. Every device sees and can revoke every token; only the device that issued one can regenerate it.").font(.footnote)
            Button("Manage API tokens") { model.integrations.openTokens(model: model) }
                .disabled(model.currentDevice == nil || model.localLock.locked)
            if let notice = model.integrations.notice { Text(notice).font(.footnote) }
        }
        .sheet(isPresented: Binding(get: { model.integrations.manager != nil }, set: { if !$0 { model.integrations.closeTokens() } })) {
            TokenManagerSheet(model: model)
        }
        .onDisappear { model.integrations.closeTokens() }
    }
}
/// The token manager. Inputs live only while it shows; leaving the app closes it and drops any secret.
struct TokenManagerSheet: View {
    let model: AppModel
    @State private var name = ""
    @State private var scope = TokenScope.read
    @State private var password = ""
    @State private var copied: String?

    private var panel: IntegrationsPanel { model.integrations }

    var body: some View {
        NavigationStack {
            Form {
                if let manager = panel.manager {
                    if let issued = manager.issued { reveal(issued) }
                    else if let action = manager.action { review(manager, action: action) }
                    else { list(manager) }
                    if let status = manager.status { Section { Text(status).accessibilityAddTraits(.updatesFrequently) } }
                }
            }
            .navigationTitle(panel.manager?.title ?? "API tokens")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { clearInputs(); panel.closeTokens() }.disabled(panel.manager?.busy == true)
                }
            }
        }
        .interactiveDismissDisabled(panel.manager?.busy == true)
        .onChange(of: panel.manager?.action) { name = ""; scope = .read; password = "" }
        .onChange(of: panel.manager?.status) { password = "" }
        .onChange(of: panel.manager?.issued?.token.id, initial: true) {
            copied = nil
        }
        .onDisappear { clearInputs() }
    }

    private func clearInputs() { name = ""; password = ""; copied = nil }

    @ViewBuilder private func reveal(_ issued: IssuedToken) -> some View {
        Section("New token") {
            Text(verbatim: issued.secret)
                .font(.body.monospaced()).accessibilityLabel(Text(verbatim: issued.secret))
            Text("Save this token now. Ferry won’t show it again. Anyone with a copy can use its permissions.").font(.footnote)
            Button("Copy token") { copy(issued.secret) }
            Button("Done") { copied = nil; panel.finishReveal() }
            if let copied { Text(copied).font(.footnote) }
        }
    }

    @ViewBuilder private func review(_ manager: TokenManager, action: TokenAction) -> some View {
        if action == .create {
            Section {
                ScopeHelp()
                TextField("Token name", text: $name, prompt: Text("e.g. Reading list"))
                    .disabled(manager.busy)
                    .onChange(of: name) { if name.count > 64 { name = String(name.prefix(64)) } }
                Picker("Access scope", selection: $scope) {
                    Text(TokenScope.read.label).tag(TokenScope.read)
                    Text(TokenScope.readWrite.label).tag(TokenScope.readWrite)
                }.disabled(manager.busy)
            }
        }
        Section {
            Text(description(manager, action: action))
            if model.localLock.enabled {
                SecureField("Current local app password", text: $password).textContentType(.password).disabled(manager.busy)
                Text("Checked only on this device. Not sent to Ferry.").font(.footnote).foregroundStyle(.secondary)
            }
            Button("Cancel") { panel.cancelReview() }.disabled(manager.busy || manager.sent)
            Button(manager.title, role: action == .revoke ? .destructive : nil) {
                let typed = password
                password = ""
                panel.apply(model: model, name: name, scope: scope, password: typed)
            }
            .disabled(manager.busy || (action == .create && name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                      || (model.localLock.enabled && password.isEmpty))
        }
    }

    private func description(_ manager: TokenManager, action: TokenAction) -> String {
        let target = manager.target.map { "\($0.name) · \($0.scope.label) · Ending in \($0.last4)\(own($0) ? "" : " · Issued by \($0.deviceName ?? "")")." } ?? ""
        return switch action {
        case .create: "Choose the least access your integration needs."
        case .regenerate: "\(target) The current token will stop working. Update your integration with the new token."
        case .revoke: "\(target) This token will stop working. This cannot be undone."
        }
    }

    @ViewBuilder private func list(_ manager: TokenManager) -> some View {
        Section { ScopeHelp() }
        if let rows = manager.rows, !rows.isEmpty {
            Section {
                ForEach(rows) { row in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(verbatim: row.name).font(.headline)
                        Text(verbatim: [row.scope.label, "Ending in \(row.last4)", own(row) ? "This device" : "Issued by \(row.deviceName ?? "")",
                                        row.lastUsed.map { "Last used \($0.formatted(date: .abbreviated, time: .shortened))" } ?? "Never used"]
                            .joined(separator: " · ")).font(.footnote).foregroundStyle(.secondary)
                        HStack {
                            if own(row) {
                                Button("Regenerate") { panel.review(.regenerate, target: row) }
                                    .accessibilityLabel(Text(verbatim: "Regenerate \(row.name) ending in \(row.last4)"))
                            }
                            Spacer()
                            Button("Revoke", role: .destructive) { panel.review(.revoke, target: row) }
                                .accessibilityLabel(Text(verbatim: "Revoke \(row.name) ending in \(row.last4)"))
                        }.buttonStyle(.borderless)
                    }
                }
            }
        }
        Section {
            if manager.rows != nil {
                Button("Generate API token") { panel.review(.create) }
            }
            Button("Refresh list") { panel.loadTokens(model: model) }.disabled(manager.loading)
        }
    }

    /// Only the issuing device regenerates a token; every device may revoke it.
    private func own(_ row: IntegrationToken) -> Bool { row.deviceID == model.currentDevice?.id }

    /// The user's explicit Copy: local to this device and expiring, never synced through Universal Clipboard.
    private func copy(_ secret: String) {
        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: secret]],
                                      options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(120)])
        copied = "Token copied. It leaves the clipboard in 2 minutes."
    }
}

private struct ScopeHelp: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("Read only can read and search messages across all shared timelines and read files and export manifests directly.")
            Text("Read and write can also post text and files, edit text, add or remove shared favorites, and delete individual messages.")
            Text("Neither scope can manage devices, settings or timelines, or issue download tickets.")
        }.font(.footnote).foregroundStyle(.secondary)
    }
}
