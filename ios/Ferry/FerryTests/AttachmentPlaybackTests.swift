import AVFoundation
import CoreMedia
import XCTest
@testable import Ferry

extension FerryTests {
    func testPlaybackUsesAllowlistedTypeOrGenericBinarySuffixOnly() {
        func kind(_ type: String, _ name: String, size: Int64 = 1) -> PlaybackKind? {
            FileInfo(name: name, mediaType: type, size: size, downloadURL: "").playbackKind
        }
        for type in ["mp4", "m4a", "x-m4a", "mpeg", "mp3", "x-mp3", "aac", "x-aac", "wav", "wave", "x-wav", "vnd.wave", "ogg", "opus", "flac", "x-flac", "webm"] {
            XCTAssertEqual(kind("audio/" + type, "movie.webm"), .audio)
        }
        for type in ["mp4", "x-m4v", "webm", "ogg", "quicktime"] {
            XCTAssertEqual(kind("VIDEO/" + type.uppercased() + "; codecs=example", "song.ogg"), .video)
        }
        for ext in ["mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "weba"] {
            XCTAssertEqual(kind("application/octet-stream", "f." + ext.uppercased()), .audio)
        }
        for ext in ["mp4", "m4v", "webm", "ogv", "mov", "qt"] {
            XCTAssertEqual(kind("application/octet-stream", "f." + ext.uppercased()), .video)
        }
        for type in ["application/octet-stream", "video/mp4", "audio/mp4"] {
            XCTAssertNil(kind(type, "clip.MKV"))
        }
        for type in ["video/matroska", "video/x-matroska", "text/html", "text/html; type=video/mp4", "audio/unknown", "video/x-msvideo", ""] {
            XCTAssertNil(kind(type, "file.mp4"))
        }
        XCTAssertNil(kind("application/octet-stream", "file.mp4.txt"))
        XCTAssertNil(kind("video/mp4", "empty.mp4", size: 0))
        XCTAssertEqual(kind("video/mp4", "large.mp4", size: FerryFileLimit.maxBytes), .video)
        XCTAssertNil(kind("video/mp4", "invalid.mp4", size: FerryFileLimit.maxBytes + 1))
    }

    func testOnlyCanonicalTicketPathsBecomePlayerURLs() throws {
        let endpoint = try ServerEndpoint("https://example.test:9443")
        let ticket = String(repeating: "A", count: 43), prefix = "/api/v1/downloads/"
        let path = prefix + ticket
        for value in ["", "https://other.test" + path, "//other.test" + path, "https://user:pass@example.test" + path,
                      path + "?token=x", path + "#t=1", path + "/status", prefix + "../" + ticket, prefix + "%2F" + ticket,
                      path + "\n", path + "A", String(path.dropLast())] {
            XCTAssertThrowsError(try PlaybackTicket(url: value).playerURL(endpoint: endpoint, deviceToken: "secret"))
        }
        XCTAssertThrowsError(try PlaybackTicket(url: path).playerURL(endpoint: endpoint, deviceToken: ticket))
        let url = try PlaybackTicket(url: path).playerURL(endpoint: endpoint, deviceToken: "secret")
        XCTAssertEqual(url.absoluteString, endpoint.origin + path + "?play=1")
    }

    func testPlaybackTicketPOSTAuthenticatesOnlyTheValidatedFile() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080"), id = String(repeating: "a", count: 32)
        let path = "/api/v1/files/" + id, ticket = "/api/v1/downloads/" + String(repeating: "A", count: 43)
        func file(_ path: String) -> FileInfo { .init(name: "clip.mov", mediaType: "video/quicktime", size: 6, downloadURL: path) }
        URLStub.handler = { _ in XCTFail("Malformed metadata reached the network"); throw URLError(.badURL) }
        defer { URLStub.handler = nil }
        for (badID, badPath) in [(id, "/api/v1/files/other"), ("../other", "/api/v1/files/../other")] {
            do { _ = try await client.playbackURL(endpoint: endpoint, token: "secret", id: badID, file: file(badPath)); XCTFail("Accepted malformed file") }
            catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
        }
        for status in [201, 401, 200] {
            URLStub.handler = { request in
                XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:8080" + path + "/link")
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer secret")
                XCTAssertFalse(request.httpShouldHandleCookies)
                return (HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!,
                        try JSONEncoder().encode(["url": ticket]))
            }
            do {
                let url = try await client.playbackURL(endpoint: endpoint, token: "secret", id: id, file: file(path))
                XCTAssertEqual(status, 201); XCTAssertEqual(url.absoluteString, endpoint.origin + ticket + "?play=1")
            } catch { XCTAssertNotEqual(status, 201); XCTAssertEqual(error as? FerryClient.ClientError, status == 401 ? .unauthorized : .invalidResponse) }
        }
    }

    func testNativePlayerAdvancesAndSeeksThenReleasesItemWhenInactive() async throws {
        // Four seconds of silent mono PCM, only 32 KiB in the test's temp directory.
        let url = FileManager.default.temporaryDirectory.appending(path: "\(UUID().uuidString).wav")
        var wav = Data("RIFF".utf8)
        func write<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { wav.append(contentsOf: $0) } }
        write(UInt32(32_036)); wav.append(Data("WAVEfmt ".utf8)); write(UInt32(16))
        write(UInt16(1)); write(UInt16(1)); write(UInt32(8_000)); write(UInt32(8_000)); write(UInt16(1)); write(UInt16(8))
        wav.append(Data("data".utf8)); write(UInt32(32_000)); wav.append(Data(repeating: 128, count: 32_000))
        try wav.write(to: url); defer { try? FileManager.default.removeItem(at: url) }

        let model = makeModel(client: FerryClient()), source = AttachmentPlayback.Owner(messageID: "one")
        defer { model.setActive(false) }
        model.playback.open(source) { url }
        await waitUntil(timeout: .seconds(5)) {
            if case .playing(let player) = model.playback.phase { return player.currentTime().seconds > 0.1 }; return false
        }
        guard case .playing(let player) = model.playback.phase else { return XCTFail("Player unavailable") }
        XCTAssertGreaterThan(player.currentTime().seconds, 0.1)
        player.pause()
        for position in [2.5, 0.5] {
            let landed: Bool = await player.seek(to: CMTime(seconds: position, preferredTimescale: 8_000), toleranceBefore: .zero, toleranceAfter: .zero)
            XCTAssertTrue(landed); XCTAssertEqual(player.currentTime().seconds, position, accuracy: 0.05)
        }
        model.setActive(false); XCTAssertNil(model.playback.owner); XCTAssertNil(player.currentItem)
    }

    func testPlayBarFollowsTheSentAttachmentPausesSeeksAndGoesWhenPlaybackEndsOrCloses() async throws {
        // Three seconds of silent mono PCM in the test's temp directory.
        let url = FileManager.default.temporaryDirectory.appending(path: "\(UUID().uuidString).wav")
        var wav = Data("RIFF".utf8)
        func write<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { wav.append(contentsOf: $0) } }
        write(UInt32(24_036)); wav.append(Data("WAVEfmt ".utf8)); write(UInt32(16))
        write(UInt16(1)); write(UInt16(1)); write(UInt32(8_000)); write(UInt32(8_000)); write(UInt16(1)); write(UInt16(8))
        wav.append(Data("data".utf8)); write(UInt32(24_000)); wav.append(Data(repeating: 128, count: 24_000))
        try wav.write(to: url); defer { try? FileManager.default.removeItem(at: url) }

        let playback = AttachmentPlayback()
        defer { playback.stop() }
        // A composer preview never shows the bar, nor does a row's player while the bar is turned off.
        playback.open(.init(messageID: "draft", local: true), title: "Draft.m4a") { url }
        XCTAssertFalse(playback.showsBar)
        playback.open(.init(messageID: "one", row: UUID()), title: "Harbor tone.wav") { url }
        XCTAssertFalse(playback.showsBar)
        let sent = try JSONDecoder().decode(MessagePayload.self, from: Data("""
        {"id":"one","sequence":7,"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z","file":{"name":"Harbor tone.wav","media_type":"audio/wav","size":24044,"download_url":"/api/v1/files/one"}}
        """.utf8))
        playback.requestReveal(); XCTAssertNil(playback.reveal) // A row-owned player has no bar to go from.
        playback.open(.init(messageID: "one"), title: "Harbor tone.wav", message: sent) { url }
        XCTAssertTrue(playback.showsBar); XCTAssertEqual(playback.title, "Harbor tone.wav") // while opening
        // Go to message hands the chat this exact message once.
        playback.requestReveal(); let request = try XCTUnwrap(playback.reveal)
        XCTAssertEqual(request.message, sent)
        playback.requestReveal(); XCTAssertNotEqual(playback.reveal, request) // each tap is its own request
        playback.finishReveal(request); XCTAssertNotNil(playback.reveal)
        playback.finishReveal(try XCTUnwrap(playback.reveal)); XCTAssertNil(playback.reveal)
        await waitUntil(timeout: .seconds(5)) { playback.playing && playback.elapsed > 0.2 && playback.duration > 2.5 }
        XCTAssertEqual(playback.duration, 3, accuracy: 0.1)
        playback.toggle()
        await waitUntil(timeout: .seconds(2)) { !playback.playing }
        XCTAssertTrue(playback.showsBar, "Pausing keeps the bar")
        playback.seek(to: 2.6); XCTAssertEqual(playback.elapsed, 2.6, accuracy: 0.01)
        playback.toggle()
        await waitUntil(timeout: .seconds(3)) { playback.ended }
        XCTAssertFalse(playback.showsBar, "Finished playback hides the bar"); XCTAssertFalse(playback.playing)
        XCTAssertEqual(playback.owner, AttachmentPlayback.Owner(messageID: "one")) // The row keeps its native controls.
        playback.requestReveal(); XCTAssertNil(playback.reveal) // finished: the bar is gone
        playback.stop(); XCTAssertNil(playback.owner); XCTAssertFalse(playback.showsBar); XCTAssertEqual(playback.title, "")
        XCTAssertNil(playback.message)
    }

    func testUnreadableMediaLeavesPlayerInRetryableFailureState() async throws {
        let url = FileManager.default.temporaryDirectory.appending(path: "\(UUID().uuidString).mp4")
        try Data("not a movie".utf8).write(to: url); defer { try? FileManager.default.removeItem(at: url) }
        let playback = AttachmentPlayback(), source = AttachmentPlayback.Owner(messageID: "bad")
        defer { playback.stop() }
        playback.open(source) { url }
        await waitUntil(timeout: .seconds(5)) { if case .failed = playback.phase { return true }; return false }
        guard case .failed = playback.phase else { return XCTFail("Unsupported media did not surface a failure") }
        XCTAssertEqual(playback.owner, source)
    }

    func testLateTicketCannotReplaceNewSurfaceAndOnlyExplicitRetryOpensAgain() async throws {
        let playback = AttachmentPlayback()
        // A later tap on another message (any surface) owns the player; the first one's late ticket can't replace it.
        let chat = AttachmentPlayback.Owner(messageID: "one"), hit = AttachmentPlayback.Owner(messageID: "two")
        var pending: CheckedContinuation<URL, Never>?, returned = false, calls = 0
        playback.open(chat) {
            defer { returned = true }
            return await withCheckedContinuation { pending = $0 }
        }
        await waitUntil { pending != nil }
        let old = try XCTUnwrap(pending)
        playback.open(hit) { calls += 1; throw URLError(.notConnectedToInternet) }
        playback.open(hit) { XCTFail("Repeated tap while opening"); throw CancellationError() }
        playback.stop(ifOwnedBy: chat)
        old.resume(returning: URL(fileURLWithPath: "/not-media"))
        await waitUntil { if case .failed = playback.phase { return returned }; return false }
        XCTAssertTrue(returned); XCTAssertEqual(playback.owner, hit); XCTAssertEqual(calls, 1)
        guard case .failed = playback.phase else { return XCTFail("The visible row lost its failure") }
        playback.open(hit) { calls += 1; throw URLError(.notConnectedToInternet) }
        await waitUntil { calls == 2 }; XCTAssertEqual(calls, 2)
        playback.stop(ifOwnedBy: hit); XCTAssertNil(playback.owner)
    }
}
