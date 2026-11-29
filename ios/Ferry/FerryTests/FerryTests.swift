import XCTest
@testable import Ferry

@MainActor
final class FerryTests: XCTestCase {
    func testServerEndpointNormalizesOriginAndRejectsPathsOrCredentials() throws {
        XCTAssertEqual(try ServerEndpoint(" HTTPS://Example.COM:443/ ").origin, "https://example.com")
        XCTAssertEqual(try ServerEndpoint("http://EXAMPLE.com:80").origin, "http://example.com")
        XCTAssertThrowsError(try ServerEndpoint("ftp://example.com"))
        XCTAssertThrowsError(try ServerEndpoint("http://user:secret@example.com"))
        XCTAssertThrowsError(try ServerEndpoint("http://example.com/admin"))
    }

    func testConfiguredLocalPasswordCannotBeChangedOrRemovedWithPlaceholder() async throws {
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let lock = LocalLock(defaults: defaults)
        try await lock.configure(current: "", replacement: "first password")
        let attempts: [String?] = ["replacement", nil]
        for replacement in attempts {
            do {
                try await lock.configure(current: "********", replacement: replacement)
                XCTFail("The presentation mask is not the current password")
            } catch { XCTAssertTrue(lock.enabled) }
        }
        try await lock.configure(current: "first password", replacement: "replacement")
        try await lock.configure(current: "replacement", replacement: nil)
        XCTAssertFalse(lock.enabled)
    }

    func testLinkCardsKeepExactGenericTokenAndLeaveLocalAddressesInline() {
        let token = "HTTPS://www.Example.com:443/news/%2f?q=A+B#top"
        let text = "Read (<\(token)>), http://printer.local/jobs https://www.youtube.com/ https://youtu.be/ABCDEFGHI_j"
        let linked = LinkedMessageText(text)
        XCTAssertEqual(String(linked.body.characters), text)
        XCTAssertEqual(linked.body.runs.compactMap { $0.link }.count, 4)
        guard linked.cards.count == 3 else { return XCTFail("Expected three cards") }
        XCTAssertTrue(linked.cards[0].isWebsite)
        XCTAssertEqual(linked.cards[0].token, token)
        XCTAssertTrue(linked.cards[1].isWebsite, "The YouTube home page is not a video")
        guard case .video(let id) = linked.cards[2].kind else { return XCTFail("Expected video card") }
        XCTAssertEqual(id, "ABCDEFGHI_j")
    }

    func testPublicHomepagesAreEligibleAndShortsUseVideoPolicy() throws {
        for token in ["https://xalalau.com/", "https://xalalau.com", "https://youtube.com/"] {
            let link = try XCTUnwrap(LocalSiteLink.describe(token[...]))
            XCTAssertEqual(link.card?.isWebsite, true)
            XCTAssertEqual(link.card?.token, token)
        }
        let shorts = LinkedMessageText("https://youtube.com/shorts/ABCDEFGHI_j")
        guard case .video(let id) = shorts.cards.first?.kind else { return XCTFail("Expected Shorts video card") }
        XCTAssertEqual(id, "ABCDEFGHI_j")
    }

    func testPolicyKeepsOriginalProviderTokensSeparateFromTapDestinations() {
        let repo = "HTTPS://GitHub.com:443/Ferry/Cove/?q=A+B#pier"
        let video = "https://m.youtube.com/watch?t=20&v=ABCDEFGHI_j#dock"
        let site = "https://example.com/times"
        let text = "See (\(repo)), \(video) and \(site)."
        let linked = LinkedMessageText(text)
        XCTAssertEqual(String(linked.body.characters), text)
        XCTAssertEqual(linked.body.runs.compactMap { $0.link?.absoluteString },
                       ["https://github.com/Ferry/Cove", "https://www.youtube.com/watch?v=ABCDEFGHI_j", site])
        XCTAssertEqual(linked.cards.map(\.token), [repo, video, site])
        XCTAssertEqual(LinkedMessageText(text, videos: false).cards.map(\.token), [repo, site])
        let addressOnly = LinkedMessageText(text, previews: false)
        XCTAssertTrue(addressOnly.cards.isEmpty)
        XCTAssertEqual(addressOnly.body, linked.body)
    }

    func testLinkPreviewUsesMessageEndpointAndOriginalToken() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let id = String(repeating: "a", count: 32), token = "https://example.com/%2f?q=A+B#top"
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:8080/api/v1/messages/\(id)/link-preview")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer device-token")
            let json: Any
            if let body = request.httpBody { json = try JSONSerialization.jsonObject(with: body) }
            else {
                let stream = try XCTUnwrap(request.httpBodyStream); stream.open(); defer { stream.close() }
                json = try JSONSerialization.jsonObject(with: stream, options: [])
            }
            XCTAssertEqual(json as? [String: String], ["url": token])
            return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                    Data(#"{"title":"Ferry times","description":"Next departure","image":null}"#.utf8))
        }
        let payload = try await client.linkPreview(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "device-token", id: id, url: token)
        XCTAssertEqual(try payload.content(for: token).title, "Ferry times")
    }

    func testLinkPreviewRequiresMeaningfulContentAndBoundsEmbeddedImages() throws {
        let token = "https://example.com/", png = Self.onePixelPNG.base64EncodedString()
        func imageOnly(_ type: String, _ data: String) throws -> LinkPreviewContent {
            try LinkPreviewPayload(title: token, description: " ", image: .init(type: type, data: data)).content(for: token)
        }
        XCTAssertNotNil(try imageOnly("image/png", png).image)
        XCTAssertThrowsError(try imageOnly("image/jpeg", png))
        XCTAssertThrowsError(try imageOnly("image/png", "https://example.com/image.png"))
        XCTAssertThrowsError(try imageOnly("image/png", (Self.onePixelPNG + Data(count: 256 << 10)).base64EncodedString()))
        XCTAssertThrowsError(try LinkPreviewPayload(title: "Website", description: token, image: nil).content(for: token))
    }

    func testWebsiteTextSurvivesBadImageAndAddressOnlyMetadataIsEmpty() throws {
        let token = "https://www.example.com/harbor"
        for image in [#"{"type":"image/png","data":false}"#, #"{"type":"image/png","data":"not base64"}"#] {
            let json = Data("{\"title\":\"Harbor departures\",\"description\":\"example.com\",\"image\":\(image)}".utf8)
            let content = try JSONDecoder().decode(LinkPreviewPayload.self, from: json).content(for: token)
            XCTAssertEqual(content.title, "Harbor departures")
            XCTAssertEqual(content.description, "")
            XCTAssertNil(content.image)
        }
        XCTAssertThrowsError(try LinkPreviewPayload(title: "example.com", description: token, image: nil).content(for: token))
    }

    func testVideoUsesOnlyPublishedTitleFromMetadata() throws {
        let id = "ABCDEFGHI_j", token = "https://youtu.be/\(id)"
        let image = LinkPreviewPayload.EmbeddedImage(type: "image/png", data: Self.onePixelPNG.base64EncodedString())
        let payload = LinkPreviewPayload(title: "A crossing at dawn", description: "More text", image: image)
        let content = try payload.content(for: token, videoID: id)
        XCTAssertEqual(content.title, "A crossing at dawn")
        XCTAssertEqual(content.description, "")
        XCTAssertNil(content.image, "Only the separate anonymous thumbnail read supplies a video image")
        for title in ["YouTube", token, id, ""] {
            XCTAssertThrowsError(try LinkPreviewPayload(title: title, description: "More text", image: image).content(for: token, videoID: id))
        }
    }

    func testPreviewPartsKeepCompletedHitsAndMissesButNotCancellation() async {
        let parts = PreviewParts<String>()
        await parts.resolve("missing") { throw URLError(.badServerResponse) }
        await parts.resolve("missing") { XCTFail("Scroll must not retry a completed miss"); return "retried" }
        XCTAssertNil(parts["missing"])
        await parts.resolve("useful") { throw CancellationError() }
        await parts.resolve("useful") { "Harbor tour" }
        await parts.resolve("useful") { XCTFail("Scroll must not repeat a completed read"); return "retried" }
        XCTAssertEqual(parts["useful"], "Harbor tour")
    }

    func testPreviewReadsWaitForTransportAndSkipCancelledWaiters() async throws {
        let service = HoldingPreviewService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let first = "https://example.com/first", next = "https://example.com/next", hidden = "https://example.com/hidden"
        let message = try decodeMessage(kind: "text", text: "\(first) \(next) \(hidden)", file: "null")
        let session = model.sessionID
        let showing = Task { try await model.linkPreview(for: message, url: first, session: session) }
        await waitUntil { service.holding }
        XCTAssertTrue(service.holding)
        var started = 0, hiddenFinished = false
        let following = Task {
            started += 1
            return try await model.linkPreview(for: message, url: next, session: session)
        }
        let disappearing = Task {
            started += 1
            defer { hiddenFinished = true }
            return try await model.linkPreview(for: message, url: hidden, session: session)
        }
        await waitUntil { started == 2 }
        disappearing.cancel(); showing.cancel()
        await waitUntil { hiddenFinished }
        XCTAssertTrue(hiddenFinished, "A cancelled waiter should leave without waiting for the active transport")
        XCTAssertEqual(service.tokens, [first], "Cancellation must not free the slot before the active read returns")
        service.release()
        _ = try await following.value
        if case .success = await showing.result { XCTFail("Late response published after cancellation") }
        if case .success = await disappearing.result { XCTFail("Cancelled waiter reached the transport") }
        XCTAssertEqual(service.tokens, [first, next])
    }

    func testChangingServerDoesNotSendPreviousServersPassword() async {
        let service = ScriptedService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "old server secret"

        model.serverAddress = "http://new.example"
        await model.connect()

        XCTAssertEqual(service.lastPassword, "")
        XCTAssertEqual(model.serverAddress, "http://new.example")
        model.setActive(false)
    }

    func testChangingServerDuringJoinInvalidatesOldResponse() async throws {
        let service = DelayedJoinService()
        let model = makeModel(client: service, credentials: MemoryCredentials())

        let oldConnection = Task { await model.connect() }
        await waitUntil { service.isWaiting }
        model.serverAddress = "http://new.example"
        service.finishJoin()
        await oldConnection.value

        XCTAssertEqual(model.serverAddress, "http://new.example")
        XCTAssertEqual(model.phase, .setup)
        XCTAssertNil(model.currentDevice)
        model.setActive(false)
    }

    func testMessageDecoderRejectsUnknownAndMismatchedKinds() throws {
        XCTAssertThrowsError(try decodeMessage(kind: "video", text: "hello", file: "null"))
        XCTAssertThrowsError(try decodeMessage(kind: "text", text: "hello", file: fileJSON))
        XCTAssertThrowsError(try decodeMessage(kind: "file", text: "hello", file: fileJSON))
        XCTAssertEqual(try decodeMessage(kind: "text", text: "hello", file: "null").text, "hello")
    }

    func testClientBuildsAuthenticatedRequestAndMapsUnauthorized() async throws {
        let session = URLSession(configuration: configuration())
        let client = FerryClient(session: session)
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:8080/api/v1/messages?after=7&limit=50&after_retraction=0&live_only=1")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer device-token")
            return (HTTPURLResponse(url: request.url!, statusCode: 401, httpVersion: nil, headerFields: nil)!, Data())
        }
        do {
            let _: MessagesPage = try await client.messages(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "device-token", after: 7)
            XCTFail("Expected unauthorized")
        } catch {
            XCTAssertEqual(error as? FerryClient.ClientError, .unauthorized)
        }
    }

    func testClientSendsPasswordAndPreservesJoinRejection() async throws {
        let session = URLSession(configuration: configuration())
        let client = FerryClient(session: session)
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/access/join")
            XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Ferry-Device-Kind"), "iphone")
            let stream = try XCTUnwrap(request.httpBodyStream)
            stream.open()
            defer { stream.close() }
            var requestData = Data()
            var buffer = [UInt8](repeating: 0, count: 1024)
            while stream.hasBytesAvailable {
                let count = stream.read(&buffer, maxLength: buffer.count)
                if count <= 0 { break }
                requestData.append(buffer, count: count)
            }
            let payload = try JSONSerialization.jsonObject(with: requestData) as? [String: String]
            XCTAssertEqual(payload, ["device_name": "Test iPhone", "password": "right horse"])
            let body = Data("""
            {"error":{"code":"invalid_password","message":"password is incorrect"}}
            """.utf8)
            return (HTTPURLResponse(url: request.url!, statusCode: 401, httpVersion: nil, headerFields: nil)!, body)
        }

        do {
            let _: AccessClaim = try await client.join(
                endpoint: ServerEndpoint("http://127.0.0.1:8080"), password: "right horse", name: "Test iPhone"
            )
            XCTFail("Expected access rejection")
        } catch {
            XCTAssertEqual(error as? FerryClient.ClientError, .rejected("password is incorrect"))
        }
    }

    func testPollingRestartsAfterRevocationAndReconnect() async throws {
        let service = ScriptedService()
        let credentials = MemoryCredentials()
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = AppModel(client: service, credentials: credentials, defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        model.deviceName = "Test iPhone"
        model.accessPassword = "1111"

        await model.connect()
        await waitUntil { model.phase == .setup }
        XCTAssertNil(credentials.token)

        model.accessPassword = "2222"
        await model.connect()
        await waitUntil { service.messageCalls >= 2 }
        XCTAssertEqual(model.phase, .connected)
        XCTAssertGreaterThanOrEqual(service.messageCalls, 2, "A reconnected session must own a fresh polling task")
        model.setActive(false)
    }

    func testStaleAuthenticationCannotReplaceNewConnection() async throws {
        let service = DelayedAuthenticationService()
        let credentials = MemoryCredentials()
        credentials.token = "old-token"
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.set("http://old.example", forKey: "ferry.server.origin")
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = AppModel(client: service, credentials: credentials, defaults: defaults)

        let oldAuthentication = Task { await model.start() }
        await waitUntil { service.isWaiting }
        model.serverAddress = "http://new.example"
        model.deviceName = "New iPhone"
        model.accessPassword = "3333"
        await model.connect()
        service.finishOldAuthentication()
        await oldAuthentication.value

        XCTAssertEqual(model.currentDevice?.id, "new")
        XCTAssertEqual(model.serverAddress, "http://new.example")
        XCTAssertEqual(model.phase, .connected)
        model.setActive(false)
    }

    func testBackgroundCancellationDoesNotTurnConnectedSessionOffline() async throws {
        let service = CancellablePollingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        await waitUntil { service.isPolling }

        model.setActive(false)
        await waitUntil { !service.isPolling }
        XCTAssertEqual(model.phase, .connected)
        XCTAssertNil(model.statusMessage)
    }

    func testCredentialSaveFailureRemainsVisibleWhileConnected() async throws {
        let credentials = MemoryCredentials()
        credentials.saveError = TestError.keychain
        let model = makeModel(client: FileSendingService(), credentials: credentials)
        model.accessPassword = "4444"
        await model.connect()

        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(model.credentialWarning, "Test Keychain failure")
        model.setActive(false)
    }

    func testSendingFilePreservesExistingTextDraft() async throws {
        let service = FileSendingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let fileURL = FileManager.default.temporaryDirectory.appending(path: "ferry-\(UUID().uuidString).txt")
        try Data("fixture".utf8).write(to: fileURL)
        defer { try? FileManager.default.removeItem(at: fileURL) }
        model.draft = "keep this draft"
        model.selectFile(fileURL)

        await model.send()

        XCTAssertEqual(model.draft, "keep this draft")
        XCTAssertNil(model.selectedFile)
        XCTAssertEqual(model.messages.last?.file?.name, fileURL.lastPathComponent)
        model.setActive(false)
    }

    func testOversizedFileIsRejectedBeforeUpload() throws {
        let model = makeModel(client: FileSendingService(), credentials: MemoryCredentials())
        let fileURL = FileManager.default.temporaryDirectory.appending(path: "oversized-\(UUID().uuidString).bin")
        FileManager.default.createFile(atPath: fileURL.path, contents: nil)
        let handle = try FileHandle(forWritingTo: fileURL)
        try handle.truncate(atOffset: UInt64(FerryFileLimit.maxBytes + 1))
        try handle.close()
        defer { try? FileManager.default.removeItem(at: fileURL) }

        model.selectFile(fileURL)

        XCTAssertNil(model.selectedFile)
        XCTAssertEqual(model.sendError, "Files must be \(FerryFileLimit.maxMiB) MiB or smaller.")
    }

    func testSendFailureSurvivesAHealthyMessagePoll() async throws {
        let service = FailedSendService(error: FerryClient.ClientError.rejected("Upload rejected"))
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        model.draft = "keep me"

        await model.send()
        model.setActive(false)
        model.setActive(true)
        await waitUntil { service.messageCalls >= 2 }

        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(model.sendError, "Upload rejected")
        XCTAssertEqual(model.draft, "keep me")
        model.setActive(false)
    }

    func testSlowTextSendDoesNotClearDraftEditedAwayAndBackToSameValue() async throws {
        let service = DelayedSendService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        model.draft = "first"
        let send = Task { await model.send() }
        await waitUntil { service.isSendingText }

        model.draft = "temporary"
        model.draft = "first"
        service.completeText()
        await send.value

        XCTAssertEqual(model.draft, "first")
        XCTAssertEqual(model.messages.last?.text, "first")
        model.setActive(false)
    }

    func testSelectingAFileDuringSlowTextSendDoesNotRetainSentDraft() async throws {
        let service = DelayedSendService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        model.draft = "first"
        let send = Task { await model.send() }
        await waitUntil { service.isSendingText }
        let file = FileManager.default.temporaryDirectory.appending(path: "cross-field-\(UUID().uuidString).txt")
        try Data("file".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }

        model.selectFile(file)
        service.completeText()
        await send.value

        XCTAssertEqual(model.draft, "")
        XCTAssertEqual(model.selectedFile?.url, file)
        model.setActive(false)
    }

    func testSlowFileSendDoesNotClearSameFileReselectedAfterRemoval() async throws {
        let service = DelayedSendService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let first = FileManager.default.temporaryDirectory.appending(path: "first-\(UUID().uuidString).txt")
        try Data("first".utf8).write(to: first)
        defer {
            try? FileManager.default.removeItem(at: first)
        }
        model.selectFile(first)
        let send = Task { await model.send() }
        await waitUntil { service.isSendingFile }

        model.clearSelectedFile()
        model.selectFile(first)
        service.completeFile()
        await send.value

        XCTAssertEqual(model.selectedFile?.url, first)
        XCTAssertEqual(model.messages.last?.file?.name, first.lastPathComponent)
        model.setActive(false)
    }

    func testChangeServerCanBeCancelledWithoutLeavingTheSession() async throws {
        let credentials = MemoryCredentials()
        let service = FailedSendService(error: URLError(.cannotConnectToHost))
        let model = makeModel(client: service, credentials: credentials)
        await model.connect()
        model.draft = "keep me"
        let phase = model.phase
        model.beginServerChange()
        XCTAssertTrue(model.changingServer)
        model.serverAddress = "http://10.0.0.9:8080" // Typing over a live session doesn't end it.
        XCTAssertEqual(model.phase, phase)
        await model.cancelServerChange()
        XCTAssertFalse(model.changingServer)
        XCTAssertEqual(model.phase, phase)
        XCTAssertEqual(model.serverAddress, "http://127.0.0.1:8080")
        XCTAssertEqual(model.draft, "keep me")
        XCTAssertEqual(credentials.token, "token")
        model.setActive(false)
    }

    func testOfflineUserCanDisconnectAndReturnToSetup() async throws {
        let credentials = MemoryCredentials()
        let service = FailedSendService(error: URLError(.cannotConnectToHost))
        let model = makeModel(client: service, credentials: credentials)
        model.accessPassword = "4444"
        await model.connect()
        model.draft = "old server draft"

        await model.send()
        XCTAssertEqual(model.phase, .offline)
        model.disconnect()

        XCTAssertEqual(model.phase, .setup)
        XCTAssertEqual(model.serverAddress, "http://127.0.0.1:8080")
        XCTAssertNil(credentials.token)
        XCTAssertEqual(model.draft, "")
        XCTAssertNil(model.sendError)
    }

    func testKeychainRoundTripIsOriginScoped() throws {
        let store = KeychainCredentialStore()
        let first = "http://keychain-\(UUID().uuidString).test"
        let second = "http://keychain-\(UUID().uuidString).test"
        defer {
            try? store.removeToken(for: first)
            try? store.removeToken(for: second)
        }

        try store.save(token: "first-token", for: first)

        XCTAssertEqual(try store.token(for: first), "first-token")
        XCTAssertNil(try store.token(for: second))
        try store.removeToken(for: first)
        XCTAssertNil(try store.token(for: first))
    }

    func testClientRechecksActualFileSizeWhenMetadataIsWrong() async throws {
        let fileURL = FileManager.default.temporaryDirectory.appending(path: "bypass-\(UUID().uuidString).bin")
        FileManager.default.createFile(atPath: fileURL.path, contents: nil)
        let handle = try FileHandle(forWritingTo: fileURL)
        try handle.truncate(atOffset: UInt64(FerryFileLimit.maxBytes + 1))
        try handle.close()
        defer { try? FileManager.default.removeItem(at: fileURL) }
        let client = FerryClient(session: URLSession(configuration: configuration()))
        URLStub.handler = { request in
            XCTFail("Oversized bytes reached the network")
            return (HTTPURLResponse(url: request.url!, statusCode: 500, httpVersion: nil, headerFields: nil)!, Data())
        }

        do {
            let _: MessagePayload = try await client.sendFile(
                endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "token",
                file: SelectedFile(url: fileURL, name: "bypass.bin", size: 0)
            )
            XCTFail("Expected the actual byte count to be rejected")
        } catch {
            XCTAssertEqual(error.localizedDescription, "Files must be \(FerryFileLimit.maxMiB) MiB or smaller.")
        }
    }

    /// The Server keeps the part's Content-Type as the message's media type, and
    /// clients preview only `image/*`; a pasted screenshot sent as bytes would
    /// arrive as a file card.
    func testPastedImageUploadsItsBytesAsAnImage() async throws {
        let model = makeModel(client: FileSendingService(), credentials: MemoryCredentials())
        model.draft = "kept"
        model.pasteImage(PastedImage(data: Self.onePixelPNG, mediaType: "image/png", filenameExtension: "png"))
        XCTAssertEqual(model.selectedFile?.name, "image.png")
        XCTAssertEqual(model.selectedFile?.size, Int64(Self.onePixelPNG.count))
        XCTAssertNil(model.selectedFile?.url)
        XCTAssertEqual(model.draft, "kept")

        let client = FerryClient(session: URLSession(configuration: configuration()))
        // URLProtocol need not expose an uploadTask(fromFile:) body on the request.
        // Inspect the same disk envelope that the client gives URLSession instead.
        let selected = try XCTUnwrap(model.selectedFile)
        let envelope = try await client.multipartBody(selected, boundary: "test-boundary")
        let header = Data("filename=\"image.png\"\r\nContent-Type: image/png\r\n\r\n".utf8) + Self.onePixelPNG
        let body = try withExtendedLifetime(envelope) { try Data(contentsOf: envelope.url) }
        XCTAssertNotNil(body.range(of: header))
        let size = selected.size
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertTrue(request.value(forHTTPHeaderField: "Content-Type")?.hasPrefix("multipart/form-data;") == true)
            let response = Data("""
            {"id":"m1","sequence":1,"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z",
             "file":{"name":"image.png","media_type":"image/png","size":\(size),"download_url":"/api/v1/files/f1"}}
            """.utf8)
            return (HTTPURLResponse(url: request.url!, statusCode: 201, httpVersion: nil, headerFields: nil)!, response)
        }
        let message = try await client.sendFile(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "token",
                                                file: try XCTUnwrap(model.selectedFile))
        XCTAssertEqual(message.file?.mediaType, "image/png")
    }

    func testPickedFileUploadsWithTheTypeOfItsExtension() {
        XCTAssertEqual(SelectedFile(url: URL(filePath: "/tmp/a.jpg"), name: "a.jpg", size: 1).mediaType, "image/jpeg")
        XCTAssertEqual(SelectedFile(url: URL(filePath: "/tmp/notes"), name: "notes", size: 1).mediaType, "application/octet-stream")
    }

    func testRevocationClearsOldDraftAndInFlightSendState() async throws {
        let service = RevokingDuringSendService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        await waitUntil { service.isPolling }
        model.draft = "secret from old identity"
        let send = Task { await model.send() }
        await waitUntil { service.isSending }

        service.revoke()
        await waitUntil { model.phase == .setup }

        XCTAssertEqual(model.draft, "")
        XCTAssertFalse(model.isSending)
        await send.value
        XCTAssertTrue(service.sendWasCancelled)
        XCTAssertTrue(model.messages.isEmpty)
    }

    func testAnImageAttachmentIsFetchedOnceAndKeptForRedraws() async throws {
        let service = AttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        await model.loadImage(for: message)
        XCTAssertNotNil(model.images[message.id] ?? nil)
        XCTAssertEqual(service.attachmentCalls, 1)

        // A redraw asks again; a message that already resolved must not refetch.
        await model.loadImage(for: message)
        XCTAssertEqual(service.attachmentCalls, 1)
        model.setActive(false)
    }

    func testAFailedAttachmentIsRecordedSoTheRowFallsBackInsteadOfRetrying() async throws {
        let service = AttachmentService(data: nil)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        await model.loadImage(for: message)
        let entry = try XCTUnwrap(model.images[message.id])
        XCTAssertNil(entry)
        XCTAssertEqual(service.attachmentCalls, 1)

        await model.loadImage(for: message)
        XCTAssertEqual(service.attachmentCalls, 1)
        model.setActive(false)
    }

    func testAnAttachmentArrivingAfterDisconnectDoesNotEnterTheNewTimeline() async throws {
        let service = SuspendingAttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        let load = Task { await model.loadImage(for: message) }
        await waitUntil { service.isLoading }
        model.disconnect()
        service.release()
        await load.value

        XCTAssertTrue(model.images.isEmpty)
    }

    func testAFailedSaveIsReportedInsteadOfSilentlyDoingNothing() async throws {
        let service = AttachmentService(data: nil)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        let data = await model.fileForSaving(message)

        XCTAssertNil(data)
        XCTAssertEqual(model.sendError, FerryClient.ClientError.invalidResponse.errorDescription)
        model.setActive(false)
    }

    func testASaveFailingAfterDisconnectDoesNotSurfaceOnTheNewScreen() async throws {
        let service = SuspendingAttachmentService(data: nil)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        let save = Task { await model.fileForSaving(message) }
        await waitUntil { service.isLoading }
        model.disconnect()
        service.release()

        let data = await save.value
        XCTAssertNil(data)
        XCTAssertNil(model.sendError)
    }

    /// A file message carries no text at all; the decoder rejects a payload
    /// that has both, so this cannot go through `decodeMessage`.
    private func decodeImageMessage() throws -> MessagePayload {
        let data = Data("""
        {"id":"m1","sequence":1,"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z",
         "file":{"name":"shot.png","media_type":"image/png","size":68,"download_url":"/api/v1/files/f1"}}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }

    /// Smallest thing UIImage will actually decode; a handful of arbitrary bytes
    /// would make the success test pass for the wrong reason.
    private static let onePixelPNG = Data(base64Encoded: """
    iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==
    """)!

    func configuration() -> URLSessionConfiguration {
        let value = URLSessionConfiguration.ephemeral
        value.protocolClasses = [URLStub.self]
        return value
    }

    func makeModel(client: any FerryServicing, credentials: MemoryCredentials = MemoryCredentials()) -> AppModel {
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: client, credentials: credentials, defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        model.deviceName = "Test iPhone"
        return model
    }

    private func decodeMessage(kind: String, text: String, file: String) throws -> MessagePayload {
        let data = Data("""
        {"id":"m1","sequence":1,"kind":"\(kind)","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z","text":"\(text)","file":\(file)}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }

    private var fileJSON: String {
        "{\"name\":\"note.txt\",\"media_type\":\"text/plain\",\"size\":4,\"download_url\":\"/api/v1/files/f1\"}"
    }

    func waitUntil(timeout: Duration = .seconds(1), condition: @escaping @MainActor () -> Bool) async {
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: timeout)
        while !condition(), clock.now < deadline { try? await Task.sleep(for: .milliseconds(10)) }
    }
}

// Only the doubles that exercise attachments implement this. Keeping the
// default here rather than on the production protocol means a real conformance
// that forgets it is still a compile error.
@MainActor
protocol ScriptedServiceAPI: FerryServicing {
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload
}

extension ScriptedServiceAPI {
    // A double that checks the wire expiry implements this itself.
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text)
    }
    // Replies are off unless a double advertises them; a reply send then fails like an older server.
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload {
        throw FerryClient.ClientError.invalidResponse
    }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionInfo {
        SessionInfo(device: try await currentDevice(endpoint: endpoint, token: token), features: ServerFeatures())
    }
    // No live progress: the managed timeline stops watching, as on a server without the route.
    func agentProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Int64?) async throws -> AgentProgressView {
        throw FerryAPIError(status: 404, code: "timeline_not_found", message: "Not found")
    }
    // Sender photos are off unless a double advertises them.
    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> DevicePhoto {
        throw FerryAPIError(status: 404, code: "not_found", message: "Not found")
    }
    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws -> String {
        throw FerryClient.ClientError.invalidResponse
    }
    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws {
        throw FerryClient.ClientError.invalidResponse
    }
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview {
        throw FerryClient.ClientError.invalidResponse
    }
    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int? {
        throw FerryClient.ClientError.invalidResponse
    }
    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage { throw FerryClient.ClientError.invalidResponse }
    func playbackURL(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> URL { throw FerryClient.ClientError.invalidResponse }
    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        try JSONDecoder().decode(HistorySnapshot.self, from: Data(#"{"messages":[],"has_more":false,"next_before":0,"favorite_changes":[],"next_cursor":0,"next_edit_cursor":0,"next_favorite_cursor":0,"next_retraction_cursor":0}"#.utf8))
    }
    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload { throw FerryClient.ClientError.invalidResponse }
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults { throw FerryClient.ClientError.invalidResponse }
    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage { throw FerryClient.ClientError.invalidResponse }
    func download(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> TransferFile {
        let data = try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
        let result = try TransferFile(name: file.name)
        try data.write(to: result.url); return result
    }
    func imagePreview(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> Data {
        try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?, limit: Int) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction)
    }
    func editText(endpoint: ServerEndpoint, token: String, message: MessagePayload, text: String) async throws -> MessagePayload {
        throw FerryClient.ClientError.invalidResponse
    }
    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        throw FerryClient.ClientError.invalidResponse
    }
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        throw FerryClient.ClientError.invalidResponse
    }
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        throw FerryClient.ClientError.invalidResponse
    }
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        throw FerryClient.ClientError.invalidResponse
    }
    // An older server: no catalog, so the app stays on Default. Everything else is unsupported.
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        throw FerryAPIError(status: 404, code: "not_found", message: "Not found")
    }
    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail {
        throw FerryClient.ClientError.invalidResponse
    }
    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        throw FerryClient.ClientError.invalidResponse
    }
    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String], limit: Int64) async throws -> TransferFile {
        throw FerryClient.ClientError.invalidResponse
    }
    func integrations(endpoint: ServerEndpoint, token: String) async throws -> [IntegrationToken] {
        throw FerryClient.ClientError.invalidResponse
    }
    func createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?) async throws -> IssuedToken {
        throw FerryClient.ClientError.invalidResponse
    }
    func regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws -> IssuedToken {
        throw FerryClient.ClientError.invalidResponse
    }
    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws {
        throw FerryClient.ClientError.invalidResponse
    }
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus {
        throw FerryClient.ClientError.invalidResponse
    }
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt {
        throw FerryClient.ClientError.invalidResponse
    }
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt {
        throw FerryClient.ClientError.invalidResponse
    }
    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo {
        throw FerryClient.ClientError.invalidResponse
    }
    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo {
        throw FerryClient.ClientError.invalidResponse
    }
    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        throw FerryClient.ClientError.invalidResponse
    }
    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice] {
        throw FerryClient.ClientError.invalidResponse
    }
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws {
        throw FerryClient.ClientError.invalidResponse
    }
    // Tags. The opt-in reads fall back to the doubles' existing ones; the catalog is absent (an older server).
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?,
                  afterTag: Int64?, limit: Int) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction,
                           afterEdit: afterEdit, afterFavorite: afterFavorite, limit: limit)
    }
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults {
        guard tag == nil else { throw FerryClient.ClientError.invalidResponse }
        return try await search(endpoint: endpoint, token: token, term: term, kind: kind, before: before)
    }
    // The multi-value filter read falls back to the single-value one the doubles already script.
    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        guard kinds.count <= 1, tags.count <= 1 else { throw FerryClient.ClientError.invalidResponse }
        return try await search(endpoint: endpoint, token: token, term: term, kind: kinds.first ?? .all, tag: tags.first, before: before)
    }
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog {
        throw FerryAPIError(status: 404, code: "not_found", message: "Not found")
    }
    func createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft) async throws -> TagInfo {
        throw FerryClient.ClientError.invalidResponse
    }
    func updateTag(endpoint: ServerEndpoint, token: String, id: String, update: TagUpdate, expectedRevision: String) async throws -> TagSaved {
        throw FerryClient.ClientError.invalidResponse
    }
    func deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String) async throws -> Int64 {
        throw FerryClient.ClientError.invalidResponse
    }
    func tagUsage(endpoint: ServerEndpoint, token: String, id: String) async throws -> TagUsage {
        throw FerryClient.ClientError.invalidResponse
    }
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange] {
        throw FerryClient.ClientError.invalidResponse
    }
    func copyTags(endpoint: ServerEndpoint, token: String, expectedRevision: String, from: String, to: String, ids: [String]) async throws -> TagCopyResult {
        throw FerryClient.ClientError.invalidResponse
    }
}

@MainActor
private class BaseService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload {
        throw FerryClient.ClientError.invalidResponse
    }
    // Declared here, not inherited from the protocol extension: a member that
    // only exists as an extension default cannot be overridden.
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        throw FerryClient.ClientError.invalidResponse
    }
}

@MainActor
private final class HoldingPreviewService: BaseService {
    var tokens: [String] = []
    private var waiter: CheckedContinuation<Void, Never>?
    var holding: Bool { waiter != nil }
    private var released = false
    func release() { released = true; waiter?.resume(); waiter = nil }

    override func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload {
        tokens.append(url)
        if tokens.count == 1 && !released { await withCheckedContinuation { waiter = $0 } }
        return LinkPreviewPayload(title: "Harbor tour", description: "", image: nil)
    }
}

@MainActor
private final class AttachmentService: BaseService {
    private(set) var attachmentCalls = 0
    private let data: Data?

    init(data: Data?) { self.data = data }

    override func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        attachmentCalls += 1
        guard let data else { throw FerryClient.ClientError.invalidResponse }
        return data
    }
}

/// Holds the response open so the test can disconnect while it is in flight.
@MainActor
private final class SuspendingAttachmentService: BaseService {
    private(set) var isLoading = false
    private let data: Data?
    private var waiter: CheckedContinuation<Void, Never>?

    init(data: Data?) { self.data = data }

    func release() {
        waiter?.resume()
        waiter = nil
    }

    override func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        isLoading = true
        await withCheckedContinuation { waiter = $0 }
        guard let data else { throw FerryClient.ClientError.invalidResponse }
        return data
    }
}

final class URLStub: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) throws -> (HTTPURLResponse, Data))?
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        do {
            guard let handler = Self.handler else { throw URLError(.badServerResponse) }
            let (response, data) = try handler(request)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }
    override func stopLoading() {}
}

@MainActor
private final class ScriptedService: ScriptedServiceAPI {
    var messageCalls = 0
    private(set) var joinCount = 0
    private(set) var lastPassword: String?
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        joinCount += 1
        lastPassword = password
        return AccessClaim(device: device, token: "token-\(joinCount)")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        messageCalls += 1
        if messageCalls == 1 { throw FerryClient.ClientError.unauthorized }
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class DelayedJoinService: ScriptedServiceAPI {
    var isWaiting = false
    private var continuation: CheckedContinuation<AccessClaim, Never>?
    private let device = Device(id: "old", name: "Old iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        await withCheckedContinuation { continuation in
            self.continuation = continuation
            isWaiting = true
        }
    }
    func finishJoin() {
        isWaiting = false
        continuation?.resume(returning: AccessClaim(device: device, token: "old-token"))
        continuation = nil
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class DelayedAuthenticationService: ScriptedServiceAPI {
    var isWaiting = false
    private var continuation: CheckedContinuation<Device, Never>?
    private let oldDevice = Device(id: "old", name: "Old iPhone", createdAt: "2026-08-30T00:00:00Z")
    private let newDevice = Device(id: "new", name: "New iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: newDevice, token: "new-token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        await withCheckedContinuation { continuation in
            self.continuation = continuation
            isWaiting = true
        }
    }
    func finishOldAuthentication() {
        continuation?.resume(returning: oldDevice)
        continuation = nil
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class CancellablePollingService: ScriptedServiceAPI {
    var isPolling = false
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        isPolling = true
        defer { isPolling = false }
        try await Task.sleep(for: .seconds(30))
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class FileSendingService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage { MessagesPage(messages: [], nextCursor: after) }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        let data = Data("""
        {"id":"file","sequence":1,"kind":"file","sender_name":"Test iPhone","created_at":"2026-08-30T00:00:00Z","text":null,"file":{"name":"\(file.name)","media_type":"text/plain","size":\(file.size),"download_url":"/api/v1/files/file"}}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }
}

@MainActor
private final class FailedSendService: ScriptedServiceAPI {
    var messageCalls = 0
    let error: Error
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    init(error: Error) { self.error = error }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        messageCalls += 1
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw error }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw error }
}

@MainActor
private final class DelayedSendService: ScriptedServiceAPI {
    var isSendingText = false
    var isSendingFile = false
    private var textContinuation: CheckedContinuation<MessagePayload, Never>?
    private var fileContinuation: CheckedContinuation<MessagePayload, Never>?
    private var pendingText = ""
    private var pendingFile: SelectedFile?
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        pendingText = text
        isSendingText = true
        return await withCheckedContinuation { textContinuation = $0 }
    }
    func completeText() {
        isSendingText = false
        textContinuation?.resume(returning: message(kind: "text", text: "\"\(pendingText)\"", file: "null"))
        textContinuation = nil
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        pendingFile = file
        isSendingFile = true
        return await withCheckedContinuation { fileContinuation = $0 }
    }
    func completeFile() {
        isSendingFile = false
        let file = pendingFile!
        let payload = "{\"name\":\"\(file.name)\",\"media_type\":\"text/plain\",\"size\":\(file.size),\"download_url\":\"/api/v1/files/file\"}"
        fileContinuation?.resume(returning: message(kind: "file", text: "null", file: payload))
        fileContinuation = nil
    }
    private func message(kind: String, text: String, file: String) -> MessagePayload {
        let data = Data("""
        {"id":"\(UUID().uuidString)","sequence":1,"kind":"\(kind)","sender_name":"Test iPhone","created_at":"2026-08-30T00:00:00Z","text":\(text),"file":\(file)}
        """.utf8)
        return try! JSONDecoder().decode(MessagePayload.self, from: data)
    }
}

@MainActor
private final class RevokingDuringSendService: ScriptedServiceAPI {
    var isPolling = false
    var isSending = false
    var sendWasCancelled = false
    private var pollContinuation: CheckedContinuation<MessagesPage, Error>?
    private let device = Device(id: "ios", name: "Old iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "old-token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        return try await withCheckedThrowingContinuation { continuation in
            pollContinuation = continuation
            isPolling = true
        }
    }
    func revoke() {
        isPolling = false
        pollContinuation?.resume(throwing: FerryClient.ClientError.unauthorized)
        pollContinuation = nil
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        isSending = true
        do {
            try await Task.sleep(for: .seconds(30))
            fatalError("The test send should be cancelled")
        } catch {
            isSending = false
            if error is CancellationError { sendWasCancelled = true }
            throw error
        }
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
final class MemoryCredentials: CredentialStoring {
    var token: String?
    var saveError: Error?
    func token(for origin: String) throws -> String? { token }
    func save(token: String, for origin: String) throws {
        if let saveError { throw saveError }
        self.token = token
    }
    func removeToken(for origin: String) throws { token = nil }
}

private enum TestError: LocalizedError {
    case keychain
    var errorDescription: String? { "Test Keychain failure" }
}
