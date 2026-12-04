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
}
