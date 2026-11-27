import Foundation
import SwiftUI
import UIKit

struct LocalSiteLink {
    let url: URL
    let title: String
    let videoID: String?

    /// Parse literal HTTPS authorities/paths before any URL normalization. Only
    /// validated identifiers, not arbitrary hosts or tracking data, leave Ferry.
    static func first(in text: String) -> Self? {
        for token in text.split(whereSeparator: \.isWhitespace) {
            guard !token.contains("\\"), !token.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains),
                  let match = token.wholeMatch(of: /(?i:https):\/\/([^\/?#]+)(\/[^?#]*)(?:\?([^#]*))?(?:#.*)?/) else { continue }
            var host = match.1.lowercased()
            if host.hasSuffix(":443") { host.removeLast(4) }
            let path = match.2
            if host == "github.com" {
                guard let repo = path.wholeMatch(of: /\/([a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?)\/([a-zA-Z0-9._-]{1,100})\/?/),
                      repo.2 != ".", repo.2 != ".." else { continue }
                let name = "\(repo.1)/\(repo.2)"
                if let url = URL(string: "https://github.com/" + name) { return Self(url: url, title: name, videoID: nil) }
                continue
            }
            var id: Substring?
            if host == "youtu.be" { id = path.dropFirst() }
            else if ["youtube.com", "www.youtube.com", "m.youtube.com"].contains(host) {
                if path.hasPrefix("/shorts/") { id = path.dropFirst(8) }
                else if path == "/watch", let query = match.3 {
                    let values = query.split(separator: "&").filter { $0.hasPrefix("v=") }
                    if values.count == 1 { id = values[0].dropFirst(2) }
                }
            }
            guard let id, id.wholeMatch(of: /[a-zA-Z0-9_-]{11}/) != nil,
                  let url = URL(string: "https://www.youtube.com/watch?v=\(id)") else { continue }
            return Self(url: url, title: "Watch \(id) on YouTube", videoID: String(id))
        }
        return nil
    }
}

struct SiteCard: View {
    let link: LocalSiteLink
    @State private var request: UUID?
    @State private var image: UIImage?
    @State private var failed = false
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(link.videoID == nil ? "GitHub repository" : "YouTube video").font(.caption.bold())
            Link(link.title, destination: link.url)
            if link.videoID != nil {
                if let image { Image(uiImage: image).resizable().scaledToFit().frame(maxWidth: 200).accessibilityLabel("YouTube thumbnail") }
                else {
                    Text("Loading a thumbnail shares your IP address and the video ID with YouTube (i.ytimg.com).")
                        .font(.caption).foregroundStyle(.secondary)
                    if failed { Text("Thumbnail unavailable.").font(.caption) }
                    Button(request != nil ? "Loading…" : failed ? "Retry thumbnail" : "Load thumbnail") {
                        failed = false; request = UUID()
                    }.disabled(request != nil)
                }
            }
        }.padding(10).background(.quaternary, in: .rect(cornerRadius: 12))
        .task(id: request) {
            guard let ticket = request, let id = link.videoID else { return }
            do {
                let data = try await Thumbnail.jpeg(id: id)
                guard !Task.isCancelled, ticket == request else { return }
                image = ImageSample.decode(data, maxPixel: 480)
                failed = image == nil
            } catch {
                guard !Task.isCancelled, ticket == request else { return }
                failed = true
            }
            request = nil
        }
        .onDisappear { clear() }
        .onChange(of: scenePhase) { _, phase in if phase == .background { clear() } }
    }
    private func clear() { request = nil; image = nil; failed = false }
}

private enum Thumbnail {
    // Deliberately outside FerryClient: no device token, cookies, credentials,
    // disk cache, referrer or redirects. Cap actual bytes before decoding.
    @concurrent static func jpeg(id: String) async throws -> Data {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil; config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil; config.urlCache = nil
        config.timeoutIntervalForResource = 15
        let session = URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        guard let url = URL(string: "https://i.ytimg.com/vi/\(id)/hqdefault.jpg") else { throw URLError(.badURL) }
        let (stream, response) = try await session.bytes(from: url)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200, http.mimeType?.lowercased() == "image/jpeg",
              http.expectedContentLength <= 512 << 10 else { throw URLError(.badServerResponse) }
        var data = Data()
        for try await byte in stream {
            guard data.count < 512 << 10 else { throw URLError(.dataLengthExceedsMaximum) }
            data.append(byte)
        }
        guard data.starts(with: [0xff, 0xd8, 0xff]) else { throw URLError(.cannotDecodeContentData) }
        return data
    }
}

private nonisolated final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
