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
    let presentation: ImagePresentation?

    init(name: String, mediaType: String, size: Int64, downloadURL: String, presentation: ImagePresentation? = nil) {
        self.name = name; self.mediaType = mediaType; self.size = size; self.downloadURL = downloadURL
        self.presentation = presentation
    }

    enum CodingKeys: String, CodingKey {
        case name, size, presentation
        case mediaType = "media_type"
        case downloadURL = "download_url"
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        try self.init(name: values.decode(String.self, forKey: .name), mediaType: values.decode(String.self, forKey: .mediaType),
                      size: values.decode(Int64.self, forKey: .size), downloadURL: values.decode(String.self, forKey: .downloadURL),
                      // A value from a newer server is treated as absent: the legacy preview rule, not a failed page.
                      presentation: (try? values.decodeIfPresent(String.self, forKey: .presentation)).flatMap(ImagePresentation.init(rawValue:)))
    }
}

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
    let senderKind: String
    let createdAt: String
    let isCurrentDevice: Bool
    private(set) var senderID: String?
    private(set) var senderDisplayName: String?
    private(set) var senderPhoto: String?
    let batchID: String?
    let editSequence: Int64
    let editedBy: String?
    /// The editor's shared name, read like `senderDisplayName`.
    let editedByDisplayName: String?
    let dismissedPreviews: [String]
    let expiresAt: Date?
    let tags: [String]
    let replyTo: ReplyRef?
    let agent: Bool
    let replyMarkup: [[ReplyChoice]]?
    private enum AgentKeys: String, CodingKey { case agent, replyMarkup = "reply_markup" }
    private enum ReplyKeys: String, CodingKey { case replyTo = "reply_to" }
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

    private enum TagKeys: String, CodingKey { case tags }
    let text: String?
    let file: FileInfo?

    private enum ExpiryKeys: String, CodingKey { case expiresAt = "expires_at" }
    enum CodingKeys: String, CodingKey {
        case id, sequence, kind, text, file
        case batchID = "batch_id"
        case dismissedPreviews = "dismissed_previews"
        case senderName = "sender_name", senderKind = "sender_kind"
        case createdAt = "created_at"
        case isCurrentDevice = "is_current_device"
        case senderID = "sender_id", senderDisplayName = "sender_display_name", senderPhoto = "sender_photo"
        case editSequence = "edit_sequence", editedBy = "edited_by", editedByDisplayName = "edited_by_display_name"
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        id = try values.decode(String.self, forKey: .id)
        sequence = try values.decode(Int64.self, forKey: .sequence)
        kind = try values.decode(Kind.self, forKey: .kind)
        senderName = try values.decode(String.self, forKey: .senderName)
        senderKind = try values.decodeIfPresent(String.self, forKey: .senderKind) ?? "device"
        createdAt = try values.decode(String.self, forKey: .createdAt)
        isCurrentDevice = try values.decodeIfPresent(Bool.self, forKey: .isCurrentDevice) ?? false
        senderID = (try? values.decode(String.self, forKey: .senderID)).flatMap { ProfileIdentity.validID($0) ? $0 : nil }
        senderDisplayName = ProfileIdentity.displayName(try? values.decode(String.self, forKey: .senderDisplayName))
        senderPhoto = (try? values.decode(String.self, forKey: .senderPhoto)).flatMap { ProfileIdentity.validPhoto($0) ? $0 : nil }
        batchID = try values.decodeIfPresent(String.self, forKey: .batchID)
        editSequence = try values.decodeIfPresent(Int64.self, forKey: .editSequence) ?? 0
        editedBy = try values.decodeIfPresent(String.self, forKey: .editedBy)
        editedByDisplayName = try? values.decode(String.self, forKey: .editedByDisplayName)
        dismissedPreviews = try values.decodeIfPresent([String].self, forKey: .dismissedPreviews) ?? []
        guard DismissedPreviews.valid(dismissedPreviews) else {
            throw DecodingError.dataCorruptedError(forKey: .dismissedPreviews, in: values, debugDescription: "Invalid dismissed previews")
        }
        guard editSequence >= 0 else { throw DecodingError.dataCorruptedError(forKey: .editSequence, in: values, debugDescription: "Negative edit sequence") }
        let expiry = try decoder.container(keyedBy: ExpiryKeys.self)
        expiresAt = MessageExpiry.instant(try? expiry.decodeIfPresent(String.self, forKey: .expiresAt))
        let labels = try decoder.container(keyedBy: TagKeys.self)
        tags = try labels.decodeIfPresent([String].self, forKey: .tags) ?? []
        guard TagJSON.validList(tags) else { throw DecodingError.dataCorruptedError(forKey: .tags, in: labels, debugDescription: "Invalid tag list") }
        let marks = try decoder.container(keyedBy: AgentKeys.self)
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
        if agent { senderID = nil; senderPhoto = nil; senderDisplayName = nil }
        let reply = try decoder.container(keyedBy: ReplyKeys.self)
        replyTo = reply.contains(.replyTo) && (try? reply.decodeNil(forKey: .replyTo)) != true
            ? ((try? reply.decode(ReplyRef.self, forKey: .replyTo)) ?? .unavailable) : nil
        text = try values.decodeIfPresent(String.self, forKey: .text)
        file = try values.decodeIfPresent(FileInfo.self, forKey: .file)
        guard file?.validPresentation != false else {
            throw DecodingError.dataCorruptedError(forKey: .file, in: values, debugDescription: "Invalid file presentation")
        }
        guard kind == .text ? text != nil && file == nil : file != nil && text == nil else {
            throw DecodingError.dataCorrupted(.init(codingPath: values.codingPath, debugDescription: "Message payload does not match kind"))
        }
    }

    /// Profile metadata is independent of the immutable message body and its edit version.
    func withSenderProfile(id: String, name: String?, photo: String?) -> Self {
        var message = self
        message.senderID = id
        message.senderDisplayName = name
        message.senderPhoto = photo
        return message
    }
}

struct AccessClaim: Decodable, Sendable { let device: Device; let token: String }
struct SessionPayload: Decodable, Sendable {
    let device: Device
    var max_file_bytes: Int64? = nil
    var max_image_bytes: Int64? = nil
    /// Optional presentation hint, read separately so malformed metadata cannot fail authentication.
    var time_zone: String? = nil
    var supportsImageLimit = false
    var supportsImagePreviews = false
    var link_previews: Bool? = nil
    var supportsHistory = false
    var supportsPreviewDismissal = false
    var supportsTextHistory = false
    var supportsMessageForward = false
    var senderNames = false
    var senderPhotos = false
    var replies = false
    var replyGroups = false
    enum CodingKeys: String, CodingKey { case device, max_file_bytes, max_image_bytes, link_previews }
}

nonisolated enum ProfileIdentity {
    static func displayName(_ value: String?) -> String? {
        guard let name = value?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty, name.utf8.count <= 64 else { return nil }
        return name
    }
    static func validID(_ value: String) -> Bool { value.wholeMatch(of: /[0-9a-f]{32}/) != nil }
    static func validPhoto(_ value: String) -> Bool { value.wholeMatch(of: /[0-9a-f]{16}/) != nil }
}

nonisolated struct FerryAPIError: LocalizedError, Sendable {
    let status: Int
    let code: String
    let message: String
    var errorDescription: String? { message }
}
struct AccessPolicy: Decodable, Sendable { let password_required: Bool }
struct MessagesPage: Decodable, Sendable {
    nonisolated static let limit = 200
    let messages: [MessagePayload]
    let nextCursor: Int64
    let retractedIDs: [String]
    let nextRetractionCursor: Int64
    let edits: [MessagePayload]
    let nextEditCursor: Int64
    let supportsEdits: Bool
    var favorites: [FavoriteChange] = []
    var nextFavoriteCursor: Int64 = 0
    var supportsFavorites = false
    var tagChanges: [TagChange] = []
    var nextTagCursor: Int64 = 0
    var tagsRevision: String?
    var hasTagStream: Bool { tagsRevision != nil }
    func hasTagBacklog(after mark: Int64) -> Bool { hasTagStream && tagChanges.count == Self.limit && nextTagCursor > mark }

    func hasMore(after: Int64, afterRetraction: Int64, afterEdit: Int64 = 0, afterFavorite: Int64 = 0) -> Bool {
        (messages.count == Self.limit && nextCursor > after) ||
        (retractedIDs.count == Self.limit && nextRetractionCursor > afterRetraction) ||
        (edits.count == Self.limit && nextEditCursor > afterEdit) ||
        (favorites.count == Self.limit && nextFavoriteCursor > afterFavorite)
    }

    enum CodingKeys: String, CodingKey {
        case messages
        case nextCursor = "next_cursor"
        case retractedIDs = "retracted_ids"
        case nextRetractionCursor = "next_retraction_cursor"
        case edits = "edited_messages", nextEditCursor = "next_edit_cursor"
        case favorites = "favorite_changes", nextFavoriteCursor = "next_favorite_cursor"
        case tagChanges = "tag_changes", nextTagCursor = "next_tag_cursor", tagsRevision = "tags_revision"
    }

    init(messages: [MessagePayload], nextCursor: Int64, retractedIDs: [String] = [], nextRetractionCursor: Int64 = 0, edits: [MessagePayload] = [], nextEditCursor: Int64 = 0, supportsEdits: Bool = false) {
        self.messages = messages
        self.nextCursor = nextCursor
        self.retractedIDs = retractedIDs
        self.nextRetractionCursor = nextRetractionCursor
        self.edits = edits; self.nextEditCursor = nextEditCursor; self.supportsEdits = supportsEdits
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        messages = try values.decode([MessagePayload].self, forKey: .messages)
        nextCursor = try values.decode(Int64.self, forKey: .nextCursor)
        retractedIDs = try values.decodeIfPresent([String].self, forKey: .retractedIDs) ?? []
        nextRetractionCursor = try values.decodeIfPresent(Int64.self, forKey: .nextRetractionCursor) ?? 0
        edits = try values.decodeIfPresent([MessagePayload].self, forKey: .edits) ?? []
        let announced = try values.decodeIfPresent(Int64.self, forKey: .nextEditCursor)
        guard announced.map({ $0 >= 0 }) ?? true else {
            throw DecodingError.dataCorruptedError(forKey: .nextEditCursor, in: values, debugDescription: "Negative edit cursor")
        }
        supportsEdits = announced != nil
        nextEditCursor = announced ?? 0
        favorites = try values.decodeIfPresent([FavoriteChange].self, forKey: .favorites) ?? []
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
        let favoriteMark = try values.decodeIfPresent(Int64.self, forKey: .nextFavoriteCursor)
        supportsFavorites = favoriteMark != nil
        nextFavoriteCursor = favoriteMark ?? 0
        guard nextFavoriteCursor >= 0, favorites.allSatisfy({ $0.sequence > 0 && $0.sequence <= nextFavoriteCursor }) else {
            throw DecodingError.dataCorruptedError(forKey: .nextFavoriteCursor, in: values, debugDescription: "Invalid favorite cursor")
        }
    }
}

nonisolated struct APIErrorEnvelope: Decodable, Sendable {
    struct Detail: Decodable, Sendable { let code: String; let message: String }
    let error: Detail
}

nonisolated struct SelectedFile: Identifiable, Equatable, Sendable {
    nonisolated static let maximumBytes: Int64 = 64 << 20

    /// Each queue entry is its own, even for the same file picked twice.
    let id = UUID()
    var batchID: String?
    var assignedToSend = false
    var expiresIn: Int?

    /// A picked file is read from disk when it is sent. A pasted image has no
    /// file behind it, so its bytes travel with the selection and are released
    /// with it. A dropped file, like a photo or video picked in Photos, exists
    /// only while the system delivers it, so Ferry sends a private copy of it.
    enum Contents: Equatable, Sendable {
        case file(URL)
        case pasted(Data)
        case dropped(DroppedFile)
        case snapshot(TransferFile, isVoiceRecording: Bool)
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

    nonisolated init(pasted data: Data, name: String, mediaType: String) {
        contents = .pasted(data)
        self.name = name
        size = Int64(data.count)
        self.mediaType = mediaType
    }

    nonisolated init(dropped copy: DroppedFile, size: Int64, mediaType: String? = nil) {
        contents = .dropped(copy)
        name = copy.url.lastPathComponent
        self.size = size
        self.mediaType = mediaType ?? (UTType(filenameExtension: copy.url.pathExtension)?.preferredMIMEType ?? "application/octet-stream")
    }

    nonisolated init(snapshot: TransferFile, size: Int64, isVoiceRecording: Bool = false, mediaType: String? = nil) {
        contents = .snapshot(snapshot, isVoiceRecording: isVoiceRecording)
        name = snapshot.url.lastPathComponent
        self.size = size
        self.mediaType = mediaType ?? (isVoiceRecording ? "audio/mp4" : (UTType(filenameExtension: snapshot.url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"))
    }

    nonisolated var voicePreviewURL: URL? {
        if case .snapshot(let file, true) = contents { file.url } else { nil }
    }

    nonisolated var url: URL? {
        switch contents {
        case .file(let url): url
        case .snapshot(let file, _): file.url
        default: nil
        }
    }
}
