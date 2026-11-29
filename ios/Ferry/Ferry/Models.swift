import Foundation
import UniformTypeIdentifiers

struct Device: Codable, Equatable, Sendable {
    let id: String
    let name: String
    let createdAt: String

    enum CodingKeys: String, CodingKey { case id, name, createdAt = "created_at" }
}

nonisolated struct FileInfo: Codable, Equatable, Sendable {
    let name: String
    let mediaType: String
    let size: Int64
    let downloadURL: String

    enum CodingKeys: String, CodingKey {
        case name, size
        case mediaType = "media_type"
        case downloadURL = "download_url"
    }
}

/// One one-shot choice on a connector reply. callback_data is opaque: never a prompt, command or URL.
nonisolated struct ReplyChoice: Equatable, Hashable, Sendable {
    let text: String
    let callbackData: String
}

nonisolated struct MessagePayload: Codable, Equatable, Identifiable, Sendable {
    enum Kind: String, Codable, Sendable { case text, file }

    let id: String
    let sequence: Int64
    let kind: Kind
    let senderName: String
    let senderKind: String?
    let createdAt: String
    let isCurrentDevice: Bool
    let text: String?
    let file: FileInfo?
    let batchID: String?
    /// Text edits, or a connector's menu change on an agent file result. Zero when never edited.
    let editSequence: Int64
    let editedBy: String?
    /// Ferry recorded this as a connector result. Only such rows may carry a reply menu.
    let agent: Bool
    /// The validated one-shot menu of a connector result. A malformed menu is nil: plain output, never partial buttons.
    let replyMarkup: [[ReplyChoice]]?
    /// When the server recalls this message; nil when it does not expire. Edits never change it.
    let expiresAt: Date?
    /// Tag IDs as this row was read, sorted. Absent means none. Shown tags come from `TagStore`, never from here.
    let tags: [String]
    /// The original this text replies to, resolved by the server on every read; nil when it is not a reply.
    let replyTo: ReplyRef?
    /// The joined device that sent it; absent for connector results and older rows. A malformed value is absent.
    let senderID: String?
    /// The sender's current shared photo revision, read with the message; nil without a photo.
    let senderPhoto: String?
    /// The sender's current shared display name, read with the message; nil without one. Never replaces `senderName`.
    let senderDisplayName: String?

    // Read only; kept out of `CodingKeys` so encoding stays unchanged.
    private enum AgentKeys: String, CodingKey { case agent, replyMarkup = "reply_markup" }
    private enum ExpiryKeys: String, CodingKey { case expiresAt = "expires_at" }
    private enum TagKeys: String, CodingKey { case tags }
    private enum ReplyKeys: String, CodingKey { case replyTo = "reply_to" }
    private enum SenderKeys: String, CodingKey { case senderID = "sender_id", senderPhoto = "sender_photo", senderDisplayName = "sender_display_name" }
    private nonisolated struct WireMarkup: Decodable {
        nonisolated struct Choice: Decodable { let text: String; let callback_data: String }
        let inline_keyboard: [[Choice]]
    }

    /// At most 8 rows of 1–4 choices, 16 in total, each nonblank with a unique opaque ID.
    private static func validMarkup(_ wire: WireMarkup) -> [[ReplyChoice]]? {
        let rows = wire.inline_keyboard
        guard (1...8).contains(rows.count) else { return nil }
        var seen = Set<String>()
        for row in rows {
            guard (1...4).contains(row.count), seen.count + row.count <= 16 else { return nil }
            for choice in row {
                guard !choice.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, TimelineJSON.hex(choice.callback_data),
                      seen.insert(choice.callback_data).inserted else { return nil }
            }
        }
        return rows.map { $0.map { ReplyChoice(text: $0.text, callbackData: $0.callback_data) } }
    }

    enum CodingKeys: String, CodingKey {
        case id, sequence, kind, text, file
        case batchID = "batch_id", editSequence = "edit_sequence", editedBy = "edited_by"
        case senderName = "sender_name", senderKind = "sender_kind"
        case createdAt = "created_at"
        case isCurrentDevice = "is_current_device"
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        id = try values.decode(String.self, forKey: .id)
        sequence = try values.decode(Int64.self, forKey: .sequence)
        kind = try values.decode(Kind.self, forKey: .kind)
        senderName = try values.decode(String.self, forKey: .senderName)
        senderKind = try values.decodeIfPresent(String.self, forKey: .senderKind)
        createdAt = try values.decode(String.self, forKey: .createdAt)
        isCurrentDevice = try values.decodeIfPresent(Bool.self, forKey: .isCurrentDevice) ?? false
        text = try values.decodeIfPresent(String.self, forKey: .text)
        file = try values.decodeIfPresent(FileInfo.self, forKey: .file)
        batchID = try values.decodeIfPresent(String.self, forKey: .batchID)
        editSequence = try values.decodeIfPresent(Int64.self, forKey: .editSequence) ?? 0
        editedBy = try values.decodeIfPresent(String.self, forKey: .editedBy)
        guard kind == .text ? text != nil && file == nil : file != nil && text == nil else {
            throw DecodingError.dataCorrupted(.init(codingPath: values.codingPath, debugDescription: "Message payload does not match kind"))
        }
        let marks = try decoder.container(keyedBy: AgentKeys.self)
        // Present only as `true`. A menu without the server's agent marker is a protocol error.
        if marks.contains(.agent) {
            guard try marks.decode(Bool.self, forKey: .agent) else {
                throw DecodingError.dataCorruptedError(forKey: .agent, in: marks, debugDescription: "Invalid agent marker")
            }
            agent = true
        } else { agent = false }
        guard agent || !marks.contains(.replyMarkup) else {
            throw DecodingError.dataCorruptedError(forKey: .replyMarkup, in: marks, debugDescription: "Reply menu without an agent result")
        }
        replyMarkup = agent ? (try? marks.decode(WireMarkup.self, forKey: .replyMarkup)).flatMap(Self.validMarkup) : nil
        let expiry = try decoder.container(keyedBy: ExpiryKeys.self)
        expiresAt = MessageExpiry.instant(try? expiry.decodeIfPresent(String.self, forKey: .expiresAt))
        let labels = try decoder.container(keyedBy: TagKeys.self)
        tags = try labels.decodeIfPresent([String].self, forKey: .tags) ?? []
        guard TagJSON.validList(tags) else {
            throw DecodingError.dataCorruptedError(forKey: .tags, in: labels, debugDescription: "Invalid tag list")
        }
        // A present but unreadable reference still marks a reply: it shows as unavailable, never as plain text.
        let reply = try decoder.container(keyedBy: ReplyKeys.self)
        if reply.contains(.replyTo), (try? reply.decodeNil(forKey: .replyTo)) != true {
            replyTo = (try? reply.decode(ReplyRef.self, forKey: .replyTo)) ?? ReplyRef.unavailable
        } else { replyTo = nil }
        // Display only: a missing or malformed identity falls back to the name and the initial.
        let sender = try decoder.container(keyedBy: SenderKeys.self)
        senderID = (try? sender.decodeIfPresent(String.self, forKey: .senderID)).flatMap { TimelineJSON.hex($0) ? $0 : nil }
        senderPhoto = (try? sender.decodeIfPresent(String.self, forKey: .senderPhoto))
            .flatMap { $0.wholeMatch(of: /[0-9a-f]{16}/) != nil ? $0 : nil }
        senderDisplayName = SenderRuns.sharedName(try? sender.decodeIfPresent(String.self, forKey: .senderDisplayName))
    }
}

struct AccessClaim: Decodable, Sendable { let device: Device; let token: String }
struct SessionPayload: Decodable, Sendable { let device: Device }
struct AccessPolicy: Decodable, Sendable { let password_required: Bool }
nonisolated struct FavoriteChange: Decodable, Sendable { let id: String; let favorite: Bool; let sequence: Int64 }

struct MessagesPage: Decodable, Sendable {
    let edits: [MessagePayload]
    let favorites: [FavoriteChange]
    let hasChangeStreams: Bool
    let nextEditCursor: Int64
    let nextFavoriteCursor: Int64
    let messages: [MessagePayload]
    let nextCursor: Int64
    let retractedIDs: [String]
    let nextRetractionCursor: Int64
    /// The tag stream, only when asked for with `after_tag`: all three keys or none (an older server).
    let tagChanges: [TagChange]
    let nextTagCursor: Int64
    let tagsRevision: String?
    var hasTagStream: Bool { tagsRevision != nil }
    enum CodingKeys: String, CodingKey {
        case messages
        case edits = "edited_messages", favorites = "favorite_changes"
        case nextEditCursor = "next_edit_cursor", nextFavoriteCursor = "next_favorite_cursor"
        case nextCursor = "next_cursor"
        case retractedIDs = "retracted_ids"
        case nextRetractionCursor = "next_retraction_cursor"
        case tagChanges = "tag_changes", nextTagCursor = "next_tag_cursor", tagsRevision = "tags_revision"
    }

    // Each stream has its own limit and exclusive cursor. A short page in one
    // cannot hide a full page in another; unrelated progress must not spin on
    // a repeated full page from a stalled stream.
    func hasBacklog(after: Int64, retraction: Int64, edit: Int64, favorite: Int64) -> Bool {
        let limit = HistoryResults.limit
        return (messages.count == limit && nextCursor > after)
            || (retractedIDs.count == limit && nextRetractionCursor > retraction)
            || (edits.count == limit && nextEditCursor > edit)
            || (favorites.count == limit && nextFavoriteCursor > favorite)
    }

    init(messages: [MessagePayload], nextCursor: Int64, retractedIDs: [String] = [], nextRetractionCursor: Int64 = 0) {
        self.edits = []; self.favorites = []; self.hasChangeStreams = true
        self.nextEditCursor = 0; self.nextFavoriteCursor = 0
        self.messages = messages
        self.nextCursor = nextCursor
        self.retractedIDs = retractedIDs
        self.nextRetractionCursor = nextRetractionCursor
        self.tagChanges = []; self.nextTagCursor = 0; self.tagsRevision = nil
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        let streams: [CodingKeys] = [.nextFavoriteCursor, .favorites, .nextEditCursor, .edits, .nextRetractionCursor, .retractedIDs]
        hasChangeStreams = streams.allSatisfy(values.contains)
        edits = try values.decodeIfPresent([MessagePayload].self, forKey: .edits) ?? []
        // A connector can change the menu on the representative file of a file-only result.
        guard edits.allSatisfy({ $0.kind == .text || $0.agent }) else {
            throw DecodingError.dataCorruptedError(forKey: .edits, in: values, debugDescription: "Edit stream contains a non-text message")
        }
        favorites = try values.decodeIfPresent([FavoriteChange].self, forKey: .favorites) ?? []
        nextEditCursor = try values.decodeIfPresent(Int64.self, forKey: .nextEditCursor) ?? 0
        nextFavoriteCursor = try values.decodeIfPresent(Int64.self, forKey: .nextFavoriteCursor) ?? 0
        messages = try values.decode([MessagePayload].self, forKey: .messages)
        nextCursor = try values.decode(Int64.self, forKey: .nextCursor)
        retractedIDs = try values.decodeIfPresent([String].self, forKey: .retractedIDs) ?? []
        nextRetractionCursor = try values.decodeIfPresent(Int64.self, forKey: .nextRetractionCursor) ?? 0
        let tagKeys: [CodingKeys] = [.tagChanges, .nextTagCursor, .tagsRevision]
        if tagKeys.contains(where: values.contains) {
            // Last state per message in ascending sequence; a partial or reordered stream is a protocol error.
            tagChanges = try values.decode([TagChange].self, forKey: .tagChanges)
            nextTagCursor = try values.decode(Int64.self, forKey: .nextTagCursor)
            let revision = try values.decode(String.self, forKey: .tagsRevision)
            guard TimelineJSON.hex(revision), TagJSON.validStream(tagChanges, next: nextTagCursor) else {
                throw DecodingError.dataCorruptedError(forKey: .tagChanges, in: values, debugDescription: "Invalid tag stream")
            }
            tagsRevision = revision
        } else {
            tagChanges = []; nextTagCursor = 0; tagsRevision = nil
        }
    }

    /// The tag stream's own limit and cursor, like the others in `hasBacklog`.
    func hasTagBacklog(after tag: Int64) -> Bool {
        hasTagStream && tagChanges.count == HistoryResults.limit && nextTagCursor > tag
    }
}

struct APIErrorEnvelope: Decodable, Sendable {
    struct Detail: Decodable, Sendable { let code: String; let message: String }
    let error: Detail
}

nonisolated struct SelectedFile: Identifiable, Equatable, Sendable {
    let id = UUID()
    var batchID: String?
    /// Set with the batch when a send claims the entry, so every file of one send (and its retry) carries the same expiry.
    var expiresIn: Int?
    var assignedToSend = false

    /// A picked file is read from disk when it is sent. A pasted image has no
    /// file behind it, so its bytes travel with the selection and are released
    /// with it.
    enum Contents: Equatable, Sendable {
        case file(URL) // Document picker: reacquire scope at send time.
        case snapshot(TransferFile, isVoiceRecording: Bool) // Retained through retries and in-flight reads.
        case pasted(Data)
    }

    let contents: Contents
    let name: String
    let size: Int64
    /// Sent as the upload part's Content-Type. The Server stores it as given,
    /// and every client previews a file only when it says `image/*`.
    let mediaType: String

    nonisolated init(url: URL, name: String, size: Int64) {
        contents = .file(url)
        self.name = name
        self.size = size
        mediaType = UTType(filenameExtension: (name as NSString).pathExtension)?.preferredMIMEType ?? "application/octet-stream"
    }

    nonisolated init(snapshot: TransferFile, size: Int64, isVoiceRecording: Bool = false) {
        contents = .snapshot(snapshot, isVoiceRecording: isVoiceRecording)
        name = snapshot.url.lastPathComponent
        self.size = size
        mediaType = isVoiceRecording ? "audio/mp4" : (UTType(filenameExtension: snapshot.url.pathExtension)?.preferredMIMEType ?? "application/octet-stream")
    }

    nonisolated init(pasted data: Data, name: String, mediaType: String) {
        contents = .pasted(data)
        self.name = name
        size = Int64(data.count)
        self.mediaType = mediaType
    }

    nonisolated var url: URL? {
        switch contents {
        case .file(let url): url
        case .snapshot(let file, _): file.url
        case .pasted: nil
        }
    }

    nonisolated var voicePreviewURL: URL? {
        if case .snapshot(let file, true) = contents { file.url } else { nil }
    }
}
