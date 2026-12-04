import SwiftUI

struct AICompatibilitySettings: View {
    let model: AppModel
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        let panel = model.integrations
        VStack(alignment: .leading, spacing: 8) {
            Divider()
            Text("Agent timeline").font(.headline).accessibilityAddTraits(.isHeader)
            Text("Allow a connector on the shared Agent timeline. Enabling this won’t issue a token or send a prompt.").font(.footnote)
            if !panel.aiSupported {
                Text("AI compatibility is not available on this server.").font(.footnote)
            } else {
                Toggle("AI compatibility", isOn: Binding(get: { panel.ai?.enabled == true },
                    set: { panel.refreshAI(model: model, enabled: $0) }))
                    .disabled(panel.ai?.canOperate != true || panel.aiBusy)
                Text(status(panel)).font(.footnote).accessibilityAddTraits(.updatesFrequently)
                HStack(spacing: 16) {
                    if let ai = panel.ai, !ai.timelineID.isEmpty, let exists = panel.aiTokenExists,
                       exists || ai.enabled && ai.canOperate {
                        Button(exists ? "Manage AI token" : "Generate AI token") { panel.openTokens(model: model, aiTimeline: ai.timelineID) }
                            .disabled(panel.aiBusy)
                    }
                    if let ai = panel.ai, ai.enabled, model.timelines.contains(where: { $0.id == ai.timelineID }) {
                        Button("Open " + ai.timelineName) { dismiss(); model.openAgent(ai) }.disabled(panel.aiBusy)
                    }
                    if model.currentDevice != nil {
                        Button("Refresh status") { panel.refreshAI(model: model) }.disabled(panel.aiBusy)
                    }
                }.buttonStyle(.borderless)
            }
        }
    }
    private func status(_ panel: IntegrationsPanel) -> String {
        if panel.aiBusy { return "Updating…" }
        guard let ai = panel.ai else {
            return panel.aiError ?? (model.currentDevice != nil ? "Checking AI compatibility…" : "Connect to a server to manage AI compatibility.")
        }
        return (ai.enabled ? "\(ai.timelineName) · Connector \(ai.online ? "online" : "offline")" : "Off") +
            (ai.canOperate ? "" : " · Use an authorized device to change this setting.")
    }
}
