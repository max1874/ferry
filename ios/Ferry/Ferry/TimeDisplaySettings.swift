import SwiftUI

/// Native grouped rows under Profile & appearance. Draft/expected belong to this screen; background
/// refreshes update shared display state only and never silently approve a different CAS baseline.
struct TimeDisplaySettings: View {
    let model: AppModel
    var prefs = LocalPreferences()
    @Environment(\.scenePhase) private var scenePhase
    @State private var draft = "UTC"
    @State private var expected: String?
    @State private var hasDraft = false
    @State private var feedback: String?
    @State private var operation: Task<Void, Never>?
    @State private var ticket = UUID()

    private var state: ServerTimeZoneState { model.serverTimeZone }
    private var canRead: Bool { model.currentDevice != nil && model.isActive && !model.localLock.locked }
    private var changedElsewhere: Bool {
        guard let expected, let current = state.identifier else { return false }
        return expected != current
    }
    private var serverDraft: Binding<String> {
        Binding(get: { draft }, set: { draft = $0; hasDraft = true; feedback = nil })
    }
    private var custom: Binding<Bool> {
        Binding(get: { prefs.customTimeZone }, set: { enabled in
            // Persist the selected IANA name when opting in, even if it began as the OS default.
            if enabled {
                prefs.deviceTimeZone = TimeDisplay.zone(prefs.deviceTimeZone) == nil
                    ? TimeDisplay.initialDeviceIdentifier : prefs.deviceTimeZone
            }
            prefs.customTimeZone = enabled
        })
    }

    var body: some View {
        Section {
            NavigationLink {
                TimeZoneChoices(title: "Default timezone", selection: serverDraft)
            } label: {
                LabeledContent {
                    Text(verbatim: TimeDisplay.label(hasDraft ? draft : state.displayIdentifier)).foregroundStyle(.secondary)
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Default timezone")
                        Text("Server").font(.caption).foregroundStyle(FerryTheme.secondaryText)
                    }
                }
            }
            .disabled(!canRead || expected == nil || state.writing || operation != nil || state.availability != .supported)
            .accessibilityIdentifier("time-zone-default")

            if canRead {
                Button("Save", action: save)
                    .disabled(operation != nil || state.writing || expected == nil || draft == expected ||
                              changedElsewhere || TimeDisplay.zone(draft) == nil || state.availability != .supported ||
                              model.phase != .connected)
                    .accessibilityIdentifier("time-zone-save")
                if operation != nil { ProgressView().accessibilityLabel("Checking timezone settings") }
                if changedElsewhere {
                    Text(verbatim: "The server default changed to \(TimeDisplay.label(state.displayIdentifier)). Review it before saving.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
                if expected == nil || changedElsewhere || state.issue != nil {
                    Button("Review current default") { read(review: true) }
                        .disabled(operation != nil || state.writing)
                        .accessibilityIdentifier("time-zone-refresh")
                }
            } else {
                Text("Connect to a server to manage its default timezone.").font(.footnote)
            }
            if let feedback {
                Text(verbatim: feedback).font(.footnote).accessibilityAddTraits(.updatesFrequently)
                    .accessibilityIdentifier("time-zone-feedback")
            }
            if let notice = state.notice {
                Text(verbatim: notice).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    .accessibilityIdentifier("time-zone-server-notice")
            }

            Toggle("Use a custom time zone on this device", isOn: custom)
                .accessibilityIdentifier("time-zone-custom")
            if prefs.customTimeZone {
                NavigationLink {
                    TimeZoneChoices(title: "Device time zone", selection: prefs.$deviceTimeZone)
                } label: {
                    LabeledContent("Device time zone", value: TimeDisplay.label(prefs.deviceTimeZone))
                }
                .accessibilityIdentifier("time-zone-device")
                if TimeDisplay.zone(prefs.deviceTimeZone) == nil {
                    Text("This device time zone is not recognized. Times are shown in UTC. Choose a time zone from the list.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
            } else if state.identifier != nil, TimeDisplay.zone(state.displayIdentifier) != nil {
                Text(verbatim: "Using server default: \(TimeDisplay.label(state.displayIdentifier)).")
                    .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    .accessibilityIdentifier("time-zone-effective")
            } else {
                Text("Using UTC until a supported server default is available.")
                    .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    .accessibilityIdentifier("time-zone-effective")
            }
        } header: {
            SettingsSectionHeader(title: "Time display", scope: nil)
        } footer: {
            Text(verbatim: TimeDisplay.explanation)
        }
        .onAppear { opened() }
        .onDisappear { retire() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { opened() }
            else { retire() }
        }
    }

    private func opened() {
        guard canRead else { return }
        if expected == nil { read(review: hasDraft) }
        else { model.refreshTimeZone(force: true) }
    }

    private func retire() {
        ticket = UUID()
        operation?.cancel(); operation = nil
    }

    private func current(_ request: UUID, session: UUID) -> Bool {
        request == ticket && session == model.sessionID && canRead && !Task.isCancelled
    }

    private func read(review: Bool) {
        guard canRead, operation == nil, !state.writing else { return }
        let request = UUID(), session = model.sessionID
        ticket = request
        operation = Task {
            defer { if ticket == request { operation = nil } }
            do {
                let value = try await model.readTimeZone()
                guard current(request, session: session) else { return }
                if !hasDraft { draft = value; hasDraft = true }
                expected = value
                feedback = review ? "Current server default: \(TimeDisplay.label(value)). Review your choice before saving." : nil
            } catch {
                guard current(request, session: session) else { return }
                expected = nil
                feedback = state.availability == .unavailable ? nil : "Could not read the server default. Check the connection and review it again."
            }
        }
    }

    private func save() {
        guard canRead, let expected, expected == state.identifier, expected != draft,
              operation == nil, !state.writing, model.phase == .connected else { return }
        let desired = draft, request = UUID(), session = model.sessionID
        ticket = request; feedback = nil
        operation = Task {
            defer { if ticket == request { operation = nil } }
            do {
                let saved = try await model.saveTimeZone(desired, expected: expected)
                guard current(request, session: session) else { return }
                self.expected = saved
                feedback = "Default timezone saved. Devices using the server default will follow it."
            } catch {
                guard current(request, session: session) else { return }
                self.expected = nil
                if let api = error as? FerryAPIError, api.status == 409, api.code == "time_zone_changed" {
                    do {
                        let latest = try await model.readTimeZone()
                        guard current(request, session: session) else { return }
                        self.expected = latest
                        feedback = "The server default changed to \(TimeDisplay.label(latest)). Your choice was kept. Review it, then save again."
                    } catch {
                        guard current(request, session: session) else { return }
                        feedback = "The server default changed. Your choice was kept. Review the current default before saving again."
                    }
                } else {
                    feedback = "Change not confirmed. Review the current default before saving again."
                }
            }
        }
    }
}

/// A searchable native radio picker. The selected value stays in the list while searching, so its tag
/// remains valid and a search never changes the preference by itself.
private struct TimeZoneChoices: View {
    let title: String
    @Binding var selection: String
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private var matches: [String] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return TimeDisplay.identifiers.filter {
            needle.isEmpty || $0.localizedStandardContains(needle) ||
                TimeDisplay.label($0).localizedStandardContains(needle)
        }
    }

    private var choices: [String] {
        let found = matches
        return found.contains(selection) ? found : [selection] + found
    }

    var body: some View {
        FerryForm {
            Section {
                Picker(title, selection: $selection) {
                    ForEach(choices, id: \.self) { identifier in
                        Text(verbatim: TimeDisplay.label(identifier))
                            .tag(identifier)
                            .disabled(TimeDisplay.zone(identifier) == nil)
                            .accessibilityIdentifier("time-zone-option:" + identifier)
                    }
                }
                .pickerStyle(.inline).labelsHidden()
                if matches.isEmpty { Text("No time zones match your search. Your current selection is shown above.").font(.footnote) }
            } footer: {
                Text("Choose a region or city. Daylight saving time is handled automatically.")
            }
        }
        .navigationTitle(Text(verbatim: title))
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $query, prompt: "Search time zones")
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .onChange(of: selection) { dismiss() }
    }
}
