import Foundation
import SwiftUI
import UIKit

struct LocalSiteLink {
    let url: URL
    enum Kind { case repository(String), video(String), website(token: String) }
    let kind: Kind

    var isWebsite: Bool { if case .website = kind { true } else { false } }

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
                    return (clean, Self(url: clean, kind: .repository(name)))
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
                return (clean, Self(url: clean, kind: .video(String(id))))
            }
        }
        guard publicWebCandidate(host: host, url: url) else { return (url, nil) }
        return (url, Self(url: url, kind: .website(token: String(token))))
    }

    // Only offer the button for ordinary public-looking DNS names on web ports.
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
                for end in closers where token.last == end { token = token.dropLast() }
                guard let link = LocalSiteLink.describe(token) else { continue }
                body.append(AttributedString(String(text[cursor..<token.startIndex])))
                var span = AttributedString(String(token)); span.link = link.url; body.append(span)
                cursor = token.endIndex
                if let card = link.card, !cards.contains(where: { $0.url == card.url }) {
                    // A compact preview offer should not crowd out a provider card.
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

struct SiteCard: View {
    let link: LocalSiteLink
    let active: Bool
    let autoLoad: Bool
    let loadPreview: (String) async throws -> LinkPreviewPayload
    private enum Preview { case idle, loading(Task<Void, Never>), loaded(LinkPreviewContent), failed }
    @State private var preview = Preview.idle
    @State private var visible = false
    @Environment(\.scenePhase) private var scenePhase

    private var canLoad: Bool { visible && scenePhase == .active && active }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            switch link.kind {
            case .repository(let name):
                Text("GitHub repository").font(.caption.bold())
                Link(name, destination: link.url)
            case .video(let id):
                Text("YouTube video").font(.caption.bold())
                Link("Watch \(id) on YouTube", destination: link.url)
                Text("Loading a thumbnail shares your IP address and the video ID with YouTube (i.ytimg.com).")
                    .font(.caption).foregroundStyle(.secondary)
                previewBody(video: true)
            case .website:
                previewBody(video: false)
            }
        }.padding(link.isWebsite ? 4 : 10).background(.quaternary, in: .rect(cornerRadius: 12))
        .onScrollVisibilityChange(threshold: 0.01) { visible = $0 }
        .onChange(of: canLoad) {
            if canLoad { loadIfAutomatic() } else { cancelLoad() }
        }
        .onChange(of: autoLoad) { if case .video = link.kind { reset(); loadIfAutomatic() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { reset() } }
        .onDisappear { visible = false; reset() }
    }

    @ViewBuilder private func previewBody(video: Bool) -> some View {
        switch preview {
        case .idle:
            Button(video ? "Load thumbnail" : "Load preview", action: load).disabled(!canLoad)
                .accessibilityHint(video ? "Contact YouTube" : "Ask the Ferry server to fetch a preview for \(link.url.host ?? "this site")")
        case .loading: ProgressView(video ? "Loading thumbnail…" : "Loading preview…")
        case .failed:
            Text(video ? "Thumbnail unavailable." : "Preview unavailable.").font(.caption)
            Button(video ? "Retry thumbnail" : "Retry preview", action: load).disabled(!canLoad)
        case .loaded(let content):
            if !content.title.isEmpty { Text(verbatim: content.title).font(.headline) }
            if !content.description.isEmpty { Text(verbatim: content.description).font(.caption) }
            if let image = content.image {
                Image(uiImage: image).resizable().scaledToFit().frame(maxWidth: 200)
                    .accessibilityLabel(video ? "YouTube thumbnail" : "Website preview image")
            }
        }
    }

    private func loadIfAutomatic() {
        if autoLoad, case .video = link.kind, case .idle = preview { load() }
    }

    private func load() {
        guard canLoad else { return }
        switch preview { case .idle, .failed: break; default: return }
        preview = .loading(Task {
            do {
                try Task.checkCancellation()
                let content: LinkPreviewContent
                switch link.kind {
                case .video(let id):
                    let data = try await Thumbnail.jpeg(id: id)
                    try Task.checkCancellation()
                    guard let image = ImageSample.decode(data, maxPixel: 480) else { throw URLError(.cannotDecodeContentData) }
                    content = LinkPreviewContent(image: image)
                case .website(let token):
                    let payload = try await loadPreview(token)
                    try Task.checkCancellation()
                    content = try payload.content(for: token)
                case .repository: return
                }
                // Only this uncancelled task may publish its result on the main actor.
                try Task.checkCancellation()
                preview = .loaded(content)
            } catch {
                if !Task.isCancelled { preview = .failed }
            }
        })
    }

    private func cancelLoad() {
        if case .loading(let task) = preview { task.cancel(); preview = .idle }
    }

    private func reset() { cancelLoad(); preview = .idle }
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
