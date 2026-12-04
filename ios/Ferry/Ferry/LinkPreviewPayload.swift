import Foundation
import UIKit
import UniformTypeIdentifiers

// The backend returns bytes, never an image URL to resolve on the device.
nonisolated struct LinkPreviewPayload: Decodable, Sendable {
    let title: String
    let description: String
    let image: EmbeddedImage?

    private enum CodingKeys: String, CodingKey { case title, description, image }

    init(title: String, description: String, image: EmbeddedImage?) {
        self.title = title; self.description = description; self.image = image
    }

    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        title = (try? fields.decode(String.self, forKey: .title)) ?? ""
        description = (try? fields.decode(String.self, forKey: .description)) ?? ""
        // A malformed optional image is not a reason to discard good text.
        image = try? fields.decode(EmbeddedImage.self, forKey: .image)
    }

    nonisolated struct EmbeddedImage: Decodable, Sendable {
        let type: String
        let data: String

        @MainActor func thumbnail() -> UIImage? {
            let format: UTType
            switch type { case "image/jpeg": format = .jpeg; case "image/png": format = .png; default: return nil }
            let limit = 256 << 10
            guard data.utf8.count <= 4 * ((limit + 2) / 3), let bytes = Data(base64Encoded: data),
                  !bytes.isEmpty, bytes.count <= limit else { return nil }
            return ImageSample.decode(bytes, maxPixel: 480, rasterTypes: [format.identifier])
        }
    }

    @MainActor func content(for token: String, videoID: String? = nil) throws -> LinkPreviewContent {
        func plain(_ input: String, limit: Int) -> String {
            let text = input.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            let lower = text.lowercased()
            guard !text.isEmpty, text != token, lower != "website" else { return "" }
            if !text.contains(" ") {
                // Some pages return just an address or the source host as their title.
                if lower.hasPrefix("https://") || lower.hasPrefix("http://") { return "" }
                if let host = URL(string: token)?.host?.lowercased(),
                   let candidate = URLComponents(string: "https://" + lower)?.host,
                   host == candidate || host == "www." + candidate || "www." + host == candidate { return "" }
            }
            if let videoID, text == videoID || lower == "youtube" || lower == "youtube video" { return "" }
            return String(text.prefix(limit))
        }
        let heading = plain(title, limit: 200)
        // Recognized videos consume only a published title from Ferry. The
        // independent anonymous thumbnail read owns the video image, even on a miss.
        let detail = videoID == nil ? plain(description, limit: 500) : ""
        let thumbnail = videoID == nil ? image?.thumbnail() : nil
        guard !heading.isEmpty || !detail.isEmpty || thumbnail != nil else { throw FerryClient.ClientError.invalidResponse }
        return LinkPreviewContent(title: heading, description: detail == heading ? "" : detail, image: thumbnail)
    }
}

struct LinkPreviewContent {
    var title = ""
    var description = ""
    let image: UIImage?
}
