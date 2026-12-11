import XCTest
import UIKit
import UniformTypeIdentifiers
@testable import Ferry

@MainActor final class ImageLimitTests: XCTestCase {
    func testPersistedPresentationKeepsLegacyHistoryAndSeparatesFileCards() throws {
        let large: Int64 = 24 << 20
        XCTAssertFalse(try ImagePolicyFixture.message(size: large).file!.canPreview)
        let photo = try ImagePolicyFixture.message(size: large, presentation: "image")
        XCTAssertTrue(photo.file!.canPreview)
        XCTAssertEqual(photo.file!.previewByteLimit, 64 << 20)
        XCTAssertFalse(try ImagePolicyFixture.message(size: 1, presentation: "file").file!.canPreview)
        // A value from a newer server keeps the legacy 8 MiB rule instead of failing the page.
        let future = try ImagePolicyFixture.message(size: large, presentation: "unknown").file!
        XCTAssertNil(future.presentation)
        XCTAssertFalse(future.canPreview)
        XCTAssertThrowsError(try ImagePolicyFixture.message(size: large, type: "application/pdf", presentation: "image"))
        XCTAssertThrowsError(try ImagePolicyFixture.message(size: (64 << 20) + 1, presentation: "image"))
        XCTAssertEqual(try JSONDecoder().decode(MessagePayload.self, from: JSONEncoder().encode(photo)), photo)
        XCTAssertEqual(GalleryIndex.eligible([photo, try ImagePolicyFixture.message(id: "ordinary", presentation: "file")], images: [:]).map(\.id), [photo.id])
    }

    func testSliderUsesOneMiBStepsWithoutRoundingCASValues() {
        XCTAssertEqual(ImageLimitFormat.sliderBytes(1), 1 << 20)
        XCTAssertEqual(ImageLimitFormat.sliderBytes(24.6), 25 << 20)
        XCTAssertEqual(ImageLimitFormat.sliderBytes(200), 64 << 20)
        XCTAssertEqual(ImageLimitFormat.sliderBytes(.nan), 16 << 20)
        XCTAssertTrue(ImageLimitFormat.valid((1 << 20) + 17), "The API permits exact bytes; only the slider snaps.")
        XCTAssertFalse(ImageLimitFormat.valid((1 << 20) - 1))
        XCTAssertFalse(ImageLimitFormat.valid((64 << 20) + 1))
    }

    func testConfirmedPhotoReportDeduplicatesReceiptsAndIgnoresOrdinaryFiles() throws {
        let photo = SelectedFile(pasted: Data([1]), name: "photo.png", mediaType: "image/png")
        let document = SelectedFile(pasted: Data([2]), name: "note.bin", mediaType: "application/octet-stream")
        var report = ImageSendReport()
        report.record(original: photo, receipt: try ImagePolicyFixture.message())
        XCTAssertNil(report.summary, "Legacy servers do not confirm a presentation change.")
        report.record(original: document, receipt: try ImagePolicyFixture.message(presentation: "file"))
        XCTAssertNil(report.summary)
        let downgraded = try ImagePolicyFixture.message(presentation: "file")
        report.record(original: photo, receipt: downgraded)
        report.record(original: photo, receipt: downgraded)
        XCTAssertTrue(report.summary?.hasPrefix("1 photo sent as a file.") == true)
        let second = SelectedFile(pasted: Data([3]), name: "photo2.png", mediaType: "image/png")
        report.record(original: second, receipt: try ImagePolicyFixture.message(id: "second", presentation: "file"))
        XCTAssertTrue(report.summary?.hasPrefix("2 photos sent as files.") == true)
        XCTAssertTrue(report.summary?.contains("Settings → Timeline & sending") == true)
    }

    func testImageSettingProtocolUsesExactCASAndRequiresItsAdvertisedSessionValue() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [ImagePolicyURLStub.self]
        let session = URLSession(configuration: config)
        defer { ImagePolicyURLStub.handler = nil; session.invalidateAndCancel() }
        let client = FerryClient(session: session), endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        let expected: Int64 = (1 << 20) + 17, desired: Int64 = 24 << 20
        ImagePolicyURLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/settings/image-limit")
            XCTAssertEqual(request.httpMethod, "PUT")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
            let object = try JSONSerialization.jsonObject(with: ImagePolicyURLStub.body(request)) as! [String: Int64]
            XCTAssertEqual(object, ["max_image_bytes": desired, "expected_max_image_bytes": expected])
            return (200, [:], Data("{\"max_image_bytes\":\(desired)}".utf8))
        }
        let saved = try await client.setImageLimit(endpoint: endpoint, token: "fixture", bytes: desired, expected: expected)
        XCTAssertEqual(saved, desired)
        let device = #"{"id":"ios","name":"iPhone","created_at":"2026-12-07T00:00:00Z"}"#
        ImagePolicyURLStub.handler = { _ in
            (200, ["X-Ferry-Image-Limit": "1"], Data("{\"device\":\(device),\"max_image_bytes\":\(desired)}".utf8))
        }
        let info = try await client.sessionInfo(endpoint: endpoint, token: "fixture")
        XCTAssertTrue(info.supportsImageLimit)
        XCTAssertEqual(info.max_image_bytes, desired)
        ImagePolicyURLStub.handler = { _ in (200, ["X-Ferry-Image-Limit": "1"], Data("{\"device\":\(device)}".utf8)) }
        do { _ = try await client.sessionInfo(endpoint: endpoint, token: "fixture"); XCTFail("Missing advertised policy must fail") }
        catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
    }

    func testPartialQueueReportsOnlyACKsAndRetryDoesNotCountTheFirstPhotoAgain() async throws {
        let service = ImagePolicyService()
        service.refuseOnce = "two.png"
        let (model, defaults, suite) = await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        model.pasteImage(PastedImage(data: Data([1]), mediaType: "image/png", filenameExtension: "png"))
        let one = try XCTUnwrap(model.files.first)
        let owner = try TransferFile(name: "two.png"), handle = try owner.create()
        try handle.write(contentsOf: Data([2])); try handle.close()
        try model.queueSnapshot(SelectedFile(snapshot: owner, size: 1, mediaType: "image/png"))

        await model.send()
        XCTAssertEqual(model.files.count, 1)
        XCTAssertTrue(model.imageSendNotice?.hasPrefix("1 photo sent as a file.") == true)
        XCTAssertEqual(service.uploaded, [one.id])
        await model.send()
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(service.uploaded.count, 2)
        XCTAssertEqual(Set(service.uploaded).count, 2)
        XCTAssertTrue(model.imageSendNotice?.hasPrefix("2 photos sent as files.") == true)

        model.pasteImage(PastedImage(data: Data([3]), mediaType: "image/png", filenameExtension: "png"))
        await model.send()
        XCTAssertTrue(model.imageSendNotice?.hasPrefix("1 photo sent as a file.") == true, "A new send starts a new report.")
    }

    func testModelSettingsRetainExactExpectedValueAndDoNotTreatAConflictAsSaved() async throws {
        let service = ImagePolicyService()
        service.limit = (1 << 20) + 17
        let (model, defaults, suite) = await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        XCTAssertTrue(model.supportsImageLimit)
        XCTAssertEqual(model.maxImageBytes, service.limit)
        let saved = try await model.saveImageLimit(24 << 20)
        XCTAssertEqual(saved, 24 << 20)
        XCTAssertEqual(service.expectedLimits, [(1 << 20) + 17])
        service.limit = 32 << 20
        do { _ = try await model.saveImageLimit(16 << 20); XCTFail("Expected conflict") }
        catch { XCTAssertEqual((error as? FerryAPIError)?.code, "image_limit_changed") }
        XCTAssertEqual(model.maxImageBytes, 24 << 20)
        let refreshed = try await model.readImageLimit()
        XCTAssertEqual(refreshed, 32 << 20)
        model.disconnect()
        XCTAssertFalse(model.supportsImageLimit)
        XCTAssertEqual(model.maxImageBytes, ImageLimitFormat.defaultBytes)
    }

    func testImageProviderCopiesOriginalBytesToDiskAndKeepsTheirMIME() async throws {
        let original = Data(repeating: 0xa7, count: (3 << 20) + 1)
        let source = try TransferFile(name: "camera.heic"), handle = try source.create()
        try handle.write(contentsOf: original); try handle.close()
        let provider = NSItemProvider()
        provider.suggestedName = "camera.heic"
        provider.registerFileRepresentation(forTypeIdentifier: UTType.heic.identifier, fileOptions: [], visibility: .all) { completion in
            completion(source.url, false, nil)
            return nil
        }
        let type = try XCTUnwrap(ImagePasteIntake.type(of: provider))
        var queued: SelectedFile? = try await DropIntake.load(provider, limit: 4 << 20, preferredType: type)
        let copy: URL
        if case .dropped(let owner)? = queued?.contents { copy = owner.url }
        else { return XCTFail("Expected an owned file instead of an image buffer") }
        XCTAssertEqual(queued?.name, "camera.heic")
        XCTAssertEqual(queued?.mediaType, "image/heic")
        XCTAssertEqual(try Data(contentsOf: copy), original)
        XCTAssertNotEqual(copy, source.url)
        queued = nil
        XCTAssertFalse(FileManager.default.fileExists(atPath: copy.path))
    }

    func testPasteKeepsOnlyFormatsEveryClientPreviews() {
        for type in [UTType.png, .jpeg, .gif, .webP, .heic, .heif] { XCTAssertTrue(PastedImage.keeps(type), type.identifier) }
        for type in [UTType.tiff, .bmp, .rawImage] { XCTAssertFalse(PastedImage.keeps(type), type.identifier) }
    }

    func testDataOnlyClipboardFallbackStagesEncodedBytesWithoutRecoding() async throws {
        let bytes = Data(repeating: 0x81, count: (3 << 20) + 3)
        let original = PastedImage(data: bytes, mediaType: "image/tiff", filenameExtension: "tiff")
        var queued: SelectedFile? = try await ImagePasteIntake.snapshot(original, limit: 4 << 20)
        let path = try XCTUnwrap(queued?.url)
        XCTAssertEqual(queued?.mediaType, original.mediaType)
        XCTAssertEqual(try Data(contentsOf: path), bytes)
        queued = nil
        XCTAssertFalse(FileManager.default.fileExists(atPath: path.path))
        do { _ = try await ImagePasteIntake.snapshot(original, limit: 1 << 20); XCTFail("Maximum file size still applies") }
        catch { XCTAssertTrue(error is TransferIssue) }
    }

    func testNewLargeImageReadsShareOneLaneAndLegacyLargeRowsAreNotRead() async throws {
        let service = ImagePolicyService()
        let (model, defaults, suite) = await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let size = Int64(service.preview.count)
        let first = try ImagePolicyFixture.message(id: "large-one", size: size, presentation: "image")
        let second = try ImagePolicyFixture.message(id: "large-two", size: size, presentation: "image")
        let legacy = try ImagePolicyFixture.message(id: "legacy-large", size: size)
        let ordinary = try ImagePolicyFixture.message(id: "plain-file", size: size, presentation: "file")
        let a = Task { await model.loadImage(for: first) }, b = Task { await model.loadImage(for: second) }
        await model.loadImage(for: legacy); await model.loadImage(for: ordinary)
        await a.value; await b.value
        XCTAssertEqual(service.previewReads, 2)
        XCTAssertEqual(service.maximumParallelReads, 1)
        XCTAssertNotNil(model.images[first.id] ?? nil)
        XCTAssertNotNil(model.images[second.id] ?? nil)
        XCTAssertEqual(AppModel.imageCacheBytes, 32 << 20)
    }

    private func connected(_ service: ImagePolicyService) async -> (AppModel, UserDefaults, String) {
        let suite = "ImageLimitTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        let model = AppModel(client: service, credentials: ImagePolicyCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        XCTAssertEqual(model.phase, .connected)
        return (model, defaults, suite)
    }
}

private enum ImagePolicyFixture {
    static func message(id: String = "photo", size: Int64 = 1, type: String = "image/png",
                        presentation: String? = nil, name: String = "photo.png", sequence: Int64 = 1) throws -> MessagePayload {
        var file: [String: Any] = ["name": name, "media_type": type, "size": size, "download_url": "/api/v1/files/\(id)"]
        if let presentation { file["presentation"] = presentation }
        let object: [String: Any] = ["id": id, "sequence": sequence, "kind": "file", "sender_name": "iPhone",
                                     "created_at": "2026-12-07T00:00:00Z", "file": file]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class ImagePolicyService: FerryServicing {
    let device = Device(id: "ios", name: "iPhone", createdAt: "2026-12-07T00:00:00Z")
    var limit = ImageLimitFormat.defaultBytes
    var expectedLimits: [Int64] = []
    var refuseOnce: String?
    var uploaded: [UUID] = []
    var previewReads = 0, parallelReads = 0, maximumParallelReads = 0
    let preview: Data = {
        var data = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")!
        data.append(Data(repeating: 0, count: (9 << 20) - data.count))
        return data
    }()
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "fixture") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsImageLimit = true; info.max_image_bytes = limit
        return info
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func imageLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64 { limit }
    func setImageLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64 {
        expectedLimits.append(expected)
        guard expected == limit else { throw FerryAPIError(status: 409, code: "image_limit_changed", message: "Changed elsewhere") }
        limit = bytes
        return bytes
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        if refuseOnce == file.name { refuseOnce = nil; throw TransferIssue("Fixture refusal before storing") }
        uploaded.append(file.id)
        return try ImagePolicyFixture.message(id: file.id.uuidString, size: file.size, type: file.mediaType,
                                              presentation: "file", name: file.name, sequence: Int64(uploaded.count))
    }
    func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data {
        previewReads += 1; parallelReads += 1; maximumParallelReads = max(maximumParallelReads, parallelReads)
        defer { parallelReads -= 1 }
        try await Task.sleep(for: .milliseconds(15))
        return Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")!
    }
    func attachment(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> Data {
        previewReads += 1; parallelReads += 1; maximumParallelReads = max(maximumParallelReads, parallelReads)
        defer { parallelReads -= 1 }
        try await Task.sleep(for: .milliseconds(15))
        return preview
    }
}

@MainActor private final class ImagePolicyCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}

private final class ImagePolicyURLStub: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: ((URLRequest) throws -> (Int, [String: String], Data))?
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        do {
            guard let handler = Self.handler else { throw URLError(.badServerResponse) }
            let (status, headers, data) = try handler(request)
            let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }
    override func stopLoading() {}
    nonisolated static func body(_ request: URLRequest) -> Data {
        if let data = request.httpBody { return data }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open(); defer { stream.close() }
        var data = Data(), buffer = [UInt8](repeating: 0, count: 4096)
        while true {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count <= 0 { return data }
            data.append(contentsOf: buffer.prefix(count))
        }
    }
}
