import SwiftUI

/// Native local-preference rows under Profile & appearance; no server connection is needed.
struct TimeDisplaySettings: View {
    var prefs = LocalPreferences()
    @Environment(\.timeZone) private var timeZone

    private var custom: Binding<Bool> {
        Binding(get: { prefs.customTimeZone }, set: { enabled in
            // Seed only the first choice; an unsupported saved identifier must survive OS changes.
            if enabled && prefs.deviceTimeZone.isEmpty {
                prefs.deviceTimeZone = TimeDisplay.initialDeviceIdentifier
            }
            prefs.customTimeZone = enabled
        })
    }

    var body: some View {
        Section {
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
                    Text(verbatim: "This device time zone is not recognized. Times are shown in the device's time zone (\(TimeDisplay.label(timeZone.identifier))). Choose a time zone from the list.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                        .accessibilityIdentifier("time-zone-device-notice")
                }
            } else {
                Text(verbatim: "Using device time zone: \(TimeDisplay.label(timeZone.identifier)).")
                    .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    .accessibilityIdentifier("time-zone-effective")
            }
        } header: {
            SettingsSectionHeader(title: "Time display", scope: "This device")
        } footer: {
            Text(verbatim: TimeDisplay.explanation)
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
