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
    /// Whether this device owns the AI token for the bound timeline; nil until known.
    private(set) var aiTokenOwned: Bool?
    private(set) var manager: TokenManager?
    private(set) var notice: String?
    private var aiJob: Task<Void, Never>?
    private var tokenJob: Task<Void, Never>?

    func reset() {
        aiJob?.cancel(); aiJob = nil; tokenJob?.cancel(); tokenJob = nil
        ai = nil; aiSupported = true; aiBusy = false; aiError = nil; aiTokenOwned = nil; manager = nil; notice = nil
    }

    /// Read the AI binding (or write it against the reviewed revision), then whether this device owns its token.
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
                ai = status; aiSupported = true; aiBusy = false; aiTokenOwned = nil
                // The catalog lists the managed timeline only while it is enabled.
                if enabled != nil { model.loadTimelines() }
                guard !status.timelineID.isEmpty else { return }
                let tokens = try? await model.settingsRequest { try await $0.integrations(endpoint: $1, token: $2) }
                guard session == model.sessionID, ai?.timelineID == status.timelineID else { return }
                aiTokenOwned = tokens.map { $0.contains { $0.scope == .ai && $0.timelineID == status.timelineID } }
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
                manager?.status = rows.isEmpty ? (ai != nil ? "No AI token on this device." : "No API tokens yet.") : nil
                if ai != nil { aiTokenOwned = !rows.isEmpty }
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
                    if ai != nil { aiTokenOwned = !remaining.isEmpty }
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
                    let row = issued.token
                    guard !(action == .create && rows.contains { $0.id == row.id }), action == .create || row.id == target?.id,
                          row.name == expectedName, row.scope == expectedScope, ai == nil || row.timelineID == ai else {
                        throw TransferIssue("Unexpected token.")
                    }
                    manager = TokenManager(aiTimeline: ai, rows: rows.filter { $0.id != row.id } + [row], loading: false, issued: issued)
                    if ai != nil { aiTokenOwned = true }
                }
            } catch {
                guard session == model.sessionID, manager?.id == id else { return }
                let api = error as? FerryAPIError
                let known: String? = if api?.code == "ai_bridge_exists" {
                    "An AI token already exists. Refresh the list. If it isn’t listed, manage it on the device that generated it."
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

/// Settings → Integrations rows: API tokens, then AI compatibility.
struct IntegrationsSettings: View {
    let model: AppModel
    let openAgent: (LocalAIStatus) -> Void

    var body: some View {
        let panel = model.integrations
        let connected = model.currentDevice != nil
        VStack(alignment: .leading, spacing: 8) {
            Text("API tokens").font(.headline).accessibilityAddTraits(.isHeader)
            Text("Give apps access to shared timelines. Manage tokens on the issuing device.").font(.footnote).foregroundStyle(.secondary)
            Button("Manage API tokens") { panel.openTokens(model: model) }.disabled(!connected)
        }.buttonStyle(.borderless)
        VStack(alignment: .leading, spacing: 8) {
            Text("Agent timeline").font(.headline).accessibilityAddTraits(.isHeader)
            Text("Allow a connector on the shared Agent timeline. Enabling this won’t issue a token or send a prompt.")
                .font(.footnote).foregroundStyle(.secondary)
            if !panel.aiSupported {
                Text("AI compatibility is not available on this server.").font(.footnote)
            } else {
                // The switch shows the confirmed server state; a write changes it only on confirmation.
                Toggle("AI compatibility", isOn: Binding(get: { panel.ai?.enabled == true },
                                                         set: { panel.refreshAI(model: model, enabled: $0) }))
                    .disabled(panel.ai?.canOperate != true || panel.aiBusy)
                HStack(spacing: 6) {
                    // A soft green or red dot beside a confirmed online/offline connector; the text still says which.
                    if !panel.aiBusy, let ai = panel.ai, ai.enabled {
                        Circle().fill(ai.online ? Self.connectorOnline : Self.connectorOffline)
                            .frame(width: 8, height: 8).accessibilityHidden(true)
                    }
                    Text(status(panel, connected: connected)).font(.footnote).accessibilityAddTraits(.updatesFrequently)
                }
                aiButtons(panel, connected: connected)
            }
            if let notice = panel.notice { Text(notice).font(.footnote) }
        }.buttonStyle(.borderless)
    }

    /// The same soft green and red as the Web and Android Settings.
    private static let connectorOnline = Color(red: 0x6F / 255, green: 0xCF / 255, blue: 0x97 / 255)
    private static let connectorOffline = Color(red: 0xF2 / 255, green: 0x8B / 255, blue: 0x82 / 255)

    private func status(_ panel: IntegrationsPanel, connected: Bool) -> String {
        if panel.aiBusy { return "Updating…" }
        guard let ai = panel.ai else {
            return panel.aiError ?? (connected ? "Checking AI compatibility…" : "Connect to a server to manage AI compatibility.")
        }
        return (ai.enabled ? "\(ai.timelineName) · Connector \(ai.online ? "online" : "offline")" : "Off")
            + (ai.canOperate ? "" : " · Use an authorized device to change this setting.")
    }

    @ViewBuilder private func aiButtons(_ panel: IntegrationsPanel, connected: Bool) -> some View {
        let bound = panel.ai.flatMap { $0.timelineID.isEmpty ? nil : $0 }
        let binding = bound.flatMap { $0.enabled && $0.canOperate ? $0 : nil }
        HStack(spacing: 16) {
            if let bound, let owned = panel.aiTokenOwned, binding != nil || owned {
                Button(owned ? "Manage AI token" : "Generate AI token") { panel.openTokens(model: model, aiTimeline: bound.timelineID) }
                    .disabled(panel.aiBusy)
            }
            if let ai = panel.ai, ai.enabled, model.timelines.contains(where: { $0.id == ai.timelineID }) {
                Button("Open \(ai.timelineName)") { openAgent(ai) }.disabled(panel.aiBusy)
            }
            if connected {
                Button("Refresh status") { panel.refreshAI(model: model); model.loadTimelines() }.disabled(panel.aiBusy)
            }
        }
    }
}

/// The token manager. Inputs live only while it shows; leaving the app closes it and drops any secret.
struct TokenManagerSheet: View {
    let model: AppModel
    @State private var name = ""
    @State private var scope = TokenScope.read
    @State private var password = ""
    @State private var shown = false
    @State private var copied: String?

    private var panel: IntegrationsPanel { model.integrations }

    var body: some View {
        NavigationStack {
            Form {
                if let manager = panel.manager {
                    if let issued = manager.issued { reveal(issued, ai: manager.aiTimeline != nil) }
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
            // An AI token starts masked; an API token is shown once.
            shown = panel.manager?.aiTimeline == nil; copied = nil
        }
        .onDisappear { clearInputs() }
    }

    private func clearInputs() { name = ""; password = ""; copied = nil }

    @ViewBuilder private func reveal(_ issued: IssuedToken, ai: Bool) -> some View {
        Section("New token") {
            Text(verbatim: shown ? issued.secret : String(repeating: "•", count: 24))
                .font(.body.monospaced()).accessibilityLabel(shown ? Text(verbatim: issued.secret) : Text("Token hidden"))
            Text(ai ? "Copy this token into your connector, not into chat. Ferry won’t show it again after you leave."
                 : "Save this token now. Ferry won’t show it again. Anyone with a copy can use its permissions.").font(.footnote)
            if ai { Button(shown ? "Hide token" : "Show token") { shown.toggle() } }
            Button("Copy token") { copy(issued.secret) }
            Button("Done") { copied = nil; panel.finishReveal() }
            if let copied { Text(copied).font(.footnote) }
        }
    }

    @ViewBuilder private func review(_ manager: TokenManager, action: TokenAction) -> some View {
        let ai = manager.aiTimeline != nil
        if action == .create && !ai {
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
            .disabled(manager.busy || (action == .create && !ai && name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                      || (model.localLock.enabled && password.isEmpty))
        }
    }

    private func description(_ manager: TokenManager, action: TokenAction) -> String {
        let ai = manager.aiTimeline != nil
        let target = manager.target.map { "\($0.name) · \($0.scope.label) · Ending in \($0.last4)." } ?? ""
        return switch action {
        case .create: ai ? "Use this token in your AI connector to receive turns and reply in Agent." : "Choose the least access your integration needs."
        case .regenerate: "\(target) The current token will stop working. Update \(ai ? "your connector" : "your integration") with the new token."
        case .revoke: "\(target) This token will stop working. This cannot be undone."
        }
    }

    @ViewBuilder private func list(_ manager: TokenManager) -> some View {
        let ai = manager.aiTimeline != nil
        if !ai { Section { ScopeHelp() } }
        if let rows = manager.rows, !rows.isEmpty {
            Section {
                ForEach(rows) { row in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(verbatim: row.name).font(.headline)
                        Text(verbatim: "\(row.scope.label) · Ending in \(row.last4)").font(.footnote).foregroundStyle(.secondary)
                        HStack {
                            let canRegenerate = !ai || panel.ai.map { $0.enabled && $0.canOperate && $0.timelineID == row.timelineID } == true
                            Button("Regenerate") { panel.review(.regenerate, target: row) }.disabled(!canRegenerate)
                                .accessibilityLabel(Text(verbatim: "Regenerate \(row.name) ending in \(row.last4)"))
                            Spacer()
                            Button("Revoke", role: .destructive) { panel.review(.revoke, target: row) }
                                .accessibilityLabel(Text(verbatim: "Revoke \(row.name) ending in \(row.last4)"))
                        }.buttonStyle(.borderless)
                    }
                }
            }
        }
        Section {
            if let rows = manager.rows, !ai || (rows.isEmpty && panel.ai.map { $0.enabled && $0.canOperate } == true) {
                Button(ai ? "Generate AI token" : "Generate API token") { panel.review(.create) }
            }
            Button("Refresh list") { panel.loadTokens(model: model) }.disabled(manager.loading)
        }
    }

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
            Text("Read and write can also post text and files, edit text, add or remove shared favorites, and recall individual messages.")
            Text("Neither scope can manage devices, settings or timelines, or issue download tickets.")
        }.font(.footnote).foregroundStyle(.secondary)
    }
}
