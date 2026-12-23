import Foundation
import Observation
import SwiftUI
import UIKit

// ---- Remaining time ------------------------------------------------------------------------------

/// One shared minute cadence for every visible expiry timer: the first badge on screen starts it,
/// the last one to leave stops it. Returning to the foreground reads the clock again at once.
@MainActor @Observable final class ExpiryTicker {
    static let shared = ExpiryTicker()
    private(set) var now = Date()
    @ObservationIgnored private var viewers = 0
    @ObservationIgnored private var task: Task<Void, Never>?
    var running: Bool { task != nil }

    func attach() {
        viewers += 1
        guard task == nil else { return }
        now = Date()
        task = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(60))
                guard !Task.isCancelled, let self else { return }
                self.now = Date()
            }
        }
    }

    func detach() {
        viewers = max(0, viewers - 1)
        guard viewers == 0 else { return }
        task?.cancel(); task = nil
    }

    /// After a suspension the sleeping cadence may be far behind the wall clock.
    func refresh() {
        let date = Date()
        if date.timeIntervalSince(now) >= 1 { now = date }
    }
}

/// The metadata line's timer and remaining time. It never hides the message: the server's recall does.
struct ExpiryBadge: View {
    let expiresAt: Date
    var ticker = ExpiryTicker.shared
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale

    var body: some View {
        let detail = "Expires at " + TimeDisplay.text(expiresAt, in: timeZone, locale: locale)
        HStack(spacing: 2) {
            Image(systemName: "timer")
            Text(verbatim: MessageExpiry.remaining(until: expiresAt, now: ticker.now)).monospacedDigit()
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: detail))
        .help(Text(verbatim: detail))
        .onAppear { ticker.attach() }
        .onDisappear { ticker.detach() }
        .onChange(of: scenePhase) { _, phase in if phase == .active { ticker.refresh() } }
    }
}

// ---- Composer --------------------------------------------------------------------------------------

enum ExpirySheet: String, Identifiable {
    case custom, changeDefault
    var id: Self { self }
}

/// The composer's timer, right of "+". The choice applies to the next send only; the chat presents its sheets.
struct ComposerExpiryMenu: View {
    let model: AppModel
    let disabled: Bool
    @Binding var sheet: ExpirySheet?

    var body: some View {
        let choice = model.expiryChoice
        Menu {
            Section("Message expiry") {
                option(nil, choice: choice)
                ForEach(MessageExpiry.presets, id: \.self) { seconds in option(seconds, choice: choice) }
                // Also when Custom… is already checked: tapping it edits the value.
                Toggle("Custom…", isOn: Binding(get: { MessageExpiry.isCustom(choice) }, set: { _ in sheet = .custom }))
            }
            Section {
                Button("Change default…") { sheet = .changeDefault }
                Text(verbatim: "Applies to your next send. Default: \(MessageExpiry.label(model.expiryDefault)).")
            }
        } label: {
            HStack(spacing: 3) {
                Image(systemName: "timer")
                if let choice { Text(verbatim: MessageExpiry.compact(choice)).font(.subheadline.weight(.semibold)).monospacedDigit() }
            }
            .modifier(AccentWhenSet(on: choice != nil))
        }
        .buttonStyle(.glass).controlSize(.large)
        .disabled(disabled)
        .accessibilityLabel("Message expiry")
        .accessibilityValue(Text(verbatim: MessageExpiry.label(choice)))
        .accessibilityIdentifier("message-expiry")
    }

    private func option(_ seconds: Int?, choice: Int?) -> some View {
        Toggle(MessageExpiry.label(seconds), isOn: Binding(get: { choice == seconds }, set: { _ in model.chooseExpiry(seconds) }))
    }
}

/// Off, the timer looks like the composer's other buttons; set, it takes the accent color.
private struct AccentWhenSet: ViewModifier {
    let on: Bool
    @ViewBuilder func body(content: Content) -> some View {
        if on { content.foregroundStyle(Color.accentColor) } else { content }
    }
}

/// `Custom…`: a whole number and a unit, 1 minute … 365 days.
struct CustomDurationSheet: View {
    let title: String
    let set: (Int) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var amount: String
    @State private var unit: MessageExpiry.Unit

    init(title: String, initial: Int?, set: @escaping (Int) -> Void) {
        self.title = title
        self.set = set
        let start = MessageExpiry.split(initial)
        _amount = State(initialValue: start.amount)
        _unit = State(initialValue: start.unit)
    }

    private var seconds: Int? { MessageExpiry.custom(amount, unit) }

    var body: some View {
        NavigationStack {
            FerryForm {
                Section {
                    HStack {
                        TextField("Number", text: $amount).keyboardType(.numberPad)
                            .accessibilityIdentifier("custom-duration-amount")
                        Picker("Unit", selection: $unit) {
                            ForEach(MessageExpiry.Unit.allCases) { unit in Text(verbatim: unit.title).tag(unit) }
                        }
                        .labelsHidden().pickerStyle(.menu)
                    }
                } footer: {
                    if seconds == nil && !amount.isEmpty { Text(verbatim: MessageExpiry.rangeMessage).foregroundStyle(FerryTheme.errorText) }
                }
            }
            .onChange(of: amount) { _, typed in
                // Digits only, as on Android: no sign, no decimals, at most nine of them.
                let digits = String(typed.filter { $0.isASCII && $0.isNumber }.prefix(9))
                if digits != typed { amount = digits }
            }
            .navigationTitle(Text(verbatim: title))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Set") {
                        guard let seconds else { return }
                        set(seconds); dismiss()
                    }.disabled(seconds == nil)
                }
            }
        }
        .presentationDetents([.medium])
    }
}

/// The off choice, the presets and `Custom…` as a radio list. Custom… opens the number-and-unit dialog.
struct DurationRadioList: View {
    let off: String
    @Binding var selection: Int?
    let customTitle: String
    var disabled = false
    @State private var customizing = false

    var body: some View {
        row(off, selected: selection == nil) { selection = nil }
        ForEach(MessageExpiry.presets, id: \.self) { seconds in
            row(MessageExpiry.label(seconds), selected: selection == seconds) { selection = seconds }
        }
        let custom = MessageExpiry.isCustom(selection)
        row("Custom…", detail: custom ? MessageExpiry.label(selection) : nil, selected: custom) { customizing = true }
            .sheet(isPresented: $customizing) {
                CustomDurationSheet(title: customTitle, initial: selection) { selection = $0 }
            }
    }

    private func row(_ title: String, detail: String? = nil, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(verbatim: title)
                Spacer(minLength: 8)
                if let detail { Text(verbatim: detail).foregroundStyle(FerryTheme.secondaryText) }
                if selected { Image(systemName: "checkmark").foregroundStyle(.tint).accessibilityHidden(true) }
            }.contentShape(.rect)
        }
        .foregroundStyle(.primary)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .disabled(disabled)
    }
}

/// `Change default…`: the same list. Save keeps it on this installation only.
struct ExpiryDefaultSheet: View {
    let save: (Int?) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var choice: Int?

    init(initial: Int?, save: @escaping (Int?) -> Void) {
        self.save = save
        _choice = State(initialValue: initial)
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                Section { DurationRadioList(off: MessageExpiry.off, selection: $choice, customTitle: "Custom expiry") }
            }
            .navigationTitle("Default message expiry")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Save") { save(choice); dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }
}
