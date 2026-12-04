import Foundation

nonisolated enum PlaybackKind: Equatable, Sendable { case audio, video }

extension FileInfo {
    // Ferry normalizes Content-Type on upload. Only a generic binary upload can
    // borrow a type from its filename; this is container eligibility, not a codec check.
    nonisolated var playbackKind: PlaybackKind? {
        guard size > 0, size <= TransferIO.fileLimit, !name.lowercased().hasSuffix(".mkv") else { return nil }
        switch mediaType.prefix(while: { $0 != ";" }).trimmingCharacters(in: .whitespaces).lowercased() {
        case "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mpeg", "audio/mp3", "audio/x-mp3",
             "audio/aac", "audio/x-aac", "audio/wav", "audio/wave", "audio/x-wav", "audio/vnd.wave",
             "audio/ogg", "audio/opus", "audio/flac", "audio/x-flac", "audio/webm": return .audio
        case "video/mp4", "video/x-m4v", "video/webm", "video/ogg", "video/quicktime": return .video
        case "application/octet-stream":
            guard let dot = name.lastIndex(of: ".") else { return nil }
            switch name[dot...].lowercased() {
            case ".m4a", ".mp3", ".aac", ".wav", ".ogg", ".oga", ".opus", ".flac", ".weba": return .audio
            case ".mp4", ".m4v", ".webm", ".ogv", ".mov", ".qt": return .video
            default: return nil
            }
        default: return nil
        }
    }
}

struct PlaybackTicket: Decodable {
    let url: String

    func playerURL(endpoint: ServerEndpoint, deviceToken: String) throws -> URL {
        // Never resolve an arbitrary server-supplied URL, query, or fragment.
        guard let match = url.wholeMatch(of: /\/api\/v1\/downloads\/([A-Za-z0-9_-]{43})/),
              match.1 != deviceToken else { throw FerryClient.ClientError.invalidResponse }
        return endpoint.route(path: url, queryItems: [.init(name: "play", value: "1")])
    }
}

extension FerryClient {
    func playbackURL(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> URL {
        guard ArchivePage.validID(id), file.downloadURL == "/api/v1/files/" + id, file.playbackKind != nil else {
            throw ClientError.invalidResponse
        }
        // The ticket request is timeline-scoped; the issued URL is navigated unprefixed, without a bearer.
        var request = ForegroundHTTP.request(endpoint.route(path: file.downloadURL + "/link"), token: token)
        request.httpMethod = "POST"
        let (bytes, response) = try await session.bytes(for: request, delegate: NoTransferRedirect())
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse, http.url == request.url else { throw ClientError.invalidResponse }
        if http.statusCode == 401 { throw ClientError.unauthorized }
        guard http.statusCode == 201, http.expectedContentLength <= 4096 else { throw ClientError.invalidResponse }
        var data = Data()
        for try await byte in bytes {
            guard data.count < 4096 else { throw ClientError.invalidResponse }
            data.append(byte)
        }
        let ticket = try JSONDecoder().decode(PlaybackTicket.self, from: data)
        return try ticket.playerURL(endpoint: endpoint, deviceToken: token)
    }
}
