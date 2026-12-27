import Foundation
import UniformTypeIdentifiers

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
