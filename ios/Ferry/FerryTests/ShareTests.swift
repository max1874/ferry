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

    func testTheOnlyTimelineReceivesTheShareOnceWithoutAChoice() async throws {
        let settings = try TransferFile()
        var completed = 0
        let model = try share([provider("receipt.pdf", .pdf, bytes: [1, 2])], settings: settings, timelines: 1) { completed += $0 ? 1 : 0 }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertNil(model.error)
        XCTAssertTrue(model.sent)
        XCTAssertEqual(completed, 1)
        XCTAssertEqual(ShareProtocol.posts.map(\.url?.path), ["/api/v1/messages/file"])
    }

    func testTheOnlyTimelineKeepsItsDestinationForARetryAfterAFailure() async throws {
        let settings = try TransferFile()
        var completed = false
        let model = try share([provider("one.pdf", .pdf, bytes: [1, 2]), provider("two.png", .png, bytes: [3, 4, 5])],
                              settings: settings, timelines: 1) { completed = $0 }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertFalse(completed)
        XCTAssertNotNil(model.error)
        XCTAssertEqual(model.queue?.files.map(\.name), ["two.png"])
        model.send()
        await model.work?.value
        XCTAssertTrue(completed)
        XCTAssertEqual(ShareProtocol.posts.count, 3)
    }

    func testOnlyARefusalThatStoredNothingSaysSo() async throws {
        for (status, stored) in [(413, false), (500, true)] {
            let settings = try TransferFile()
            let model = try share([provider("receipt.pdf", .pdf, bytes: [1, 2])], settings: settings) { _ in XCTFail("Nothing was confirmed") }
            defer { model.stop(); withExtendedLifetime(settings) {} }
            model.start()
            await model.work?.value
            ShareProtocol.refusal = status
            model.selection = ShareProtocol.destination
            model.send()
            await model.work?.value
            XCTAssertEqual(model.error?.contains("Not accepted."), true)
            XCTAssertEqual(model.error?.contains("may have arrived"), stored)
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
        let settings = try TransferFile()
        let first = try provider("photo.png", .png, bytes: [1, 2])
        let missing = NSItemProvider()
        missing.registerFileRepresentation(forTypeIdentifier: UTType.pdf.identifier, fileOptions: [], visibility: .all) { reply in
            reply(nil, false, NSError(domain: NSItemProvider.errorDomain, code: NSItemProvider.ErrorCode.itemUnavailableError.rawValue))
            return nil
        }
        let model = try share([first, missing], settings: settings) { _ in XCTFail("No share should complete") }
        defer { model.stop(); withExtendedLifetime(settings) {} }
        model.start()
        await model.work?.value
        XCTAssertNil(model.queue)
        XCTAssertTrue(model.error?.contains("Save it to Files") == true)
        XCTAssertTrue(ShareProtocol.posts.isEmpty)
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

    private func share(_ providers: [NSItemProvider], settings: TransferFile, record: Data = Data(), timelines: Int = 2,
                       finish: @escaping (Bool) -> Void) throws -> ShareModel {
        let connection = ShareConnection(origin: "http://example.test", deviceID: "phone", lockRecord: record, expiresIn: 300)
        try connection.save(to: settings.url)
        let store = ShareConnectionStore(file: settings.url, credentials: ShareCredentials())
        let config = URLSessionConfiguration.ephemeral
        ShareProtocol.posts = []
        ShareProtocol.refusal = nil
        ShareProtocol.single = timelines == 1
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
    nonisolated(unsafe) static var refusal: Int?
    nonisolated(unsafe) static var single = false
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
            {"timelines":[{"id":"default","name":"Default"},\(Self.single ? "" : #"{"id":"\#(Self.destination)","name":"Receipts"},"#)
                {"id":"\(Self.agent)","name":"Agent","protected":true}]}
            """
        case "/api/v1/messages/file" where !Self.single:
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
        case _ where Self.refusal != nil:
            Self.posts.append(request)
            status = Self.refusal!
            body = #"{"error":{"code":"refused","message":"Not accepted."}}"#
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
