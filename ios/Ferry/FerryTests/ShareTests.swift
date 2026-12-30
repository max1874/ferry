import UniformTypeIdentifiers
import XCTest
@testable import Ferry

// Keep Foundation's PDF data registration, but force the first, file-based
// request to return the same nested copy failure observed in the simulator.
nonisolated private final class CopyFailureProvider: NSItemProvider {
    override func loadFileRepresentation(forTypeIdentifier typeIdentifier: String,
        completionHandler: @escaping @Sendable (URL?, (any Error)?) -> Void) -> Progress {
        precondition(typeIdentifier == UTType.pdf.identifier)
        let missing = NSError(domain: NSItemProvider.errorDomain, code: -1)
        let copy = NSError(domain: NSItemProvider.errorDomain, code: -1,
                           userInfo: [NSUnderlyingErrorKey: missing])
        let failure = NSError(domain: NSItemProvider.errorDomain,
                              code: NSItemProvider.ErrorCode.itemUnavailableError.rawValue,
                              userInfo: [NSUnderlyingErrorKey: copy])
        completionHandler(nil, failure)
        return Progress(totalUnitCount: 1)
    }
}

@MainActor final class ShareTests: XCTestCase {
    func testSeveralTimelinesRequireAChoiceBeforeAnythingIsSent() async throws {
        let share = try await Fixture([provider("receipt.pdf", .pdf, bytes: [1, 2]), provider("camera.png", .png, bytes: [3, 4, 5])],
                                      timelines: [("default", "Default"), (ShareProtocol.destination, "Receipts")])
        let model: ShareModel = share.model
        model.start()
        await model.work?.value
        XCTAssertNil(model.error)
        XCTAssertNil(model.selection)
        XCTAssertEqual(model.queue?.files.map(\.name), ["receipt.pdf", "camera.png"])
        model.send()
        XCTAssertNil(model.work, "No implicit Default")
        XCTAssertTrue(share.outbox.items().isEmpty)
        model.selection = ShareProtocol.destination
        model.send()
        model.send()
        await model.work?.value
        XCTAssertEqual(share.finished, [true])
        await share.settle(0)
        let posts = ShareProtocol.posts
        XCTAssertEqual(posts.map(\.url?.path), Array(repeating: "/api/v1/timelines/\(ShareProtocol.destination)/messages/file", count: 2))
        XCTAssertEqual(Set(posts.map { $0.value(forHTTPHeaderField: "X-Ferry-Send-ID") }).count, 2)
        XCTAssertEqual(Set(posts.map { $0.value(forHTTPHeaderField: "X-Ferry-Batch-ID") }).count, 1)
        for request in posts {
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer test-device")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Ferry-Expires-In"), "300")
        }
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: share.directory.url.path), [])
    }

    func testTheOnlyTimelineTakesTheShareWithoutAChoiceOrAQuestionToTheServer() async throws {
        let share = try await Fixture([NSItemProvider(object: "  receipt  " as NSString)])
        share.model.start()
        await share.model.work?.value
        XCTAssertNil(share.model.error)
        XCTAssertEqual(share.finished, [true])
        await share.settle(0)
        XCTAssertEqual(ShareProtocol.posts.map(\.url?.path), ["/api/v1/messages/text"])
        XCTAssertEqual(ShareProtocol.reads, 0)
    }

    func testARecordFromAnEarlierVersionReadsTheTimelines() async throws {
        let share = try await Fixture([provider("receipt.pdf", .pdf, bytes: [1, 2])], timelines: nil)
        share.model.start()
        await share.model.work?.value
        XCTAssertEqual(ShareProtocol.reads, 1)
        XCTAssertEqual(share.finished, [true])
        await share.settle(0)
        XCTAssertEqual(ShareProtocol.posts.count, 1)
    }

    func testARefusedItemStaysAndIsSentAgainUnderTheSameID() async throws {
        let share = try await Fixture([provider("receipt.pdf", .pdf, bytes: [1, 2])])
        ShareProtocol.refusal = (413, "payload_too_large")
        share.model.start()
        await share.model.work?.value
        XCTAssertEqual(share.finished, [true], "The sheet does not wait for the answer")
        await share.settle(1)
        let item = try XCTUnwrap(share.outbox.items().first)
        XCTAssertEqual(item.outcome, .failed("“receipt.pdf” is larger than this server accepts."))
        ShareProtocol.refusal = nil
        try share.outbox.send([item], token: "test-device")
        await share.settle(0)
        XCTAssertEqual(ShareProtocol.posts.count, 2)
        XCTAssertEqual(Set(ShareProtocol.posts.map { $0.value(forHTTPHeaderField: "X-Ferry-Send-ID") }), [item.id])
    }

    func testOutcomesOfAnAnswer() throws {
        func outcome(_ status: Int?, _ body: String = "", image: Bool = false, expires: Int? = nil) -> OutboxItem.Outcome? {
            OutboxItem(id: OutboxItem.newID(), owner: "sign-in", origin: "http://example.test", timelineName: "Default", name: "a.png",
                       url: URL(string: "http://example.test/")!, contentType: "text/plain", size: 1, isImage: image, batchID: nil, expiresIn: expires)
                .outcome(status: status, answer: Data(body.utf8), error: nil)
        }
        let id = String(repeating: "1", count: 32)
        XCTAssertNil(outcome(201, #"{"id":"\#(id)"}"#))
        XCTAssertNil(outcome(409, #"{"error":{"code":"already_sent","message":"sent"}}"#))
        XCTAssertEqual(outcome(409, #"{"error":{"code":"other","message":"No."}}"#), .failed("No."))
        XCTAssertEqual(outcome(201, #"{"id":"\#(id)"}"#, expires: 300), .notice(MessageExpiry.ignored))
        guard case .notice = outcome(201, #"{"id":"\#(id)","file":{"presentation":"file"}}"#, image: true) else { return XCTFail("Say that the photo became a file") }
        for (status, body) in [(nil, ""), (200, "<html>"), (401, ""), (502, "")] as [(Int?, String)] {
            guard case .failed = outcome(status, body) else { return XCTFail("\(String(describing: status)) confirms nothing") }
        }
    }

    func testLateAndLostAnswers() async throws {
        let share = try await Fixture([])
        try FileManager.default.createDirectory(at: share.directory.url, withIntermediateDirectories: true)
        func add(_ deadline: Date) throws -> OutboxItem {
            var item = OutboxItem(id: OutboxItem.newID(), owner: "sign-in", origin: "http://example.test", timelineName: "Default", name: "a.txt",
                                  url: URL(string: "http://example.test/")!, contentType: "text/plain", size: 1, isImage: false, batchID: nil, expiresIn: nil)
            item.deadline = deadline
            try JSONEncoder().encode(item).write(to: share.directory.url.appending(path: item.id + ".json"))
            return item
        }
        let removed = try add(.distantFuture)
        share.outbox.remove([removed])
        share.outbox.settle(removed.id, status: 500, error: nil)
        XCTAssertTrue(share.outbox.items().isEmpty)
        let lost = try add(.distantPast), waiting = try add(.distantFuture)
        share.outbox.reconnect()
        XCTAssertEqual(share.outbox.items().filter(\.failed).map(\.id), [lost.id])
        XCTAssertNil(share.outbox.items().first { $0.id == waiting.id }?.outcome)
        share.outbox.settle(lost.id, status: 409, answer: Data(#"{"error":{"code":"already_sent","message":"sent"}}"#.utf8), error: nil)
        XCTAssertEqual(share.outbox.items().map(\.id), [waiting.id], "A late answer corrects a share counted as lost")
    }

    func testAChangedConnectionStopsAReviewedShare() async throws {
        let share = try await Fixture([provider("receipt.pdf", .pdf, bytes: [1, 2])], timelines: [("default", "Default"), (ShareProtocol.destination, "Receipts")])
        share.model.start()
        await share.model.work?.value
        share.model.selection = ShareProtocol.destination
        try ShareConnection.remove(at: share.settings.url)
        share.model.send()
        await share.model.work?.value
        XCTAssertNotNil(share.model.error)
        XCTAssertTrue(share.finished.isEmpty)
        XCTAssertTrue(share.outbox.items().isEmpty)
        XCTAssertTrue(ShareProtocol.posts.isEmpty)
    }

    func testTheLocalLockHoldsTheShareUntilVerified() async throws {
        let suite = "FerryShareTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let lock = LocalLock(defaults: defaults)
        try await lock.configure(current: "", replacement: "local")
        let share = try await Fixture([provider("receipt.pdf", .pdf, bytes: [1, 2])], record: lock.shareRecord())
        share.model.start()
        XCTAssertTrue(share.model.needsPassword)
        share.model.prepare(password: "wrong")
        await share.model.work?.value
        XCTAssertTrue(share.model.needsPassword)
        XCTAssertTrue(share.outbox.items().isEmpty)
        share.model.prepare(password: "local")
        await share.model.work?.value
        XCTAssertEqual(share.finished, [true])
        await share.settle(0)
        XCTAssertEqual(ShareProtocol.posts.count, 1)
    }

    func testSharedWebLinkIsTextWithoutFollowingTheLink() async throws {
        let link = try XCTUnwrap(URL(string: "https://example.test/receipt?order=1"))
        let provider = NSItemProvider(object: link as NSURL)
        let request = try await ShareRequest.load([provider], limit: 1)
        guard case .text(let value) = request else { return XCTFail("A web link is a text message") }
        XCTAssertEqual(value, link.absoluteString)
    }

    func testSharedLinkRejectsNonWebSchemes() async throws {
        let link = try XCTUnwrap(URL(string: "ftp://example.test/receipt"))
        let provider = NSItemProvider(object: link as NSURL)
        do {
            _ = try await ShareRequest.load([provider], limit: 1)
            XCTFail("Only HTTP(S) links can become messages")
        } catch {
            XCTAssertTrue(error is TransferIssue)
        }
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

    func testARawPhotoIsSentAsItsOwnFile() async throws {
        let type = try XCTUnwrap(UTType("com.adobe.raw-image"))
        guard case .files(let files) = try await ShareRequest.load([provider("IMG_0112.dng", type, bytes: [1, 2, 3])], limit: 32)
        else { return XCTFail("A photo is a file") }
        XCTAssertEqual(files.map(\.name), ["IMG_0112.dng"])
        XCTAssertEqual(files.map(\.size), [3])
    }

    func testAnInMemoryImageArrivesAsAnImageAndKeepsItsOrientation() async throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let upright = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 4), format: format).image { $0.fill(CGRect(x: 0, y: 0, width: 8, height: 4)) }
        let sideways = UIImage(cgImage: try XCTUnwrap(upright.cgImage), scale: 1, orientation: .right)
        for (image, name, type) in [(upright, "image.png", "image/png"), (sideways, "image.jpg", "image/jpeg")] {
            // What the share sheet hands over; NSItemProvider(object:) would offer encoded files instead.
            let provider = NSItemProvider(item: image, typeIdentifier: UTType.image.identifier)
            guard case .files(let files) = try await ShareRequest.load([provider], limit: 1 << 20), let file = files.first,
                  case .pasted(let data) = file.contents else { return XCTFail("An image is a file") }
            XCTAssertEqual(file.name, name)
            XCTAssertEqual(file.mediaType, type)
            XCTAssertEqual(UIImage(data: data)?.size, image.size)
        }
    }

    func testATitleEndingInADotNumberStillGetsTheFileExtension() throws {
        let source = try TransferFile(name: "download.pdf")
        try Data([1]).write(to: source.url)
        XCTAssertEqual(try DroppedFile(copying: source.url, name: "Statement 2026.12").url.lastPathComponent, "Statement 2026.12.pdf")
        XCTAssertEqual(try DroppedFile(copying: source.url, name: "scan.png").url.lastPathComponent, "scan.png")
    }

    func testALinkRepeatedInItsTextIsSentOnce() async throws {
        let link = try XCTUnwrap(URL(string: "https://example.test/receipt"))
        let url = NSItemProvider(object: link as NSURL), repeated = "Paid https://example.test/receipt"
        guard case .text(let once) = try await ShareRequest.load([NSItemProvider(object: repeated as NSString), url], limit: 128),
              case .text(let joined) = try await ShareRequest.load([NSItemProvider(object: "Paid" as NSString), url], limit: 128)
        else { return XCTFail("Text and its link are one message") }
        XCTAssertEqual(once, repeated)
        XCTAssertEqual(joined, "Paid\nhttps://example.test/receipt")
    }

    func testFileOnlyPDFSurvivesRemovalOfTheOriginal() async throws {
        let original = try TransferFile(name: "Receipt.pdf")
        let bytes = Data("%PDF-1.7\noriginal".utf8)
        try bytes.write(to: original.url)
        let source = NSItemProvider()
        source.suggestedName = original.url.lastPathComponent
        source.registerFileRepresentation(forTypeIdentifier: UTType.pdf.identifier, fileOptions: [], visibility: .all) { reply in
            reply(original.url, false, nil)
            return nil
        }
        let request = try await ShareRequest.load([source], limit: Int64(bytes.count))
        guard case .files(let files) = request, files.count == 1, let pdf = files.first else {
            return XCTFail("Expected one PDF")
        }
        try FileManager.default.removeItem(at: original.url)
        XCTAssertEqual(pdf.name, "Receipt.pdf")
        XCTAssertEqual(pdf.mediaType, "application/pdf")
        switch pdf.contents {
        case .dropped(let copy): XCTAssertEqual(try Data(contentsOf: copy.url), bytes)
        case .snapshot(let copy, false): XCTAssertEqual(try Data(contentsOf: copy.url), bytes)
        default: XCTFail("Expected a private PDF copy")
        }
    }

    func testFailedPDFCopyUsesOriginalBytesAndStillEnforcesFileLimit() async throws {
        let source = CopyFailureProvider()
        source.suggestedName = "Receipt.pdf"
        let bytes = Data("%PDF-1.7\noriginal".utf8)
        source.registerDataRepresentation(forTypeIdentifier: UTType.pdf.identifier, visibility: .all) { reply in
            reply(bytes, nil)
            return nil
        }
        // A second advertised representation selects the normal file export path.
        source.registerDataRepresentation(forTypeIdentifier: UTType.fileURL.identifier, visibility: .all) { reply in
            XCTFail("Unexpected raw file URL request")
            reply(nil, CocoaError(.fileNoSuchFile))
            return nil
        }
        let size = Int64(bytes.count)
        let request = try await ShareRequest.load([source], limit: size)
        guard case .files(let selection) = request, selection.count == 1, let pdf = selection.first,
              case .snapshot(let owner, false) = pdf.contents else { return XCTFail("Missing private PDF snapshot") }
        XCTAssertEqual(pdf.name, "Receipt.pdf")
        XCTAssertEqual(pdf.mediaType, "application/pdf")
        XCTAssertEqual(pdf.size, size)
        XCTAssertEqual(try Data(contentsOf: owner.url), bytes)
        do {
            _ = try await ShareRequest.load([source], limit: size - 1)
            XCTFail("An oversized PDF must not reach review")
        } catch let failure as TransferIssue {
            XCTAssertTrue(failure.message.contains("too large"))
        }
    }

    func testUnavailableDocumentStopsTheWholeShareBeforeReview() async throws {
        let first = try provider("photo.png", .png, bytes: [1, 2])
        let missing = NSItemProvider()
        missing.registerFileRepresentation(forTypeIdentifier: UTType.pdf.identifier, fileOptions: [], visibility: .all) { reply in
            reply(nil, false, NSError(domain: NSItemProvider.errorDomain, code: NSItemProvider.ErrorCode.itemUnavailableError.rawValue))
            return nil
        }
        let share = try await Fixture([first, missing])
        share.model.start()
        await share.model.work?.value
        XCTAssertNil(share.model.queue)
        XCTAssertTrue(share.model.error?.contains("Save it to Files") == true)
        XCTAssertTrue(share.outbox.items().isEmpty)
    }

    func testSharesMoreThanSixteenFilesAndIgnoresTheCaption() async throws {
        let caption = NSItemProvider(object: "This is a caption" as NSString)
        let items = try (0..<17).map { try provider("receipt-\($0).pdf", .pdf, bytes: [1, 2]) }
        let request = try await ShareRequest.load([caption] + items, limit: 2)
        guard case .files(let files) = request else { return XCTFail() }
        XCTAssertEqual(files.map(\.name), items.compactMap(\.suggestedName))
        for providers in [[NSItemProvider](), [items[0]]] {
            do { _ = try await ShareRequest.load(providers, limit: 1); XCTFail("Empty or oversized selection") }
            catch { XCTAssertTrue(error is TransferIssue) }
        }
    }

    func testMultipleTextsAndLinksKeepOrderAndWhitespace() async throws {
        let source = "  receipt  "
        let link = try XCTUnwrap(URL(string: "https://example.test/receipt"))
        let providers = [NSItemProvider(object: source as NSString), NSItemProvider(object: link as NSURL)]
        let request = try await ShareRequest.load(providers, limit: 1)
        guard case .text(let text) = request else { return XCTFail() }
        XCTAssertEqual(text, source + "\n" + link.absoluteString)
    }

    func testTextBoundariesAndConvertedFileLimit() async throws {
        do {
            _ = try await ShareRequest.textMessage("  \n", limit: 1)
            XCTFail("Blank text must not be posted")
        } catch { XCTAssertTrue(error is TransferIssue) }
        let boundary = String(repeating: "é", count: 32_768)
        guard case .text(let text) = try await ShareRequest.textMessage(boundary, limit: 1) else { return XCTFail() }
        XCTAssertEqual(text, boundary)
        let long = boundary + "!"
        do {
            _ = try await ShareRequest.textMessage(long, limit: 65_536)
            XCTFail("Generated file exceeds the server limit")
        } catch { XCTAssertTrue(error is TransferIssue) }
        guard case .files(let files) = try await ShareRequest.textMessage(long, limit: 65_537) else { return XCTFail() }
        XCTAssertEqual(files.count, 1)
        let file = try XCTUnwrap(files.first)
        XCTAssertEqual(file.name, "Shared text.txt")
        XCTAssertEqual(file.mediaType, "text/plain")
        guard case .snapshot(let owner, false) = file.contents else { return XCTFail("Expected private file") }
        XCTAssertEqual(try Data(contentsOf: owner.url), Data(long.utf8))
        let body = try await TransferIO.multipart(file, header: Data(), trailer: Data())
        XCTAssertEqual(try Data(contentsOf: body.url), Data(long.utf8))
    }

    func testLargeSelectionSplitsIntoDownloadableGroups() throws {
        let selection = (0..<401).map { SelectedFile(pasted: Data([1]), name: "\($0).txt", mediaType: "text/plain") }
        let queue = ShareQueue(.files(selection), expiresIn: 300)
        let first = try XCTUnwrap(queue.files[0].batchID)
        let second = try XCTUnwrap(queue.files[200].batchID)
        XCTAssertNotEqual(first, second)
        XCTAssertTrue(queue.files[..<200].allSatisfy { $0.batchID == first })
        XCTAssertTrue(queue.files[200..<400].allSatisfy { $0.batchID == second })
        XCTAssertNil(queue.files[400].batchID)
        XCTAssertTrue(queue.files.allSatisfy { $0.expiresIn == 300 })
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
}

/// One share against a scripted server, with an ordinary session in place of the system's background one.
@MainActor private final class Fixture {
    let settings: TransferFile, directory: TransferFile
    let outbox: ShareOutbox
    private(set) var model: ShareModel!
    private(set) var finished: [Bool] = []

    init(_ providers: [NSItemProvider], timelines: [(String, String)]? = [("default", "Default")], record: Data = Data()) async throws {
        settings = try TransferFile()
        directory = try TransferFile()
        try ShareConnection(origin: "http://example.test", deviceID: "phone", lockRecord: record, expiresIn: 300,
                            timelines: timelines?.map { ShareTimeline(id: $0.0, name: $0.1) }, fileLimit: 32).save(to: settings.url)
        ShareProtocol.posts = []
        ShareProtocol.reads = 0
        ShareProtocol.refusal = nil
        outbox = ShareOutbox(directory: directory.url) { _ in ShareProtocol.configuration }
        outbox.onSettled {}
        model = ShareModel(providers: providers, store: ShareConnectionStore(file: settings.url, credentials: ShareCredentials()),
                           outbox: outbox, config: ShareProtocol.configuration) { [weak self] in self?.finished.append($0) }
    }

    /// Waits until every item has its answer and `left` of them remain.
    func settle(_ left: Int) async {
        for _ in 0..<500 {
            let items = outbox.items()
            if items.count == left, items.allSatisfy({ $0.outcome != nil }) { return }
            try? await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("Items without an answer: \(outbox.items())")
    }
}

@MainActor private struct ShareCredentials: CredentialStoring {
    func token(for origin: String) throws -> String? { origin == "http://example.test" ? "test-device" : nil }
    func save(token: String, for origin: String) throws { XCTFail() }
    func removeToken(for origin: String) throws { XCTFail() }
    func removeAll() throws { XCTFail() }
}

private nonisolated final class ShareProtocol: URLProtocol, @unchecked Sendable {
    static let destination = String(repeating: "1", count: 32)
    nonisolated(unsafe) static var posts: [URLRequest] = []
    nonisolated(unsafe) static var reads = 0
    nonisolated(unsafe) static var refusal: (status: Int, code: String)?
    static var configuration: URLSessionConfiguration {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [ShareProtocol.self]
        return config
    }
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}
    override func startLoading() {
        let body: String
        var status = 200
        if request.httpMethod == "GET" {
            Self.reads += 1
            body = #"{"timelines":[{"id":"default","name":"Default"},{"id":"\#(String(repeating: "2", count: 32))","name":"Agent","protected":true}]}"#
        } else {
            Self.posts.append(request)
            if let refusal = Self.refusal {
                status = refusal.status
                body = #"{"error":{"code":"\#(refusal.code)","message":"Not accepted."}}"#
            } else {
                status = 201
                body = #"{"id":"\#(Self.destination)","sequence":1,"expires_at":"2031-01-01T00:00:00Z"}"#
            }
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}
