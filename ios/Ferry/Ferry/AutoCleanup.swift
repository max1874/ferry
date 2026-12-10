import Foundation
import SwiftUI

/// `GET /api/v1/timelines/{id}/retention`: the stored age (nil: Off) and, for a preview, how many live
/// messages in the timeline are already older than the age asked about.
nonisolated struct RetentionPreview: Equatable, Sendable {
    let current: Int?
    let affected: Int64?
}

nonisolated enum RetentionJSON {
    static func path(_ id: String) -> String { "/api/v1/timelines/\(id)/retention" }

    /// `0` on the wire is Off; any other value must be in range.
    static func seconds(_ raw: Int) throws -> Int? {
        if raw == 0 { return nil }
        guard MessageExpiry.range.contains(raw) else { throw FerryClient.ClientError.invalidResponse }
        return raw
    }

    static func preview(_ data: Data, asked: Int?) throws -> RetentionPreview {
        struct Reply: Decodable { let retention_seconds: Int; let affected: Int64? }
        guard let reply = try? JSONDecoder().decode(Reply.self, from: data) else { throw FerryClient.ClientError.invalidResponse }
        let current = try seconds(reply.retention_seconds)
        guard let asked else { return RetentionPreview(current: current, affected: nil) }
        guard MessageExpiry.range.contains(asked), let affected = reply.affected, affected >= 0 else {
            throw FerryClient.ClientError.invalidResponse
        }
        return RetentionPreview(current: current, affected: affected)
    }

    /// Exactly `seconds` and `expected_seconds`, with 0 for Off.
    static func body(seconds: Int?, expected: Int?) throws -> Data {
        guard MessageExpiry.valid(seconds), MessageExpiry.valid(expected) else { throw TransferIssue(MessageExpiry.rangeMessage) }
        return try JSONSerialization.data(withJSONObject: ["seconds": seconds ?? 0, "expected_seconds": expected ?? 0])
    }

    /// The stored value must be the one that was sent.
    static func saved(_ data: Data, sent: Int?) throws -> Int? {
        struct Reply: Decodable { let retention_seconds: Int }
        guard let reply = try? JSONDecoder().decode(Reply.self, from: data),
              try seconds(reply.retention_seconds) == sent else { throw FerryClient.ClientError.invalidResponse }
        return sent
    }
}

// Server-wide routes: the open timeline's scope never prefixes them.
extension FerryClient {
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview {
        guard ServerEndpoint.validTimelineID(id), MessageExpiry.valid(seconds) else { throw ClientError.invalidResponse }
        let query = seconds.map { [URLQueryItem(name: "seconds", value: String($0))] } ?? []
        let request = SmallJSON.request(endpoint.url(path: RetentionJSON.path(id), queryItems: query), method: "GET", token: token)
        return try RetentionJSON.preview(try await SmallJSON.exchange(request, session: session, expecting: 200), asked: seconds)
    }

    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int? {
        guard ServerEndpoint.validTimelineID(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: RetentionJSON.path(id)), method: "PUT", token: token,
                                        body: try RetentionJSON.body(seconds: seconds, expected: expected))
        return try RetentionJSON.saved(try await SmallJSON.exchange(request, session: session, expecting: 200), sent: seconds)
    }
}

/// One Auto-cleanup dialog for the open timeline. `current` is the value it showed once loaded: the write's
/// `expected_seconds`. A write in flight stays `.saving` until its reply, which is reported and never replayed.
nonisolated struct AutoCleanupReview: Identifiable, Equatable, Sendable {
    nonisolated enum Work: Equatable, Sendable { case reading, previewing, saving }

    static let changed = "Auto-cleanup was changed on another device. Review the current setting."
    /// A server without the retention routes answers a plain 404.
    static let unavailable = "Auto-cleanup is not available on this server. Check for a Ferry server update."

    let id = UUID()
    let timelineID: String
    let name: String
    var current: Int?
    var loaded = false
    var choice: Int?
    /// The preview's count of already-older messages: set only during the confirmation step.
    var affected: Int64?
    var working: Work?
    var error: String?

    init(timelineID: String, name: String) {
        self.timelineID = timelineID
        self.name = name
    }

    /// Turning it on or shortening it deletes already-old messages, so it is previewed and confirmed first.
    /// Lengthening or turning it off is written directly.
    static func needsPreview(_ choice: Int?, current: Int?) -> Bool {
        guard let choice else { return false }
        return current.map { choice < $0 } ?? true
    }

    static func menuTitle(_ seconds: Int?) -> String { seconds.map { "Auto-cleanup: \(MessageExpiry.compact($0))" } ?? "Auto-cleanup" }

    static func subtitle(_ timeline: String, _ seconds: Int?) -> String {
        seconds.map { "\(timeline) · Auto-cleanup \(MessageExpiry.compact($0))" } ?? timeline
    }

    var intro: String { "Automatically delete messages in “\(name)” after they reach this age. Applies to all devices." }

    var confirmTitle: String { current == nil ? "Turn on auto-cleanup" : "Change auto-cleanup" }

    static func confirmation(name: String, seconds: Int, affected: Int64) -> String {
        let older = switch affected {
        case 0: "No messages are older yet."
        case 1: "1 message is already older and will be deleted within a few seconds."
        default: "\(affected) messages are already older and will be deleted within a few seconds."
        }
        return "Messages in “\(name)” older than \(MessageExpiry.label(seconds)) will be deleted from all devices, "
            + "including favorites and tagged messages. \(older)"
    }
}

struct AutoCleanupView: View {
    let model: AppModel

    private var review: AutoCleanupReview? { model.autoCleanup }
    private var saving: Bool { review?.working == .saving }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let review {
                    if let affected = review.affected, let seconds = review.choice {
                        Section {
                            Text(verbatim: AutoCleanupReview.confirmation(name: review.name, seconds: seconds, affected: affected))
                        }
                    } else {
                        Section { Text(verbatim: review.intro) }
                        if review.loaded {
                            Section {
                                DurationRadioList(off: "Off", selection: Binding(get: { model.autoCleanup?.choice },
                                                                                 set: { model.chooseAutoCleanup($0) }),
                                                  customTitle: "Custom auto-cleanup", disabled: review.working != nil)
                            }
                        }
                    }
                    if let working = review.working {
                        switch working {
                        case .reading: ProgressView("Checking auto-cleanup…")
                        case .previewing: ProgressView("Checking messages…")
                        case .saving: ProgressView("Saving…")
                        }
                    }
                    if let error = review.error { Text(verbatim: error).foregroundStyle(FerryTheme.errorText) }
                    if !review.loaded && review.working == nil { Button("Try again") { model.reloadAutoCleanup() } }
                }
            }
            .navigationTitle("Auto-cleanup")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    // On the confirmation step Cancel returns to the choices; nothing was sent.
                    Button("Cancel") {
                        if review?.affected != nil { model.reviewAutoCleanupChoices() } else { model.closeAutoCleanup() }
                    }.disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    if let review, review.affected != nil {
                        Button(review.confirmTitle, role: .destructive) { model.confirmAutoCleanup() }
                            .tint(.red).disabled(review.working != nil)
                            .accessibilityIdentifier("confirm-auto-cleanup")
                    } else {
                        Button("Save") { model.saveAutoCleanup() }
                            .disabled(review?.loaded != true || review?.working != nil)
                            .accessibilityIdentifier("save-auto-cleanup")
                    }
                }
            }
        }
        .interactiveDismissDisabled(saving)
        .presentationDetents([.medium, .large])
    }
}
