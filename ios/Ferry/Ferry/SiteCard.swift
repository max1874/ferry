import Foundation
import SwiftUI
import UIKit

struct LocalSiteLink {
    let url: URL
    let title: String
    let videoID: String?
    let label: String

    // Keep provider recognition on the literal path, not a normalized URL.
    static func describe(_ token: Substring) -> Self? {
        let prefix = token.prefix(8).lowercased()
        guard prefix.hasPrefix("https://") || prefix.hasPrefix("http://"),
              !token.unicodeScalars.contains(where: { rejected.contains($0) }),
              let match = token.wholeMatch(of: /(?i:https?):\/\/([^\/?#@%]+)(\/[^?#]*)?(?:\?([^#]*))?(?:#.*)?/),
              let authority = match.1.wholeMatch(of: /(?:\[[a-fA-F0-9:.]+\]|[^:\[\]]+)(?::([0-9]{1,5}))?/),
              authority.1.map({ UInt16($0) != nil }) ?? true,
              let url = URL(string: String(token)), let host = url.host, !host.isEmpty, host.utf8.count <= 253,
              url.user == nil, url.password == nil else { return nil }
        let path = match.2 ?? ""
        if url.scheme?.lowercased() == "https" {
            var authority = match.1.lowercased()
            if authority.hasSuffix(":443") { authority.removeLast(4) }
            if authority == "github.com",
               let repo = path.wholeMatch(of: /\/([a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?)\/([a-zA-Z0-9._-]{1,100})\/?/),
               repo.2 != ".", repo.2 != ".." {
                let name = "\(repo.1)/\(repo.2)"
                if let clean = URL(string: "https://github.com/" + name) {
                    return Self(url: clean, title: name, videoID: nil, label: "GitHub repository")
                }
            }
            var id: Substring?
            if authority == "youtu.be" { id = path.dropFirst() }
            else if ["youtube.com", "www.youtube.com", "m.youtube.com"].contains(authority) {
                if path.hasPrefix("/shorts/") { id = path.dropFirst(8) }
                else if path == "/watch", let query = match.3 {
                    let values = query.split(separator: "&").filter { $0.hasPrefix("v=") }
                    if values.count == 1 { id = values[0].dropFirst(2) }
                }
            }
            if let id, id.wholeMatch(of: /[a-zA-Z0-9_-]{11}/) != nil,
               let clean = URL(string: "https://www.youtube.com/watch?v=\(id)") {
                return Self(url: clean, title: "Watch \(id) on YouTube", videoID: String(id), label: "YouTube video")
            }
        }
        // Don't repeat tracking queries or fragments in the generated title.
        let title = String(match.1) + (path == "/" ? "" : String(path.prefix(80))) + (path.count > 80 ? "…" : "")
        return Self(url: url, title: title, videoID: nil, label: "Website")
    }

    private static let rejected = CharacterSet.controlCharacters
        .union(CharacterSet(charactersIn: "\\<>\"\u{202A}\u{202B}\u{202C}\u{202D}\u{202E}\u{2066}\u{2067}\u{2068}\u{2069}"))
}

struct LinkedMessageText {
    var body = AttributedString()
    var cards: [LocalSiteLink] = []

    init(_ text: String) {
        // No detectors, HTML, remote metadata, icons or thumbnail requests.
        let wrappers: [Character: Character] = ["(": ")", "[": "]", "{": "}", "<": ">", "\"": "\"", "'": "'", "“": "”", "‘": "’"]
        var cursor = text.startIndex, count = 0
        if text.utf8.count <= 65_536 {
            for word in text.split(whereSeparator: \.isWhitespace) where word.utf8.count <= 4096 {
                var token = word, closers: [Character] = []
                while let c = token.first, let end = wrappers[c] { closers.append(end); token = token.dropFirst() }
                while let c = token.last, ".,;!?".contains(c), !token.hasSuffix("/.") && !token.hasSuffix("/..") { token = token.dropLast() }
                for end in closers.reversed() where token.last == end { token = token.dropLast() }
                guard let card = LocalSiteLink.describe(token) else { continue }
                body.append(AttributedString(String(text[cursor..<token.startIndex])))
                var span = AttributedString(String(token)); span.link = card.url; body.append(span)
                cursor = token.endIndex
                if cards.count < 3 && !cards.contains(where: { $0.url == card.url }) { cards.append(card) }
                count += 1
                if count == 64 { break }
            }
        }
        body.append(AttributedString(String(text[cursor...])))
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
            Text(link.label).font(.caption.bold())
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
