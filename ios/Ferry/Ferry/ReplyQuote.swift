import SwiftUI

/// What `GET /api/v1/session` advertises for this join. Unknown (an older server or a failed probe) is off.
nonisolated struct ServerFeatures: Equatable, Sendable {
    /// `X-Ferry-Replies`: text sends and prompts accept `reply_to`; without it Reply is hidden.
    var replies = false
    /// `X-Ferry-Reply-Groups`: sends also accept `reply_to_group` and a quote may carry `group_count`; without it a
    /// file group's menu has no Reply.
    var replyGroups = false
    /// `X-Ferry-Sender-Photos`: devices can share a photo and messages may carry `sender_id`/`sender_photo`.
    var senderPhotos = false
    /// `X-Ferry-Sender-Names`: devices can share a display name and messages may carry `sender_display_name`.
    var senderNames = false

    init(replies: Bool = false, replyGroups: Bool = false, senderPhotos: Bool = false, senderNames: Bool = false) {
        self.replies = replies
        self.replyGroups = replyGroups
        self.senderPhotos = senderPhotos
        self.senderNames = senderNames
    }

    init(headers: HTTPURLResponse?) {
        replies = headers?.value(forHTTPHeaderField: "X-Ferry-Replies") == "1"
        replyGroups = headers?.value(forHTTPHeaderField: "X-Ferry-Reply-Groups") == "1"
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
    /// Set on a reply to a whole send (a file group): its live files now. Below two the group is gone and the
    /// quote is unavailable, as for a recalled original.
    let groupCount: Int64?

    private enum Keys: String, CodingKey { case id, available, sequence, kind, text, file, senderName = "sender_name", groupCount = "group_count" }

    /// A reference that could not be read at all.
    static let unavailable = ReplyRef()
    private init() {
        id = ""; live = false; sequence = 0; kind = nil; senderName = ""; text = nil; fileName = nil; fileType = nil; groupCount = nil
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
        groupCount = values.contains(.groupCount) ? ((try? values.decode(Int64.self, forKey: .groupCount)) ?? 0) : nil
        live = available && sequence > 0 && kind != nil && TimelineJSON.hex(id)
            && (groupCount == nil || (kind == .file && (groupCount ?? 0) >= 2))
    }

    /// The quote names a whole file group: its jump highlights the group, not the first file alone.
    var group: Bool { groupCount != nil }

    var sender: String { ReplyText.sender(name: senderName, agent: false) }
    var excerpt: String {
        ReplyText.excerpt(text: text, fileName: kind == .file ? fileName : nil, fileType: fileType, groupCount: groupCount)
    }
}

/// Display text for a quoted original, shared by the composer preview and a sent reply's quote, as on Web.
nonisolated enum ReplyText {
    static let unavailable = "Original message unavailable"

    static func sender(name: String, agent: Bool) -> String { agent ? "Agent" : name.isEmpty ? "Unknown device" : name }

    /// `groupCount`: a whole send, quoted through its first file, reads "3 files · first.mp3".
    static func excerpt(text: String?, fileName: String?, fileType: String?, groupCount: Int64? = nil) -> String {
        if let fileName, let groupCount { return "\(groupCount) files · \(fileName)" }
        if let fileName { return "\(fileName) · \(fileType ?? "")" }
        return text ?? ""
    }

    static func sender(_ message: MessagePayload) -> String { sender(name: message.senderName, agent: message.agent) }
    /// `group`: the number of files when the reply quotes the message's whole send; 0 for the message alone.
    static func excerpt(_ message: MessagePayload, group: Int = 0) -> String {
        excerpt(text: message.text, fileName: message.file?.name, fileType: message.file?.mediaType,
                groupCount: group > 0 ? Int64(group) : nil)
    }
}

/// What a file group's Reply quotes, as on Web: the group's first file (lowest sequence) stands for the whole send
/// of `count` files. Nil unless the members are at least two files of one canonical send.
nonisolated struct GroupReply: Equatable, Sendable {
    let first: MessagePayload
    let count: Int

    init?(_ members: [MessagePayload]) {
        let files = members.filter { $0.file != nil }
        guard files.count >= 2, let first = files.min(by: { $0.sequence < $1.sequence }), let batch = first.batchID,
              files.allSatisfy({ $0.batchID == batch }) else { return nil }
        self.first = first
        count = files.count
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
    /// The number of files when the reply quotes the original's whole send (`reply_to_group`); 0 for the message alone.
    var group = 0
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
                .accessibilityLabel(Text(verbatim: "Go to original \(ref.group ? "group" : "message") from \(ref.sender): \(String(ref.excerpt.prefix(80)))"))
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
                    Text(verbatim: ReplyText.excerpt(original, group: draft.group)).font(.caption).foregroundStyle(.secondary).lineLimit(2)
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
