import Foundation
import SwiftUI
import UIKit

struct LocalSiteLink {
    let url: URL
    let token: String // Never reconstruct the server's authorization input from the tap destination.
    enum Kind { case repository, video(String), website }
    let kind: Kind

    var isWebsite: Bool { if case .website = kind { true } else { false } }

    var videoID: String? { if case .video(let id) = kind { id } else { nil } }
    // The validated source retains query parameters and fragments that provider lookup canonicalizes.
    var destination: URL { URL(string: token) ?? url }

    // Keep provider recognition on the literal path, not a normalized URL.
    static func describe(_ token: Substring) -> (url: URL, card: Self?)? {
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
                    return (clean, Self(url: clean, token: String(token), kind: .repository))
                }
            }
            var id: Substring?
            if authority == "youtu.be" { id = path.dropFirst() }
            else if ["youtube.com", "www.youtube.com", "m.youtube.com"].contains(authority) {
                if path.hasPrefix("/shorts/") { id = path.dropFirst("/shorts/".count) }
                else if path == "/watch", let query = match.3 {
                    let values = query.split(separator: "&").filter { $0.hasPrefix("v=") }
                    if values.count == 1 { id = values[0].dropFirst(2) }
                }
            }
            if let id, id.wholeMatch(of: /[a-zA-Z0-9_-]{11}/) != nil,
               let clean = URL(string: "https://www.youtube.com/watch?v=\(id)") {
                return (clean, Self(url: clean, token: String(token), kind: .video(String(id))))
            }
        }
        guard publicWebCandidate(host: host, url: url) else { return (url, nil) }
        return (url, Self(url: url, token: String(token), kind: .website))
    }

    // Only consider ordinary public-looking DNS names on web ports.
    // Do not resolve hosts here; the server enforces destination policy at fetch time.
    private static func publicWebCandidate(host: String, url: URL) -> Bool {
        let name = host.lowercased(), labels = name.split(separator: ".", omittingEmptySubsequences: false)
        guard url.port == nil || url.port == (url.scheme?.lowercased() == "https" ? 443 : 80),
              labels.count >= 2, let suffix = labels.last,
              suffix.wholeMatch(of: /[a-z]{2,63}|xn--[a-z0-9-]+/) != nil,
              !["localhost", "local", "lan", "home", "internal", "test", "invalid", "example", "onion", "arpa"].contains(String(suffix)) else { return false }
        return labels.allSatisfy { $0.wholeMatch(of: /[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?/) != nil }
    }

    private static let rejected = CharacterSet.controlCharacters
        .union(CharacterSet(charactersIn: "\\<>\"\u{202A}\u{202B}\u{202C}\u{202D}\u{202E}\u{2066}\u{2067}\u{2068}\u{2069}"))
}

struct LinkedMessageText {
    let markdown: MessageMarkdown
    var body = AttributedString()
    var cards: [LocalSiteLink] = []

    init(_ text: String, previews: Bool = true, videos: Bool = true, dismissed: Set<String> = []) {
        markdown = MessageMarkdown(text)
        // No detectors, HTML, remote metadata, icons or thumbnail requests.
        let wrappers: [Character: Character] = ["(": ")", "[": "]", "{": "}", "<": ">", "\"": "\"", "'": "'", "“": "”", "‘": "’"]
        let dismissedURLs = Set(dismissed.compactMap { LocalSiteLink.describe(Substring($0))?.card?.url })
        var cursor = text.startIndex, count = 0
        if text.utf8.count <= 65_536 {
            for word in text.split(whereSeparator: \.isWhitespace) where word.utf8.count <= 4096 {
                var token = word, closers: [Character] = []
                while let c = token.first, let end = wrappers[c] { closers.append(end); token = token.dropFirst() }
                while let c = token.last, ".,;!?".contains(c), !token.hasSuffix("/.") && !token.hasSuffix("/..") { token = token.dropLast() }
                for end in closers where token.last == end { token = token.dropLast() }
                guard let link = LocalSiteLink.describe(token) else { continue }
                body.append(AttributedString(String(text[cursor..<token.startIndex])))
                var span = AttributedString(String(token)); span.link = link.url; body.append(span)
                cursor = token.endIndex
                if previews, let card = link.card, markdown.permitsPreview(card.token),
                   !dismissed.contains(card.token), !dismissedURLs.contains(card.url),
                   videos || card.videoID == nil,
                   !cards.contains(where: { $0.url == card.url }) {
                    // Preserve the existing per-message cap and provider priority.
                    if cards.count == 3, !card.isWebsite, let last = cards.lastIndex(where: \.isWebsite) { cards.remove(at: last) }
                    if cards.count < 3 { cards.append(card) }
                }
                count += 1
                if count == 64 { break }
            }
        }
        body.append(AttributedString(String(text[cursor...])))
    }
}

/// Resource access is narrower than draft card visibility: a new URL may still show its address and X.
struct PreviewResourcePolicy: Equatable {
    let tokens: Set<String>

    init(_ linked: LinkedMessageText, posted: LinkedMessageText? = nil) {
        let candidates = Set(linked.cards.map(\.token))
        tokens = posted.map { candidates.intersection($0.cards.map(\.token)) } ?? candidates
    }

    func allows(_ token: String) -> Bool { tokens.contains(token) }
}

struct LinkedChatText: View {
    let linked: LinkedMessageText
    let mine: Bool
    let message: MessagePayload
    let memory: LinkPreviewMemory
    let active: Bool
    let loadPreview: (String) async throws -> LinkPreviewPayload
    var resourcePolicy: PreviewResourcePolicy? = nil
    var showSource = true
    var removePreview: ((String) -> Void)? = nil
    @State private var results: MessageLinkPreviews?
    @State private var visible = false
    @Environment(\.scenePhase) private var scenePhase

    private var source: some View {
        MessageMarkdownView(content: linked.markdown).accessibilityIdentifier("message-text")
    }

    var body: some View {
        if linked.cards.isEmpty { if showSource { source } }
        else { previewedSource }
    }

    private var previewedSource: some View {
        let links = linked.cards
        let resources = resourcePolicy ?? PreviewResourcePolicy(linked)
        // Both task identities use this filtered work, so lost authorization cancels either fetch.
        let work = active && visible && scenePhase == .active ? links.filter { resources.allows($0.token) } : []
        return VStack(alignment: mine ? .trailing : .leading, spacing: 6) {
            if showSource { source }
            ForEach(links, id: \.token) { link in
                let content = resources.allows(link.token) ? results?.metadata[link.token] : nil
                let thumbnail = resources.allows(link.token) ? results?.thumbnails[link.token] : nil
                let image = content?.image ?? thumbnail
                if content != nil || image != nil || removePreview != nil {
                    HStack(alignment: .top, spacing: 8) {
                        VStack(alignment: .leading, spacing: 4) {
                            if let title = content?.title, !title.isEmpty {
                                Link(destination: link.destination) { Text(verbatim: title).font(.headline) }
                                    .foregroundStyle(.primary).accessibilityIdentifier("preview-title-link")
                            } else if removePreview != nil {
                                Link(destination: URL(string: link.token) ?? link.url) { Text(verbatim: link.token).font(.caption).lineLimit(3) }
                            }
                            if let detail = content?.description, !detail.isEmpty { Text(verbatim: detail).font(.caption) }
                            if let image {
                                Image(uiImage: image).resizable().scaledToFit().frame(maxWidth: 200)
                                    .accessibilityLabel(link.videoID == nil ? "Website preview image" : "YouTube thumbnail")
                            }
                        }
                        if let removePreview {
                            Spacer(minLength: 0)
                            Button { removePreview(link.token) } label: {
                                Image(systemName: "xmark.circle.fill").frame(minWidth: 44, minHeight: 44)
                            }
                            .buttonStyle(.borderless)
                            .accessibilityLabel("Remove preview for \(link.url.host ?? link.token)")
                            .accessibilityIdentifier("remove-message-preview")
                        }
                    }.padding(8).background(FerryTheme.inset, in: .rect(cornerRadius: 12))
                }
            }
        }
        // This stack always contains the original attributed text, even with zero results.
        .onScrollVisibilityChange(threshold: 0.01) { visible = $0 }
        .onDisappear { visible = false; results = nil }
        .task(id: work.map(\.token)) {
            guard !work.isEmpty, !Task.isCancelled else { return }
            let row = rowResults()
            for link in work {
                await row.metadata.resolve(link.token) {
                    let payload = try await loadPreview(link.token)
                    try Task.checkCancellation()
                    return try payload.content(for: link.token, videoID: link.videoID)
                }
            }
        }
        .task(id: work.filter { $0.videoID != nil }.map(\.token)) {
            for link in work {
                guard let id = link.videoID, !Task.isCancelled else { continue }
                await rowResults().thumbnails.resolve(link.token) {
                    let data = try await Thumbnail.jpeg(id: id)
                    try Task.checkCancellation()
                    guard let image = await ImageSample.decodeInBackground(data, maxPixel: 480) else { throw URLError(.cannotDecodeContentData) }
                    try Task.checkCancellation()
                    return UIImage(cgImage: image)
                }
            }
        }
    }

    private func rowResults() -> MessageLinkPreviews {
        if let results { return results }
        let row = memory.row(for: message)
        results = row
        return row
    }
}

private enum Thumbnail {
    // Deliberately outside FerryClient: no device token, cookies, credentials,
    // disk cache, referrer or redirects. Cap actual bytes before decoding.
    @concurrent static func jpeg(id: String) async throws -> Data {
        guard id.wholeMatch(of: /[a-zA-Z0-9_-]{11}/) != nil,
              let url = URL(string: "https://i.ytimg.com/vi/\(id)/hqdefault.jpg") else { throw URLError(.badURL) }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil; config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil; config.urlCache = nil
        config.timeoutIntervalForResource = 15
        let session = URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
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
        } onCancel: { session.invalidateAndCancel() }
    }
}

private nonisolated final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
