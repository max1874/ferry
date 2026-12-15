import Observation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

nonisolated enum TokenAction: Equatable, Sendable { case create, regenerate, revoke }

/// The open token manager. Only it ever holds rows or a just-issued secret.
struct TokenManager {
    let id = UUID()
    /// nil manages API tokens; otherwise the managed timeline whose AI token this is.
    var aiTimeline: String?
    var rows: [IntegrationToken]?
    var loading = true
    var action: TokenAction?
    var target: IntegrationToken?
    var busy = false
    /// A write was sent; its outcome is unknown until the reply. Never replay it.
    var sent = false
    var issued: IssuedToken?
    var status: String?

    var title: String {
        let kind = aiTimeline != nil ? "AI token" : "API token"
        if let issued { return "\(aiTimeline != nil ? "AI" : "API") token for \(issued.token.name)" }
        switch action {
        case .create: return "Generate \(kind)"
        case .regenerate: return "Regenerate \(kind)"
        case .revoke: return "Revoke \(kind)"
        case nil: return aiTimeline != nil ? "AI token" : "API tokens"
        }
    }
}

/// Settings → Integrations, owned by the session's model. Enabling AI never issues a token or sends a
/// prompt; a write whose outcome is unknown is reported, never replayed.
@MainActor @Observable final class IntegrationsPanel {
    private(set) var ai: LocalAIStatus?
    private(set) var aiSupported = true
    private(set) var aiBusy = false
    private(set) var aiError: String?
    /// Whether this server has an AI token for the bound timeline; nil until known.
    private(set) var aiTokenExists: Bool?
    private(set) var manager: TokenManager?
    private(set) var notice: String?
    private var aiJob: Task<Void, Never>?
    private var tokenJob: Task<Void, Never>?

    func reset() {
        aiJob?.cancel(); aiJob = nil; tokenJob?.cancel(); tokenJob = nil
        ai = nil; aiSupported = true; aiBusy = false; aiError = nil; aiTokenExists = nil; manager = nil; notice = nil
    }

    /// Read the AI binding (or write it against the reviewed revision), then whether this server has its token.
    func refreshAI(model: AppModel, enabled: Bool? = nil) {
        guard model.isActive, !model.localLock.locked, model.currentDevice != nil, !aiBusy else { return }
        let revision = ai?.revision
        if let enabled {
            guard revision != nil, ai?.canOperate == true, ai?.enabled != enabled else { return }
        }
        let session = model.sessionID
        aiBusy = true; aiError = nil; notice = nil
        aiJob = Task {
            do {
                let status = try await model.settingsRequest { try await $0.localAI(endpoint: $1, token: $2, enabled: enabled, revision: revision) }
                guard session == model.sessionID else { return }
                if let enabled, status.enabled != enabled { throw TransferIssue("Unexpected switch confirmation.") }
                ai = status; aiSupported = true; aiBusy = false; aiTokenExists = nil
                // The catalog lists the managed timeline only while it is enabled.
                if enabled != nil { model.loadTimelines() }
                guard !status.timelineID.isEmpty else { return }
                let tokens = try? await model.settingsRequest { try await $0.integrations(endpoint: $1, token: $2) }
                guard session == model.sessionID, ai?.timelineID == status.timelineID else { return }
                aiTokenExists = tokens.map { $0.contains { $0.scope == .ai && $0.timelineID == status.timelineID } }
            } catch {
                guard session == model.sessionID else { return }
                let missing = (error as? FerryAPIError)?.status == 404
                if enabled != nil { ai = nil }
                aiBusy = false; aiSupported = !missing
                aiError = missing ? nil : "Status not confirmed. Refresh to check."
            }
        }
    }

    private func canIssueAI(_ timeline: String?) -> Bool {
        guard let timeline else { return true }
        return ai?.enabled == true && ai?.canOperate == true && ai?.timelineID == timeline
    }

    func openTokens(model: AppModel, aiTimeline: String? = nil) {
        guard model.isActive, !model.localLock.locked, model.currentDevice != nil, manager == nil else { return }
        if let aiTimeline, ai?.timelineID != aiTimeline { return }
        manager = TokenManager(aiTimeline: aiTimeline)
        notice = nil
        loadTokens(model: model, generate: aiTimeline != nil)
    }

    func loadTokens(model: AppModel, generate: Bool = false) {
        guard let current = manager, !current.busy else { return }
        var loading = TokenManager(aiTimeline: current.aiTimeline)
        loading.status = "Loading tokens…"
        manager = loading
        let session = model.sessionID, id = loading.id, ai = loading.aiTimeline
        tokenJob?.cancel()
        tokenJob = Task {
            do {
                let all = try await model.settingsRequest { try await $0.integrations(endpoint: $1, token: $2) }
                guard session == model.sessionID, manager?.id == id else { return }
                let rows = all.filter { ai != nil ? ($0.scope == .ai && $0.timelineID == ai) : $0.scope != .ai }
                manager?.rows = rows; manager?.loading = false
                manager?.status = rows.isEmpty ? (ai != nil ? "No AI token on this server." : "No API tokens yet.") : nil
                if ai != nil { aiTokenExists = !rows.isEmpty }
                if generate && rows.isEmpty && canIssueAI(ai) { review(.create) }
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
        if current.aiTimeline != nil && action != .revoke && (!canIssueAI(current.aiTimeline) || (action == .create && !rows.isEmpty)) { return }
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
        if action == .regenerate && current.target?.deviceID != model.currentDevice?.id { return }
        let ai = current.aiTimeline
        let expectedName = action != .create ? current.target?.name ?? "" : ai != nil ? "AI connector" : name.trimmingCharacters(in: .whitespacesAndNewlines)
        let expectedScope: TokenScope = action != .create ? current.target?.scope ?? .read : ai != nil ? .ai : scope
        guard !expectedName.isEmpty, expectedName.count <= 64, IntegrationJSON.redact(expectedName) == expectedName,
              (expectedScope == .ai) == (ai != nil), (action == .create) == (current.target == nil),
              !expectedName.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) else {
            manager?.status = "Choose a name that does not contain a token, and a valid access scope."
            return
        }
        if action != .revoke && !canIssueAI(ai) {
            manager?.status = "AI settings changed. Cancel and review the current settings."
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
                    manager = TokenManager(aiTimeline: ai, rows: remaining, loading: false, status: "Token revoked.")
                    if ai != nil { aiTokenExists = !remaining.isEmpty }
                case .create, .regenerate:
                    let issued: IssuedToken
                    if action == .create {
                        issued = try await model.settingsRequest {
                            try await $0.createIntegration(endpoint: $1, token: $2, name: expectedName, scope: expectedScope, timeline: ai)
                        }
                    } else {
                        guard let target else { throw TransferIssue("Unexpected token.") }
                        issued = try await model.settingsRequest { try await $0.regenerateIntegration(endpoint: $1, token: $2, id: target.id) }
                    }
                    guard session == model.sessionID, manager?.id == id else { return }
                    var row = issued.token
                    row.deviceID = model.currentDevice?.id
                    guard !(action == .create && rows.contains { $0.id == row.id }), action == .create || row.id == target?.id,
                          row.name == expectedName, row.scope == expectedScope, ai == nil || row.timelineID == ai else {
                        throw TransferIssue("Unexpected token.")
                    }
                    manager = TokenManager(aiTimeline: ai, rows: rows.filter { $0.id != row.id } + [row], loading: false, issued: issued)
                    if ai != nil { aiTokenExists = true }
                }
            } catch {
                guard session == model.sessionID, manager?.id == id else { return }
                let api = error as? FerryAPIError
                let known: String? = if api?.code == "ai_bridge_exists" {
                    "An AI token already exists. Refresh the list."
                } else if api?.code == "integration_limit" {
                    "The token limit for this device has been reached."
                } else if ai != nil && api?.status == 403 {
                    "Use an authorized device to manage this AI token."
                } else { nil }
                let lead = action != .create && api?.status == 404 ? "This token is no longer available." : "Change not confirmed."
                manager = TokenManager(aiTimeline: ai, rows: nil, loading: false,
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
            AICompatibilitySettings(model: model)
            if let notice = model.integrations.notice { Text(notice).font(.footnote) }
        }
        .sheet(isPresented: Binding(get: { model.integrations.manager != nil }, set: { if !$0 { model.integrations.closeTokens() } })) {
            TokenManagerSheet(model: model)
        }
        .task { model.integrations.refreshAI(model: model) }
        .onDisappear { model.integrations.closeTokens() }
    }
}
/// The token manager. Inputs live only while it shows; leaving the app closes it and drops any secret.
struct TokenManagerSheet: View {
    let model: AppModel
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale
    @State private var name = ""
    @State private var scope = TokenScope.read
    @State private var password = ""
    @State private var copied: String?
    @State private var shown = false

    private var panel: IntegrationsPanel { model.integrations }

    var body: some View {
        NavigationStack {
            FerryForm {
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
            shown = panel.manager?.aiTimeline == nil
        }
        .onDisappear { clearInputs() }
    }

    private func clearInputs() { name = ""; password = ""; copied = nil }

    @ViewBuilder private func reveal(_ issued: IssuedToken) -> some View {
        Section("New token") {
            Text(verbatim: shown ? issued.secret : String(repeating: "•", count: 32))
                .font(.body.monospaced()).accessibilityLabel(shown ? Text(verbatim: issued.secret) : Text("Hidden token"))
            if panel.manager?.aiTimeline != nil { Button(shown ? "Hide token" : "Show token") { shown.toggle() } }
            Text(panel.manager?.aiTimeline != nil ? "Copy this token into your connector, not into chat. Ferry won’t show it again after you leave." : "Save this token now. Ferry won’t show it again. Anyone with a copy can use its permissions.").font(.footnote)
            Button("Copy token") { copy(issued.secret) }
            Button("Done") { copied = nil; panel.finishReveal() }
            if let copied { Text(copied).font(.footnote) }
        }
    }

    @ViewBuilder private func review(_ manager: TokenManager, action: TokenAction) -> some View {
        if action == .create && manager.aiTimeline == nil {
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
                Text("Checked only on this device. Not sent to Ferry.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            }
            Button("Cancel") { panel.cancelReview() }.disabled(manager.busy || manager.sent)
            Button(manager.title, role: action == .revoke ? .destructive : nil) {
                let typed = password
                password = ""
                panel.apply(model: model, name: name, scope: scope, password: typed)
            }
            .disabled(manager.busy || (action == .create && manager.aiTimeline == nil && name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                      || (model.localLock.enabled && password.isEmpty))
        }
    }

    private func description(_ manager: TokenManager, action: TokenAction) -> String {
        let target = manager.target.map { "\($0.name) · \($0.scope.label) · Ending in \($0.last4)\(own($0) ? "" : " · Issued by \($0.deviceName ?? "")")." } ?? ""
        return switch action {
        case .create: manager.aiTimeline != nil ? "Use this token in your AI connector to receive turns and reply in Agent." : "Choose the least access your integration needs."
        case .regenerate: "\(target) The current token will stop working. Update your integration with the new token."
        case .revoke: "\(target) This token will stop working. This cannot be undone."
        }
    }

    @ViewBuilder private func list(_ manager: TokenManager) -> some View {
        if manager.aiTimeline == nil { Section { ScopeHelp() } }
        if let rows = manager.rows, !rows.isEmpty {
            Section {
                ForEach(rows) { row in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(verbatim: row.name).font(.headline)
                        Text(verbatim: [row.scope.label, "Ending in \(row.last4)", own(row) ? "This device" : "Issued by \(row.deviceName ?? "")",
                                        row.lastUsed.map { "Last used \(TimeDisplay.text($0, in: timeZone, locale: locale))" } ?? "Never used"]
                            .joined(separator: " · ")).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                        HStack {
                            if own(row) && (manager.aiTimeline == nil || panel.ai?.enabled == true && panel.ai?.canOperate == true) {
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
            if let rows = manager.rows, manager.aiTimeline == nil || rows.isEmpty && panel.ai?.enabled == true && panel.ai?.canOperate == true {
                Button(manager.aiTimeline == nil ? "Generate API token" : "Generate AI token") { panel.review(.create) }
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
        }.font(.footnote).foregroundStyle(FerryTheme.secondaryText)
    }
}
