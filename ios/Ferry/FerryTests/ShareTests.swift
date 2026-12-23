import UniformTypeIdentifiers
import XCTest
@testable import Ferry

@MainActor final class ShareTests: XCTestCase {
    func testReceiptAndPhotoRequireDestinationAndSendAndResumeAtFailure() async throws {
        let settings = try TransferFile()
        let receipt = try provider("receipt.pdf", .pdf, bytes: [1, 2])
        let photo = try provider("camera.png", .png, bytes: [3, 4, 5])
        var completed = false
        let model = try share([receipt, photo], settings: settings) { completed = $0 }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertNil(model.error)
        XCTAssertEqual(model.timelines.map(\.name), ["Default", "Receipts"])
        XCTAssertNil(model.selection)
        let originals = try XCTUnwrap(model.queue?.files)
        XCTAssertEqual(originals.map(\.name), ["receipt.pdf", "camera.png"])
        XCTAssertEqual(originals.map(\.mediaType), ["application/pdf", "image/png"])
        XCTAssertEqual(originals.map(\.size), [2, 3])
        let batch = try XCTUnwrap(originals.first?.batchID)
        XCTAssertEqual(originals.last?.batchID, batch)
        model.send()
        XCTAssertNil(model.work, "No implicit Default")
        model.selection = ShareProtocol.agent
        model.send()
        XCTAssertNil(model.work, "A protected timeline must not accept a share")
        model.selection = ShareProtocol.destination
        XCTAssertEqual(ShareProtocol.posts.count, 0)
        model.send()
        model.send()
        await model.work?.value
        XCTAssertFalse(completed)
        XCTAssertNotNil(model.error)
        XCTAssertEqual(model.queue?.confirmed, 1)
        XCTAssertEqual(model.queue?.files.map(\.name), ["camera.png"])
        XCTAssertEqual(ShareProtocol.posts.count, 2)
        model.selection = "default"
        model.send()
        XCTAssertNil(model.work, "A partial send must keep its destination")
        model.selection = ShareProtocol.destination
        model.send()
        await model.work?.value
        XCTAssertTrue(completed)
        XCTAssertEqual(model.queue?.confirmed, 2)
        XCTAssertEqual(model.queue?.isEmpty, true)
        XCTAssertEqual(ShareProtocol.posts.count, 3)
        for request in ShareProtocol.posts {
            XCTAssertEqual(request.url?.path, "/api/v1/timelines/\(ShareProtocol.destination)/messages/file")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer test-device")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Ferry-Batch-ID"), batch)
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Ferry-Expires-In"), "300")
        }
    }

    func testConnectionRetirementAndHostCancellationBlockSend() async throws {
        let settings = try TransferFile()
        let model = try share([provider("receipt.pdf", .pdf, bytes: [1, 2])], settings: settings) { _ in XCTFail("Unexpected send") }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertNil(model.error)
        model.selection = ShareProtocol.destination
        model.send()
        model.interrupt()
        await model.work?.value
        XCTAssertEqual(model.queue?.files.count, 1)
        XCTAssertTrue(ShareProtocol.posts.isEmpty)
        try ShareConnection.remove(at: settings.url)
        model.send()
        await model.work?.value
        XCTAssertNotNil(model.error)
        XCTAssertTrue(ShareProtocol.posts.isEmpty)
    }

    func testLockBlocksCatalogUntilVerifiedAndChangesInvalidateReview() async throws {
        let suite = "FerryShareTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let lock = LocalLock(defaults: defaults)
        try await lock.configure(current: "", replacement: "local")
        let settings = try TransferFile()
        let model = try share([provider("receipt.pdf", .pdf, bytes: [1, 2])], settings: settings, record: lock.shareRecord()) { _ in XCTFail() }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        XCTAssertTrue(model.needsPassword)
        model.prepare(password: "wrong")
        await model.work?.value
        XCTAssertTrue(model.needsPassword)
        XCTAssertTrue(model.timelines.isEmpty)
        model.prepare(password: "local")
        await model.work?.value
        XCTAssertFalse(model.needsPassword)
        XCTAssertFalse(model.timelines.isEmpty)
        model.selection = ShareProtocol.destination
        try ShareConnection(origin: "http://example.test", deviceID: "other", lockRecord: Data(), expiresIn: nil).save(to: settings.url)
        model.send()
        await model.work?.value
        XCTAssertNotNil(model.error)
        XCTAssertTrue(ShareProtocol.posts.isEmpty)
    }

    func testMissingExpiryStopsTheBatchAndDoesNotReplayOrContinue() async throws {
        let settings = try TransferFile()
        let model = try share([provider("one.pdf", .pdf, bytes: [1, 2]), provider("two.pdf", .pdf, bytes: [3, 4])],
                              settings: settings) { _ in XCTFail("Keep the warning and unsent file visible") }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        model.selection = "default"
        model.send()
        await model.work?.value
        XCTAssertEqual(model.queue?.expiryIgnored, true)
        XCTAssertEqual(model.queue?.confirmed, 1)
        XCTAssertEqual(model.queue?.files.map(\.name), ["two.pdf"])
        model.send()
        XCTAssertNil(model.work)
        XCTAssertEqual(ShareProtocol.posts.count, 1)
    }

    func testSharedTextPreservesWhitespaceAndWarnsAboutUnconfirmedExpiry() async throws {
        let settings = try TransferFile()
        let value = "  receipt  "
        let provider = NSItemProvider(object: value as NSString)
        let model = try share([provider], settings: settings) { _ in XCTFail("Keep the expiry warning visible") }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertEqual(model.queue?.text, value)
        model.selection = "default"
        model.send()
        await model.work?.value
        XCTAssertNil(model.error)
        XCTAssertEqual(model.queue?.isEmpty, true)
        XCTAssertEqual(model.queue?.expiryIgnored, true)
        XCTAssertEqual(ShareProtocol.posts.map(\.url?.path), ["/api/v1/messages/text"])
    }

    func testSharedWebLinkIsTextWithoutFollowingTheLink() async throws {
        let link = try XCTUnwrap(URL(string: "https://example.test/receipt?order=1"))
        let provider = NSItemProvider(object: link as NSURL)
        let request = try await ShareRequest.load([provider], limit: 1)
        guard case .text(let value) = request else { return XCTFail("A web link is a text message") }
        XCTAssertEqual(value, link.absoluteString)
    }

    func testPhotoKeepsItsOriginalFormatAndFileName() async throws {
        let jpeg = try TransferFile(name: "IMG_0111.jpeg"), heic = try TransferFile(name: "IMG_0111.HEIC")
        try Data([1]).write(to: jpeg.url); try Data([1, 2]).write(to: heic.url)
        let photo = NSItemProvider()
        for (type, source) in [(UTType.jpeg, jpeg), (.heic, heic)] {
            photo.registerFileRepresentation(forTypeIdentifier: type.identifier, fileOptions: [], visibility: .all) { completion in
                completion(source.url, false, nil)
                return nil
            }
        }
        guard case .files(let files) = try await ShareRequest.load([photo], limit: 32) else { return XCTFail("A photo is a file") }
        XCTAssertEqual(files.map(\.name), ["IMG_0111.HEIC"])
        XCTAssertEqual(files.map(\.size), [2])
        XCTAssertEqual(files.map(\.mediaType), ["image/heic"])
    }

    func testCaptionYieldsToFilesAndTextJoinsItsLink() async throws {
        let link = try XCTUnwrap(URL(string: "https://example.test/receipt"))
        let caption = NSItemProvider(object: "Paid" as NSString), url = NSItemProvider(object: link as NSURL)
        guard case .files(let files) = try await ShareRequest.load([caption, provider("receipt.pdf", .pdf, bytes: [1])], limit: 32)
        else { return XCTFail("Files win over a caption") }
        XCTAssertEqual(files.map(\.name), ["receipt.pdf"])
        guard case .text(let joined) = try await ShareRequest.load([caption, url], limit: 32) else { return XCTFail() }
        XCTAssertEqual(joined, "Paid\nhttps://example.test/receipt")
    }

    func testATitleEndingInADotNumberStillGetsTheFileExtension() throws {
        let source = try TransferFile(name: "download.pdf")
        try Data([1]).write(to: source.url)
        XCTAssertEqual(try DroppedFile(copying: source.url, name: "Statement 2026.12").url.lastPathComponent, "Statement 2026.12.pdf")
        XCTAssertEqual(try DroppedFile(copying: source.url, name: "scan.png").url.lastPathComponent, "scan.png")
    }

    func testBatchLimitsAndTextBoundaries() async throws {
        let item = try provider("receipt.pdf", .pdf, bytes: [1, 2])
        for providers in [[], Array(repeating: item, count: 17), [item]] {
            do { _ = try await ShareRequest.load(providers, limit: 1); XCTFail("Count or file size must reject intake") }
            catch { XCTAssertTrue(error is TransferIssue) }
        }
        XCTAssertThrowsError(try ShareRequest.textMessage("  \n"))
        XCTAssertThrowsError(try ShareRequest.textMessage(String(repeating: "é", count: 32_769)))
        let source = "  https://example.test/receipt  "
        guard case .text(let text) = try ShareRequest.textMessage(source) else { return XCTFail() }
        XCTAssertEqual(text, source)
    }

    private func provider(_ name: String, _ type: UTType, bytes: [UInt8]) throws -> NSItemProvider {
        let source = try TransferFile(name: name)
        try Data(bytes).write(to: source.url)
        let provider = NSItemProvider()
        provider.suggestedName = name
        provider.registerFileRepresentation(forTypeIdentifier: type.identifier, fileOptions: [], visibility: .all) { completion in
            completion(source.url, false, nil)
            return nil
        }
        return provider
    }

    private func share(_ providers: [NSItemProvider], settings: TransferFile, record: Data = Data(),
                       finish: @escaping (Bool) -> Void) throws -> ShareModel {
        let connection = ShareConnection(origin: "http://example.test", deviceID: "phone", lockRecord: record, expiresIn: 300)
        try connection.save(to: settings.url)
        let store = ShareConnectionStore(file: settings.url, credentials: ShareCredentials())
        let config = URLSessionConfiguration.ephemeral
        ShareProtocol.posts = []
        config.protocolClasses = [ShareProtocol.self]
        return ShareModel(providers: providers, store: store, config: config, finish: finish)
    }
}

@MainActor private struct ShareCredentials: CredentialStoring {
    func token(for origin: String) throws -> String? { origin == "http://example.test" ? "test-device" : nil }
    func save(token: String, for origin: String) throws { XCTFail() }
    func removeToken(for origin: String) throws { XCTFail() }
    func removeAll() throws { XCTFail() }
}

/// Each request is awaited before the next starts, including a retry after the second file fails.
private final class ShareProtocol: URLProtocol, @unchecked Sendable {
    static let destination = String(repeating: "1", count: 32)
    static let agent = String(repeating: "2", count: 32)
    nonisolated(unsafe) static var posts: [URLRequest] = []
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}
    override func startLoading() {
        let body: String
        var status = 200
        switch request.url?.path {
        case "/api/v1/session":
            body = #"{"device":{"id":"phone"},"max_file_bytes":32}"#
        case "/api/v1/timelines":
            body = """
            {"timelines":[{"id":"default","name":"Default"},{"id":"\(Self.destination)","name":"Receipts"},
                {"id":"\(Self.agent)","name":"Agent","protected":true}]}
            """
        case "/api/v1/messages/file":
            Self.posts.append(request)
            status = 201
            body = """
            {"id":"\(Self.destination)","kind":"file","sequence":1,"file":{"size":2}}
            """
        case "/api/v1/messages/text":
            Self.posts.append(request)
            status = 201
            body = """
            {"id":"\(Self.destination)","kind":"text","sequence":1,"text":"  receipt  "}
            """
        default:
            Self.posts.append(request)
            let n = Self.posts.count
            status = n == 2 ? 503 : 201
            let id = String(repeating: String(n), count: 32)
            body = """
            {"id":"\(id)","kind":"file","sequence":\(n),"expires_at":"2031-01-01T00:00:00Z","file":{"size":\(n == 1 ? 2 : 3)}}
            """
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}
