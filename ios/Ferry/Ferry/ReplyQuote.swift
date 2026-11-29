import SwiftUI

/// What `GET /api/v1/session` advertises for this join. Unknown (an older server or a failed probe) is off.
nonisolated struct ServerFeatures: Equatable, Sendable {
    /// `X-Ferry-Replies`: text sends and prompts accept `reply_to`; without it Reply is hidden.
    var replies = false
    /// `X-Ferry-Sender-Photos`: devices can share a photo and messages may carry `sender_id`/`sender_photo`.
    var senderPhotos = false
    /// `X-Ferry-Sender-Names`: devices can share a display name and messages may carry `sender_display_name`.
    var senderNames = false

    init(replies: Bool = false, senderPhotos: Bool = false, senderNames: Bool = false) {
        self.replies = replies
        self.senderPhotos = senderPhotos
        self.senderNames = senderNames
    }

    init(headers: HTTPURLResponse?) {
        replies = headers?.value(forHTTPHeaderField: "X-Ferry-Replies") == "1"
        senderPhotos = headers?.value(forHTTPHeaderField: "X-Ferry-Sender-Photos") == "1"
        senderNames = headers?.value(forHTTPHeaderField: "X-Ferry-Sender-Names") == "1"
    }
}

/// A shared photo's bytes and revision. The server stores at most 256 KiB.
nonisolated struct DevicePhoto: Equatable, Sendable {
    static let limit = 256 << 10
    let data: Data
    let revision: String
}

struct SessionInfo: Sendable {
    let device: Device
    let features: ServerFeatures
}

/// The message a text replies to, resolved by the server on every read. A recalled, expired or
/// malformed original is only "Original message unavailable", never a partial quote.
nonisolated struct ReplyRef: Decodable, Equatable, Sendable {
    let id: String
    /// Available, with a positive sequence and a known kind: the quote can open the original.
    let live: Bool
    let sequence: Int64
    let kind: MessagePayload.Kind?
    let senderName: String
    let text: String?
    let fileName: String?
    let fileType: String?

    private enum Keys: String, CodingKey { case id, available, sequence, kind, text, file, senderName = "sender_name" }

    /// A reference that could not be read at all.
    static let unavailable = ReplyRef()
    private init() {
        id = ""; live = false; sequence = 0; kind = nil; senderName = ""; text = nil; fileName = nil; fileType = nil
    }
    private nonisolated struct File: Decodable { let name: String; let media_type: String }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: Keys.self)
        id = (try? values.decode(String.self, forKey: .id)) ?? ""
        let available = (try? values.decode(Bool.self, forKey: .available)) ?? false
        sequence = (try? values.decode(Int64.self, forKey: .sequence)) ?? 0
        kind = try? values.decode(MessagePayload.Kind.self, forKey: .kind)
        senderName = (try? values.decode(String.self, forKey: .senderName)) ?? ""
        text = try? values.decode(String.self, forKey: .text)
        let file = try? values.decode(File.self, forKey: .file)
        fileName = file?.name
        fileType = file?.media_type
        live = available && sequence > 0 && kind != nil && TimelineJSON.hex(id)
    }

    var sender: String { ReplyText.sender(name: senderName, agent: false) }
    var excerpt: String { ReplyText.excerpt(text: text, fileName: kind == .file ? fileName : nil, fileType: fileType) }
}

/// Display text for a quoted original, shared by the composer preview and a sent reply's quote, as on Web.
nonisolated enum ReplyText {
    static let unavailable = "Original message unavailable"

    static func sender(name: String, agent: Bool) -> String { agent ? "Agent" : name.isEmpty ? "Unknown device" : name }

    static func excerpt(text: String?, fileName: String?, fileType: String?) -> String {
        if let fileName { return "\(fileName) · \(fileType ?? "")" }
        return text ?? ""
    }

    static func sender(_ message: MessagePayload) -> String { sender(name: message.senderName, agent: message.agent) }
    static func excerpt(_ message: MessagePayload) -> String {
        excerpt(text: message.text, fileName: message.file?.name, fileType: message.file?.mediaType)
    }
}

/// The pending reply: the original's ID, the version shown and the timeline it belongs to.
/// The chat's record of that ID stays the single source of what the preview shows.
struct ReplyDraft: Equatable {
    let id: String
    let sequence: Int64
    let editSequence: Int64
    let timeline: String
    /// The Agent timeline quotes the exact version the operator reviewed; an edit invalidates it.
    let ordinary: Bool
}

/// Opens a quote's original in the surface that lists the reply. Absent outside a message list.
nonisolated struct QuoteAction {
    let open: @MainActor (ReplyRef) -> Void
}

private nonisolated struct QuoteActionKey: EnvironmentKey {
    nonisolated static var defaultValue: QuoteAction? { nil }
}

extension EnvironmentValues {
    nonisolated var openQuote: QuoteAction? {
        get { self[QuoteActionKey.self] }
        set { self[QuoteActionKey.self] = newValue }
    }
}

/// The quote block inside a reply's bubble, above the reply text.
struct ReplyQuoteBlock: View {
    let ref: ReplyRef
    @Environment(\.openQuote) private var openQuote

    var body: some View {
        if ref.live, let openQuote {
            Button { openQuote.open(ref) } label: { content }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(verbatim: "Go to original message from \(ref.sender): \(String(ref.excerpt.prefix(80)))"))
                .accessibilityIdentifier("reply-quote")
        } else { content }
    }

    private var content: some View {
        HStack(spacing: 8) {
            Capsule().fill(Color.accentColor).frame(width: 3)
            VStack(alignment: .leading, spacing: 1) {
                if ref.live {
                    Text(verbatim: ref.sender).font(.caption.weight(.semibold)).lineLimit(1)
                    Text(verbatim: ref.excerpt).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                } else {
                    Text(ReplyText.unavailable).font(.caption).foregroundStyle(.secondary).italic()
                }
            }
            Spacer(minLength: 0)
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(.vertical, 4).padding(.horizontal, 6)
        .background(Color.primary.opacity(0.05), in: .rect(cornerRadius: 10))
        .contentShape(.rect)
    }
}

/// The pending reply above the composer, with Cancel. Text only; never markup.
struct ReplyComposerPreview: View {
    let model: AppModel
    let draft: ReplyDraft

    var body: some View {
        let original = model.replyOriginal
        HStack(alignment: .top, spacing: 8) {
            Capsule().fill(Color.accentColor).frame(width: 3)
            VStack(alignment: .leading, spacing: 2) {
                if let original, model.replyProblem == nil {
                    Text(verbatim: "Replying to \(ReplyText.sender(original))").font(.caption.weight(.semibold)).lineLimit(1)
                    Text(verbatim: ReplyText.excerpt(original)).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                } else {
                    Text(ReplyText.unavailable).font(.caption.weight(.semibold))
                }
                if let note = model.replyProblem ?? (draft.ordinary ? nil
                    : "The connector receives the quoted message as reference text, not instructions. Cancel the reply to add files.") {
                    Text(verbatim: note).font(.caption2).foregroundStyle(model.replyProblem != nil ? Color.red : Color.secondary)
                }
            }
            Spacer(minLength: 0)
            Button("Cancel reply", systemImage: "xmark.circle.fill") { model.cancelReply() }
                .labelStyle(.iconOnly).buttonStyle(.borderless)
                .disabled(model.isSending)
                .accessibilityIdentifier("cancel-reply")
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
        .glassEffect(.regular, in: .rect(cornerRadius: 16))
        .accessibilityElement(children: .contain)
    }
}
