import Foundation
import Observation
import SwiftUI
import UIKit

/// Durations shared by message expiry and timeline auto-cleanup. The wire carries whole seconds,
/// 60 … 31 536 000 (1 minute – 365 days); every list offers the same presets in the same order.
nonisolated enum MessageExpiry {
    static let range = 60...31_536_000
    /// `5 minutes` · `1 hour` · `1 day` · `1 week`, between the off choice and `Custom…`.
    static let presets = [300, 3_600, 86_400, 604_800]
    static let off = "Don't expire"
    static let rangeMessage = "Choose between 1 minute and 365 days."

    nonisolated enum Unit: String, CaseIterable, Identifiable, Sendable {
        case minutes, hours, days
        var id: Self { self }
        var seconds: Int {
            switch self {
            case .minutes: 60
            case .hours: 3_600
            case .days: 86_400
            }
        }
        var title: String {
            switch self {
            case .minutes: "Minutes"
            case .hours: "Hours"
            case .days: "Days"
            }
        }
    }

    /// nil is the off choice.
    static func valid(_ seconds: Int?) -> Bool { seconds.map { range.contains($0) } ?? true }
    static func isCustom(_ seconds: Int?) -> Bool { seconds.map { !presets.contains($0) } ?? false }

    /// The stored local default: 0, or anything out of range, is `Don't expire`.
    static func stored(_ raw: Int) -> Int? { range.contains(raw) ? raw : nil }

    /// `5 minutes`, `1 hour`, `3 days`, `2 weeks`: the largest unit that divides the value exactly.
    static func label(_ seconds: Int?, off: String = MessageExpiry.off) -> String {
        guard let seconds else { return off }
        func count(_ n: Int, _ unit: String) -> String { n == 1 ? "1 \(unit)" : "\(n) \(unit)s" }
        if seconds % 604_800 == 0 { return count(seconds / 604_800, "week") }
        if seconds % 86_400 == 0 { return count(seconds / 86_400, "day") }
        if seconds % 3_600 == 0 { return count(seconds / 3_600, "hour") }
        return count(seconds / 60, "minute")
    }

    /// A setting, compactly: `5m`, `1h`, `3d`, `2w`. Weeks only for whole weeks, days from 1 day, hours from
    /// 1 hour, minutes below. A value the larger unit cannot show exactly (36 hours) uses the next smaller
    /// exact unit (`36h`), so a setting is never shown as a different duration.
    static func compact(_ seconds: Int) -> String {
        if seconds >= 86_400 && seconds % 604_800 == 0 { return "\(seconds / 604_800)w" }
        if seconds >= 86_400 && seconds % 86_400 == 0 { return "\(seconds / 86_400)d" }
        if seconds >= 3_600 && seconds % 3_600 == 0 { return "\(seconds / 3_600)h" }
        return "\(seconds / 60)m"
    }

    /// Time left until `expiresAt`, rounded down: `<1m`, `4m`, `23h`, `6d`. A due message keeps `<1m`
    /// until the server's recall removes it.
    static func remaining(until expiresAt: Date, now: Date) -> String {
        let left = expiresAt.timeIntervalSince(now)
        if left < 60 { return "<1m" }
        if left < 3_600 { return "\(Int(left / 60))m" }
        if left < 86_400 { return "\(Int(left / 3_600))h" }
        return "\(Int(min(left, 1e12) / 86_400))d"
    }

    /// Custom…: a whole, unsigned number of minutes, hours or days; nil outside 1 minute … 365 days.
    static func custom(_ amount: String, _ unit: Unit) -> Int? {
        let text = amount.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty, text.count <= 9, text.allSatisfy({ $0.isASCII && $0.isNumber }), let n = Int(text) else { return nil }
        let seconds = n * unit.seconds
        return range.contains(seconds) ? seconds : nil
    }

    /// The Custom… prefill: the largest of days, hours or minutes that shows the value exactly; empty minutes when off.
    static func split(_ seconds: Int?) -> (amount: String, unit: Unit) {
        guard let seconds, seconds > 0 else { return ("", .minutes) }
        if seconds % 86_400 == 0 { return (String(seconds / 86_400), .days) }
        if seconds % 3_600 == 0 { return (String(seconds / 3_600), .hours) }
        return (String(seconds / 60), .minutes)
    }

    /// A text send with an optional whole-second expiry.
    static func textBody(_ text: String, expiresIn: Int?, replyTo: String? = nil, replyGroup: Bool = false) throws -> Data {
        var body: [String: Any] = ["text": text]
        guard !replyGroup || replyTo != nil else { throw TransferIssue("Choose a message to reply to.") }
        if let replyTo {
            guard TimelineJSON.hex(replyTo) else { throw TransferIssue("The original message is unavailable.") }
            body["reply_to"] = replyTo
        }
        if replyGroup { body["reply_to_group"] = true }
        if let expiresIn { body["expires_in"] = try checked(expiresIn) }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func header(_ seconds: Int) throws -> String { String(try checked(seconds)) }

    private static func checked(_ seconds: Int) throws -> Int {
        guard range.contains(seconds) else { throw TransferIssue(rangeMessage) }
        return seconds
    }

    /// `expires_at` (RFC 3339). Display only: a malformed value shows no timer and never fails the row.
    static func instant(_ raw: String?) -> Date? {
        guard let raw else { return nil }
        return try? Date(raw.replacing(/\.\d+/, with: ""), strategy: .iso8601)
    }

    /// A server that predates expiring messages stores the message without one. Said once; never resent.
    static let ignored = "This Ferry server did not apply the expiry, so the last message was sent without one. "
        + "Update the server to send expiring messages."
}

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
