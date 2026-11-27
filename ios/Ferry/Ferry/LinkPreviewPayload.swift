import Foundation
import UIKit
import UniformTypeIdentifiers

// The backend returns bytes, never an image URL to resolve on the device.
nonisolated struct LinkPreviewPayload: Decodable, Sendable {
    let title: String
    let description: String
    let image: EmbeddedImage?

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

    @MainActor func content(for token: String) throws -> LinkPreviewContent {
        func plain(_ input: String, limit: Int) -> String {
            let text = input.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            guard !text.isEmpty, text != token, text.caseInsensitiveCompare("Website") != .orderedSame,
                  URL(string: text) != URL(string: token) else { return "" }
            return String(text.prefix(limit))
        }
        let heading = plain(title, limit: 200), detail = plain(description, limit: 500)
        let thumbnail = image?.thumbnail()
        guard !heading.isEmpty || !detail.isEmpty || thumbnail != nil else { throw FerryClient.ClientError.invalidResponse }
        return LinkPreviewContent(title: heading, description: detail == heading ? "" : detail, image: thumbnail)
    }
}

struct LinkPreviewContent {
    var title = ""
    var description = ""
    let image: UIImage?
}
