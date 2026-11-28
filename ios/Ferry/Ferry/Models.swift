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
    let editSequence: Int64
    let editedBy: String?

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
    enum CodingKeys: String, CodingKey {
        case messages
        case edits = "edited_messages", favorites = "favorite_changes"
        case nextEditCursor = "next_edit_cursor", nextFavoriteCursor = "next_favorite_cursor"
        case nextCursor = "next_cursor"
        case retractedIDs = "retracted_ids"
        case nextRetractionCursor = "next_retraction_cursor"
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
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        let streams: [CodingKeys] = [.nextFavoriteCursor, .favorites, .nextEditCursor, .edits, .nextRetractionCursor, .retractedIDs]
        hasChangeStreams = streams.allSatisfy(values.contains)
        edits = try values.decodeIfPresent([MessagePayload].self, forKey: .edits) ?? []
        favorites = try values.decodeIfPresent([FavoriteChange].self, forKey: .favorites) ?? []
        nextEditCursor = try values.decodeIfPresent(Int64.self, forKey: .nextEditCursor) ?? 0
        nextFavoriteCursor = try values.decodeIfPresent(Int64.self, forKey: .nextFavoriteCursor) ?? 0
        messages = try values.decode([MessagePayload].self, forKey: .messages)
        nextCursor = try values.decode(Int64.self, forKey: .nextCursor)
        retractedIDs = try values.decodeIfPresent([String].self, forKey: .retractedIDs) ?? []
        nextRetractionCursor = try values.decodeIfPresent(Int64.self, forKey: .nextRetractionCursor) ?? 0
    }
}

struct APIErrorEnvelope: Decodable, Sendable {
    struct Detail: Decodable, Sendable { let code: String; let message: String }
    let error: Detail
}

nonisolated struct SelectedFile: Identifiable, Equatable, Sendable {
    let id = UUID()
    var batchID: String?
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
