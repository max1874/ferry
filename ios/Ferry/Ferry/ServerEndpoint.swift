import Foundation

struct ServerEndpoint: Equatable, Sendable {
    enum ValidationError: LocalizedError {
        case invalid
        var errorDescription: String? { "Enter an HTTP or HTTPS Server origin, for example http://10.0.0.12:8080." }
    }

    nonisolated static let defaultTimeline = "default"

    let baseURL: URL
    /// The timeline content routes address. Server-wide routes (`url(path:)`) ignore it.
    private(set) var timeline = ServerEndpoint.defaultTimeline
    var origin: String { baseURL.absoluteString }

    init(_ input: String) throws {
        guard var parts = URLComponents(string: input.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = parts.scheme?.lowercased(), ["http", "https"].contains(scheme),
              let host = parts.host, parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, parts.path.isEmpty || parts.path == "/" else {
            throw ValidationError.invalid
        }
        parts.scheme = scheme
        parts.host = host.lowercased()
        if (scheme == "http" && parts.port == 80) || (scheme == "https" && parts.port == 443) { parts.port = nil }
        parts.path = ""
        guard let normalized = parts.url else { throw ValidationError.invalid }
        baseURL = normalized
    }

    nonisolated static func validTimelineID(_ id: String) -> Bool {
        id == defaultTimeline || id.wholeMatch(of: /[0-9a-f]{32}/) != nil
    }

    /// The same server, addressing content in one timeline. Never falls back to Default.
    func scoped(_ id: String) throws -> ServerEndpoint {
        guard Self.validTimelineID(id) else { throw FerryClient.ClientError.invalidResponse }
        var copy = self
        copy.timeline = id
        return copy
    }

    /// Server-wide routes: session, access, storage, settings, the timeline catalog and issued tickets.
    func url(path: String, queryItems: [URLQueryItem] = []) -> URL {
        var parts = URLComponents(url: baseURL.appending(path: path), resolvingAgainstBaseURL: false)!
        parts.queryItems = queryItems.isEmpty ? nil : queryItems
        return parts.url!
    }

    /// Content routes (messages, files, search, export). Default keeps the unprefixed paths older
    /// servers serve; a named timeline uses only the explicitly listed scoped paths.
    func content(path: String, queryItems: [URLQueryItem] = []) -> URL {
        precondition(path.hasPrefix("/api/v1/") && !path.hasPrefix("/api/v1/timelines/"), "Not a content route")
        guard timeline != Self.defaultTimeline else { return url(path: path, queryItems: queryItems) }
        return url(path: "/api/v1/timelines/\(timeline)/" + path.dropFirst("/api/v1/".count), queryItems: queryItems)
    }
    /// Content follows the selected timeline. Server settings and issued tickets stay server-wide.
    func route(path: String, queryItems: [URLQueryItem] = []) -> URL {
        let scoped = path == "/api/v1/search" || path == "/api/v1/export" ||
            path.hasPrefix("/api/v1/messages") || path.hasPrefix("/api/v1/files/") ||
            (path.hasPrefix("/api/v1/export/") && !path.hasPrefix("/api/v1/export/downloads/"))
        return scoped ? content(path: path, queryItems: queryItems) : url(path: path, queryItems: queryItems)
    }

}
