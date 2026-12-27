import AVFoundation
import ImageIO
import SwiftUI
import UniformTypeIdentifiers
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

    func testShareConnectionTracksAuthenticatedStartupLockAndDisconnect() async throws {
        let suite = "FerryShareStartup." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let settings = try TransferFile()
        let credentials = MemoryCredentials()
        let first = AppModel(client: BaseService(), credentials: credentials, defaults: defaults, shareFile: settings.url)
        defer { defaults.removePersistentDomain(forName: suite); withExtendedLifetime(settings) {} }
        XCTAssertThrowsError(try ShareConnection.load(from: settings.url))
        await first.connect()
        let unlocked = try ShareConnection.load(from: settings.url)
        XCTAssertEqual(unlocked.origin, first.serverAddress)
        XCTAssertEqual(unlocked.deviceID, first.currentDevice?.id)
        XCTAssertTrue(unlocked.lockRecord.isEmpty)
        first.setActive(false)

        try ShareConnection.remove(at: settings.url)
        let next = AppModel(client: BaseService(), credentials: credentials, defaults: defaults, shareFile: settings.url)
        defer { next.setActive(false) }
        await next.start()
        XCTAssertEqual(try ShareConnection.load(from: settings.url), unlocked)
        try await next.localLock.configure(current: "", replacement: "local")
        let locked = try ShareConnection.load(from: settings.url)
        XCTAssertEqual(locked.lockRecord, try next.localLock.shareRecord())
        XCTAssertFalse(locked.lockRecord.isEmpty)
        let store = ShareConnectionStore(file: settings.url, credentials: credentials)
        XCTAssertThrowsError(try store.token(for: unlocked))
        next.disconnect()
        XCTAssertThrowsError(try ShareConnection.load(from: settings.url))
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

    func testCancelServerChangeIgnoresLateJoinAndPreservesTheOldDraftAndQueue() async throws {
        let service = ChangingServerService(), credentials = MemoryCredentials()
        let model = makeModel(client: service, credentials: credentials)
        await model.connect()
        defer { model.setActive(false) }
        let original = model.sessionID
        model.draft = "keep this draft"
        model.queueTextFile("keep this file")
        let queued = model.files.map(\.id)
        model.beginServerChange()
        model.newServerAddress = "http://next.example"
        let attempt = Task { await model.confirmServerChange() }
        await waitUntil { service.pending != nil }
        XCTAssertNotNil(service.pending)
        model.cancelServerChange()
        service.finish()
        await attempt.value
        XCTAssertEqual(model.sessionID, original)
        XCTAssertEqual(model.serverAddress, "http://127.0.0.1:8080")
        XCTAssertEqual(model.draft, "keep this draft")
        XCTAssertEqual(model.files.map(\.id), queued)
        XCTAssertEqual(credentials.token, "token")
        XCTAssertFalse(model.changingServer)
    }

    func testFailedServerChangeCanBeCancelledWithoutLosingTheConnectedSession() async {
        let service = ChangingServerService(), credentials = MemoryCredentials()
        service.refuse = true
        let model = makeModel(client: service, credentials: credentials)
        await model.connect()
        defer { model.setActive(false) }
        model.draft = "keep this draft"
        let original = model.sessionID
        model.beginServerChange(); model.newServerAddress = "http://next.example"
        await model.confirmServerChange()
        XCTAssertNotNil(model.serverChangeError)
        XCTAssertTrue(model.changingServer)
        model.cancelServerChange()
        XCTAssertEqual(model.sessionID, original)
        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(model.draft, "keep this draft")
        XCTAssertEqual(credentials.token, "token")
    }

    func testEditUpdatesTheExistingRowAndAnOlderReadCannotUndoIt() async throws {
        let service = try EditingService(originalText: "original"), model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let original = try XCTUnwrap(model.messages.first)
        try await model.editText(original, text: "corrected")
        XCTAssertEqual(model.messages.count, 1)
        XCTAssertEqual(model.messages.first?.text, "corrected")
        // Reauthentication reads an older payload while preserving the loaded timeline.
        await model.resumeAfterUnlock()
        XCTAssertEqual(model.messages.count, 1)
        XCTAssertEqual(model.messages.first?.text, "corrected")
        XCTAssertEqual(model.messages.first?.senderName, original.senderName)
    }

    func testDeletionWinsOverAnEditReceiptThatWasAlreadyInFlight() async throws {
        let service = try EditingService(originalText: "original"), model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let original = try XCTUnwrap(model.messages.first)
        service.hold = true
        let edit = Task { try await model.editText(original, text: "corrected") }
        await waitUntil { service.pending != nil }
        await model.retract(original)
        service.finish()
        do { try await edit.value; XCTFail("A deleted message must stay deleted") } catch {}
        XCTAssertTrue(model.messages.isEmpty)
    }

    func testMessageDecoderRejectsUnknownAndMismatchedKinds() throws {
        XCTAssertThrowsError(try decodeMessage(kind: "video", text: "hello", file: "null"))
        XCTAssertThrowsError(try decodeMessage(kind: "text", text: "hello", file: fileJSON))
        XCTAssertThrowsError(try decodeMessage(kind: "file", text: "hello", file: fileJSON))
        XCTAssertEqual(try decodeMessage(kind: "text", text: "hello", file: "null").text, "hello")
        let legacy = Data(#"{"messages":[],"next_cursor":0}"#.utf8)
        let modern = Data(#"{"messages":[],"next_cursor":0,"edited_messages":[],"next_edit_cursor":0}"#.utf8)
        XCTAssertFalse(try JSONDecoder().decode(MessagesPage.self, from: legacy).supportsEdits)
        XCTAssertTrue(try JSONDecoder().decode(MessagesPage.self, from: modern).supportsEdits)
        let invalid = Data(#"{"messages":[],"next_cursor":0,"next_edit_cursor":-1}"#.utf8)
        XCTAssertThrowsError(try JSONDecoder().decode(MessagesPage.self, from: invalid))
    }

    func testFavoriteReceiptAllowsOnlyAnUnstarAtSequenceZero() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080"), id = String(repeating: "a", count: 32)
        for value in [false, true] {
            URLStub.handler = { request in
                let receipt = try JSONSerialization.data(withJSONObject: ["id": id, "favorite": value, "sequence": 0])
                return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, receipt)
            }
            do {
                let receipt = try await client.setFavorite(endpoint: endpoint, token: "token", id: id, value: value)
                XCTAssertFalse(value, "A star requires a positive shared version")
                XCTAssertEqual(receipt.sequence, 0)
                XCTAssertFalse(receipt.favorite)
            } catch {
                XCTAssertTrue(value, "Idempotent removal of a never-starred message is valid")
                XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse)
            }
        }
    }

    func testModernReadsUseLiveOnlyWhileLegacyKeepsThePlainFeed() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        for liveOnly in [false, true] {
            // The stub runs on URLSession's thread. A plain closure that captures from this @MainActor test
            // inherits its isolation and traps there; @Sendable keeps it nonisolated. It only records.
            nonisolated(unsafe) var marks: [String?] = []
            URLStub.handler = { @Sendable request in
                marks.append(URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "live_only" }?.value)
                let body = Data(#"{"messages":[],"next_cursor":4}"#.utf8)
                return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, body)
            }
            _ = try await client.messages(endpoint: endpoint, token: "token", after: 0, afterRetraction: 0,
                                          afterEdit: 0, afterFavorite: 0, liveOnly: liveOnly)
            let original = try await client.message(endpoint: endpoint, token: "token", sequence: 4, liveOnly: liveOnly)
            XCTAssertNil(original, "A pending recall hidden by the live snapshot must not be revealed")
            XCTAssertEqual(marks, [liveOnly ? "1" : nil, liveOnly ? "1" : nil])
        }
    }

    func testClientBuildsAuthenticatedRequestAndMapsUnauthorized() async throws {
        let session = URLSession(configuration: configuration())
        let client = FerryClient(session: session)
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:8080/api/v1/messages?after=7&limit=200&after_retraction=0&after_edit=0")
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

    func testSessionProfileCapabilitiesAreOptionalAndDoNotReplaceDeviceIdentity() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        for supported in [false, true] {
            URLStub.handler = { request in
                let headers = supported ? ["X-Ferry-Sender-Names": "1", "X-Ferry-Sender-Photos": "1"] : [:]
                let data = Data(#"{"device":{"id":"0123456789abcdef0123456789abcdef","name":"iPhone","created_at":"2026-08-30T00:00:00Z"},"max_file_bytes":536870912}"#.utf8)
                return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: headers)!, data)
            }
            let result = try await client.sessionInfo(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "token")
            XCTAssertEqual(result.device.name, "iPhone")
            XCTAssertEqual(result.senderNames, supported)
            XCTAssertEqual(result.senderPhotos, supported)
        }
        let payload: [String: Any] = ["id": "message", "sequence": 1, "kind": "text", "sender_name": "Phone", "created_at": "2026-08-30T00:00:00Z", "text": "hello",
            "sender_id": "0123456789abcdef0123456789abcdef", "sender_photo": "0123456789abcdef"]
        let message = try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: payload))
        XCTAssertEqual(message.senderID, "0123456789abcdef0123456789abcdef")
        XCTAssertEqual(message.senderPhoto, "0123456789abcdef")
    }

    func testSharedAccessReadAndExplicitChangesUseTheCurrentSession() async throws {
        let service = AccessSettingsService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }

        let before = try await model.sharedAccess(password: nil)
        let changed = try await model.sharedAccess(password: "new shared password")
        let removed = try await model.sharedAccess(password: "")
        XCTAssertTrue(before)
        XCTAssertTrue(changed)
        XCTAssertFalse(removed)
        XCTAssertEqual(service.passwords, [nil, "new shared password", ""])
        XCTAssertEqual(service.tokens, ["token", "token", "token"])
        XCTAssertEqual(model.phase, .connected)
    }

    func testOwnSendRetainsKnownProfileAndTheFeedRefreshesMetadataWithoutAnEdit() async throws {
        let service = ProfileReceiptService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        model.draft = "mine"
        await model.send()
        let receipt = try XCTUnwrap(model.messages.last)
        XCTAssertEqual(receipt.senderID, service.identity.id)
        XCTAssertEqual(receipt.senderDisplayName, "Known name")
        XCTAssertEqual(receipt.senderPhoto, "0123456789abcdef")

        service.rows = [try service.message(sequence: 2, text: "same-version poll must not replace text",
            name: "Current server name", photo: "fedcba9876543210")]
        model.setActive(false); model.setActive(true)
        await waitUntil { model.messages.last?.senderPhoto == "fedcba9876543210" }
        XCTAssertEqual(model.messages.last?.text, "mine")
        XCTAssertEqual(model.messages.last?.senderDisplayName, "Current server name")
        XCTAssertEqual(model.messages.last?.senderPhoto, "fedcba9876543210")
    }

    func testTextOverTheServerLimitIsKeptWithAWayToSendIt() async throws {
        let service = ProfileReceiptService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let kept = String(repeating: "界", count: 21_846) // 65,538 UTF-8 bytes
        model.draft = kept
        await model.send() // ProfileReceiptService would accept it: the request must not be made.
        XCTAssertEqual(model.draft, kept)
        XCTAssertTrue(model.sendError?.contains(".txt file") == true)
        XCTAssertTrue(model.messages.allSatisfy { $0.text != kept })
    }

    func testEarlierRowsFollowASendersLatestProfile() async throws {
        let service = OtherSenderService()
        service.rows = [try service.message(sequence: 1, name: "Old name", photo: nil)]
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        XCTAssertEqual(model.messages.first?.senderDisplayName, "Old name")

        service.rows.append(try service.message(sequence: 2, name: "New name", photo: "fedcba9876543210"))
        model.setActive(false); model.setActive(true)
        await waitUntil { model.messages.count == 2 }
        XCTAssertEqual(model.messages.map(\.senderDisplayName), ["New name", "New name"])
        XCTAssertEqual(model.messages.map(\.senderPhoto), ["fedcba9876543210", "fedcba9876543210"])
    }

    func testStorageBudgetSurvivesForegroundChangesAndOptionalFailureDoesNotDisconnect() async throws {
        let service = StorageReadingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let session = try XCTUnwrap(model.storageSession)
        let deadline = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(service.reads, 1)
        XCTAssertNil(model.serverStorage)
        XCTAssertEqual(model.phase, .connected)
        model.setActive(false)
        XCTAssertNil(model.storageSession)
        model.setActive(true)
        let unchanged = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(deadline, unchanged)
        XCTAssertEqual(service.reads, 1)

        model.disconnect()
        service.fails = false
        await model.connect()
        _ = try await model.refreshServerStorageIfDue(session: XCTUnwrap(model.storageSession))
        XCTAssertEqual(service.reads, 2)
        XCTAssertEqual(model.serverStorage?.percentUsed, 100) // Zero available bytes is a valid reading.
    }

    func testReopenedAccessSettingsWaitForTheSubmittedWriteWithoutReplayingIt() async throws {
        let service = AccessSettingsService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        service.delay = true
        let write = Task { try await model.sharedAccess(password: "new password") }
        await waitUntil { service.pending != nil }
        write.cancel() // Leaving Settings cancels the view's awaiter, not the submitted request.
        service.delay = false
        var readStarted = false
        let read = Task { readStarted = true; return try await model.sharedAccess(password: nil) }
        await waitUntil { readStarted }
        XCTAssertEqual(service.passwords, ["new password"])
        service.finish(revoked: false)
        do { _ = try await write.value; XCTFail("The retired view must not consume the receipt") }
        catch { XCTAssertTrue(error is CancellationError) }
        _ = try await read.value
        XCTAssertEqual(service.passwords, ["new password", nil])
    }

    func testAnOldAccessSettingResponseCannotAffectTheNextSession() async throws {
        for revoked in [false, true] {
            let service = AccessSettingsService()
            let model = makeModel(client: service, credentials: MemoryCredentials())
            await model.connect()
            let oldSession = model.sessionID
            service.delay = true
            let oldRead = Task { try await model.sharedAccess(password: nil) }
            await waitUntil { service.pending != nil }
            XCTAssertNotNil(service.pending)
            model.disconnect()
            await model.connect()
            XCTAssertNotEqual(model.sessionID, oldSession)
            service.finish(revoked: revoked)
            do {
                _ = try await oldRead.value
                XCTFail("An old Settings read must not reach the new session")
            } catch { XCTAssertTrue(error is CancellationError) }
            XCTAssertEqual(model.phase, .connected)
            XCTAssertNotNil(model.currentDevice)
            model.setActive(false)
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
        await waitUntil { service.messageCalls >= 4 }
        XCTAssertEqual(model.phase, .connected)
        XCTAssertGreaterThanOrEqual(service.messageCalls, 4, "A reconnected session must own a fresh polling task")
        model.setActive(false)
    }

    func testAReinstallDropsTheOldTokenButAnUpgradeKeepsIt() {
        for upgrade in [false, true] {
            let credentials = MemoryCredentials()
            credentials.token = "left-in-keychain"
            let suite = "FerryTests.\(UUID().uuidString)"
            let defaults = UserDefaults(suiteName: suite)!
            defer { defaults.removePersistentDomain(forName: suite) }
            if upgrade { defaults.set("http://old.example", forKey: "ferry.server.origin") }
            _ = AppModel(client: BaseService(), credentials: credentials, defaults: defaults)
            XCTAssertEqual(credentials.token, upgrade ? "left-in-keychain" : nil)
            credentials.token = "after-first-launch"
            _ = AppModel(client: BaseService(), credentials: credentials, defaults: defaults)
            XCTAssertEqual(credentials.token, "after-first-launch", "Only the first launch of an install clears tokens")
        }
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

    func testSendingAFilePublishesTheTextAfterIt() async throws {
        let service = QueueSendingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let fileURL = FileManager.default.temporaryDirectory.appending(path: "ferry-\(UUID().uuidString).txt")
        try Data("fixture".utf8).write(to: fileURL)
        defer { try? FileManager.default.removeItem(at: fileURL) }
        model.draft = "from the walk"
        model.selectFile(fileURL)

        await model.send()

        XCTAssertEqual(model.draft, "")
        XCTAssertNil(model.selectedFile)
        XCTAssertEqual(model.messages.map { $0.text ?? $0.file?.name }, [fileURL.lastPathComponent, "from the walk"])
        XCTAssertFalse(model.sendingFiles)
        model.setActive(false)
    }

    func testTextRefusedAfterItsFilesStaysForARetryThatSendsOnlyTheText() async throws {
        let service = QueueSendingService()
        service.failOnce = "text:the words"
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let urls = try queueFixtures(["a.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFiles(urls)
        model.draft = "the words"

        await model.send()
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.draft, "the words")
        XCTAssertEqual(model.sendError, "The files were sent, but not your text: Disk busy")

        await model.send()
        XCTAssertEqual(service.sent, ["a.txt", "text:the words", "text:the words"])
        XCTAssertEqual(model.draft, "")
        XCTAssertNil(model.sendError)
        model.setActive(false)
    }

    func testTextTooLongForAMessageHoldsItsFilesBack() async throws {
        let service = QueueSendingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let urls = try queueFixtures(["a.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFiles(urls)
        model.draft = String(repeating: "x", count: 65_537)

        await model.send()
        XCTAssertTrue(service.sent.isEmpty)
        XCTAssertEqual(model.files.count, 1)
        XCTAssertTrue(model.sendError?.contains(".txt file") == true)
        model.setActive(false)
    }

    func testOversizedFileIsRejectedBeforeUpload() throws {
        let model = makeModel(client: FileSendingService(), credentials: MemoryCredentials())
        let fileURL = FileManager.default.temporaryDirectory.appending(path: "oversized-\(UUID().uuidString).bin")
        FileManager.default.createFile(atPath: fileURL.path, contents: nil)
        let handle = try FileHandle(forWritingTo: fileURL)
        try handle.truncate(atOffset: UInt64(SelectedFile.maximumBytes + 1))
        try handle.close()
        defer { try? FileManager.default.removeItem(at: fileURL) }

        model.selectFile(fileURL)

        XCTAssertNil(model.selectedFile)
        XCTAssertEqual(model.sendError, TransferIO.overLimit(fileURL.lastPathComponent, limit: SelectedFile.maximumBytes).localizedDescription)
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

    func testAFileQueuedDuringASendLeavesItsTextAloneAndWaits() async throws {
        let service = DelayedSendService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let urls = try queueFixtures(["a.txt", "late.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFile(urls[0])
        model.draft = "the words"
        let send = Task { await model.send() }
        await waitUntil { service.isSendingFile }
        XCTAssertTrue(model.uploadingFile)
        model.selectFile(urls[1])
        service.completeFile()
        await waitUntil { service.isSendingText }

        XCTAssertFalse(model.uploadingFile, "Only the text is left to send")
        model.cancelUpload()
        service.completeText()
        await send.value

        XCTAssertEqual(model.draft, "")
        XCTAssertNil(model.sendError)
        XCTAssertEqual(model.files.map(\.name), ["late.txt"])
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
        try handle.truncate(atOffset: 1)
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
            XCTAssertEqual(error.localizedDescription, "File is larger than declared.")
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
        let selected = try XCTUnwrap(model.selectedFile)
        let multipart = try await client.multipartBody(selected, boundary: "Fixture")
        let body = try withExtendedLifetime(multipart) { try Data(contentsOf: multipart.url) }
        let header = Data("filename=\"image.png\"\r\nContent-Type: image/png\r\n\r\n".utf8) + Self.onePixelPNG
        XCTAssertNotNil(body.range(of: header))
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertTrue(request.value(forHTTPHeaderField: "Content-Type")?.hasPrefix("multipart/form-data; boundary=") == true)
            let response = Data("""
            {"id":"m1","sequence":1,"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z",
             "file":{"name":"image.png","media_type":"image/png","size":70,"download_url":"/api/v1/files/f1"}}
            """.utf8)
            return (HTTPURLResponse(url: request.url!, statusCode: 201, httpVersion: nil, headerFields: nil)!, response)
        }
        let message = try await client.sendFile(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "token",
                                                file: try XCTUnwrap(model.selectedFile))
        XCTAssertEqual(message.file?.mediaType, "image/png")
    }

    func testDiskDownloadChecksActualLengthWithoutContentLength() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        let file = FileInfo(name: "bytes.bin", mediaType: "application/octet-stream", size: 3, downloadURL: "/api/v1/files/f1")
        for count in [3, 2, 4] {
            URLStub.handler = { request in
                XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer token")
                return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data(repeating: 7, count: count))
            }
            do {
                var result: TransferFile? = try await client.download(endpoint: endpoint, token: "token", file: file)
                XCTAssertEqual(count, 3, "A short or oversized response must not become an exported file")
                let url = try XCTUnwrap(result).url
                XCTAssertEqual(try Data(contentsOf: url), Data(repeating: 7, count: 3))
                result = nil
                XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
            } catch { XCTAssertNotEqual(count, 3) }
        }
    }

    func testFileLimitSaveIncludesExpectedValueAndPreservesConflict() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "PUT")
            XCTAssertEqual(request.url?.path, "/api/v1/settings/file-limit")
            let stream = try XCTUnwrap(request.httpBodyStream)
            stream.open(); defer { stream.close() }
            var body = Data(), buffer = [UInt8](repeating: 0, count: 1024)
            while stream.hasBytesAvailable {
                let count = stream.read(&buffer, maxLength: buffer.count)
                if count <= 0 { break }; body.append(buffer, count: count)
            }
            let values = try JSONSerialization.jsonObject(with: body) as? [String: Int64]
            XCTAssertEqual(values, ["max_file_bytes": 1024, "expected_max_file_bytes": 512])
            let conflict = Data(#"{"error":{"code":"file_limit_changed","message":"changed elsewhere"}}"#.utf8)
            return (HTTPURLResponse(url: request.url!, statusCode: 409, httpVersion: nil, headerFields: nil)!, conflict)
        }
        do {
            _ = try await client.setFileLimit(endpoint: ServerEndpoint("http://127.0.0.1:8080"), token: "token", bytes: 1024, expected: 512)
            XCTFail("Expected a conflict")
        } catch let error as FerryAPIError {
            XCTAssertEqual(error.status, 409)
            XCTAssertEqual(error.code, "file_limit_changed")
        }
    }

    func testLongPasteQueuesExactUTF8BytesWithoutSendingOrReplacingTheDraft() async throws {
        let service = QueueSendingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let pasted = String(repeating: "é\n", count: 22_000)
        model.draft = "existing draft"
        model.queueTextFile(pasted)
        let file = try XCTUnwrap(model.selectedFile)
        guard case .pasted(let bytes) = file.contents else { return XCTFail("Expected pasted UTF-8 bytes") }
        XCTAssertEqual(bytes, Data(pasted.utf8))
        XCTAssertEqual(file.mediaType, "text/plain")
        XCTAssertTrue(file.name.hasSuffix(".txt"))
        XCTAssertEqual(model.draft, "existing draft")
        XCTAssertTrue(service.sent.isEmpty)
    }

    func testQueuedFilesUploadInOrderBeforeTheText() async throws {
        let service = QueueSendingService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let urls = try queueFixtures(["a.txt", "b.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.draft = "after them"
        model.selectFiles(urls)
        model.pasteImage(PastedImage(data: Self.onePixelPNG, mediaType: "image/png", filenameExtension: "png"))
        XCTAssertEqual(model.files.map(\.name), ["a.txt", "b.txt", "image.png"])

        await model.send()

        XCTAssertEqual(service.sent, ["a.txt", "b.txt", "image.png", "text:after them"])
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.messages.compactMap(\.file?.name), ["a.txt", "b.txt", "image.png"])
        XCTAssertEqual(model.draft, "")
        XCTAssertNil(model.sendError)
        model.setActive(false)
    }

    func testAFailedUploadKeepsItAndTheRestQueuedForRetry() async throws {
        let service = QueueSendingService()
        service.failOnce = "b.txt"
        let model = makeModel(client: service, credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let urls = try queueFixtures(["a.txt", "b.txt", "c.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFiles(urls)
        model.draft = "waits for all of them"

        await model.send()
        XCTAssertEqual(service.sent, ["a.txt", "b.txt"])
        XCTAssertEqual(model.files.map(\.name), ["b.txt", "c.txt"])
        XCTAssertEqual(model.draft, "waits for all of them")
        XCTAssertEqual(model.sendError, "Could not confirm b.txt: Disk busy")

        await model.send()
        XCTAssertEqual(service.sent, ["a.txt", "b.txt", "b.txt", "c.txt", "text:waits for all of them"])
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.messages.compactMap(\.file?.name), ["a.txt", "b.txt", "c.txt"])
        model.setActive(false)
    }

    func testTheQueueRefusesASelectionThatDoesNotFitAndKeepsWhatIsQueued() throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        let urls = try queueFixtures((1...AppModel.queueLimit).map { "\($0).txt" })
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFiles(Array(urls.prefix(2)))
        model.selectFiles(urls)
        XCTAssertEqual(model.files.count, 2)
        XCTAssertEqual(model.sendError, "Queue up to \(AppModel.queueLimit) files. No files added.")
        model.removeFile(model.files[0].id)
        XCTAssertEqual(model.files.map(\.name), ["2.txt"])
    }

    func testADroppedFileIsAPrivateCopyDeletedWithItsQueueEntry() async throws {
        let source = try XCTUnwrap(try queueFixtures(["photo"]).first)
        defer { try? FileManager.default.removeItem(at: source) }
        var copy: URL?
        do {
            let file = SelectedFile(dropped: try DroppedFile(copying: source, name: "Holiday.jpg"), size: 5)
            guard case .dropped(let dropped) = file.contents else { return XCTFail("A drop must queue its private copy") }
            copy = dropped.url
            XCTAssertEqual(file.name, "Holiday.jpg")
            XCTAssertEqual(file.mediaType, "image/jpeg")
            XCTAssertNotEqual(copy, source)
            XCTAssertEqual(try Data(contentsOf: XCTUnwrap(copy)), try Data(contentsOf: source))
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(copy).path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: source.path))
    }

    func testADroppedImageIsQueuedAndDroppedTextIsReported() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let folder = FileManager.default.temporaryDirectory.appending(path: "drop-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let image = folder.appending(path: "shot.png")
        try Self.onePixelPNG.write(to: image)

        XCTAssertTrue(model.drop([try XCTUnwrap(NSItemProvider(contentsOf: image)), NSItemProvider(object: "just text" as NSString)]))
        XCTAssertFalse(model.canSend)
        await waitUntil { !model.preparingFiles }

        let queued = try XCTUnwrap(model.files.first)
        XCTAssertEqual(model.files.count, 1)
        XCTAssertTrue(queued.name.hasSuffix(".png"))
        XCTAssertEqual(queued.mediaType, "image/png")
        XCTAssertEqual(queued.size, Int64(Self.onePixelPNG.count))
        guard case .dropped = queued.contents else { return XCTFail("A drop must queue its private copy") }
        XCTAssertEqual(model.sendError, "Not queued:\nItem 2: Drop files, not text or links.")
        model.setActive(false)
    }

    /// The Photos picker delivers items one by one; each takes as long as its
    /// copy (or its download from iCloud), and the queue keeps the order chosen.
    func testPickedItemsJoinTheQueueInSelectionOrderHoweverLongEachTakes() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        model.draft = "kept"

        let accepted = model.prepareFiles(count: 3) { index in
            try await Task.sleep(for: .milliseconds(30 - index * 10))
            return Self.pickedItem(index)
        }
        XCTAssertTrue(accepted)
        XCTAssertTrue(model.preparingFiles)
        XCTAssertFalse(model.canSend)
        XCTAssertFalse(model.canAddFiles)
        await waitUntil { !model.preparingFiles }

        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg", "photo-2.jpg", "photo-3.jpg"])
        XCTAssertNil(model.sendError)
        XCTAssertEqual(model.draft, "kept")
        XCTAssertTrue(model.canSend)
    }

    func testAPickedItemThatCannotBeLoadedIsReportedAndTheRestAreQueued() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())

        let accepted = model.prepareFiles(count: 3) { index in
            if index == 1 { throw DropIssue("This photo or video could not be read.") }
            return Self.pickedItem(index)
        }
        XCTAssertTrue(accepted)
        await waitUntil { !model.preparingFiles }

        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg", "photo-3.jpg"])
        XCTAssertEqual(model.sendError, "Not queued:\nItem 2: This photo or video could not be read.")
    }

    func testAPickedSelectionFitsTheRoomLeftAndALargerOneAddsNothing() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        XCTAssertEqual(model.queueRoom, AppModel.queueLimit)
        let urls = try queueFixtures(["a.txt", "b.txt"])
        defer { urls.forEach { try? FileManager.default.removeItem(at: $0) } }
        model.selectFiles(urls)
        let room = AppModel.queueLimit - 2
        XCTAssertEqual(model.queueRoom, room)

        XCTAssertFalse(model.prepareFiles(count: room + 1) { Self.pickedItem($0) })
        XCTAssertFalse(model.preparingFiles)
        XCTAssertEqual(model.files.map(\.name), ["a.txt", "b.txt"])
        XCTAssertEqual(model.sendError, "Queue up to \(AppModel.queueLimit) files. No files added.")

        XCTAssertTrue(model.prepareFiles(count: room) { Self.pickedItem($0) })
        await waitUntil { !model.preparingFiles }
        XCTAssertEqual(model.files.count, AppModel.queueLimit)
        XCTAssertEqual(Array(model.files.map(\.name).prefix(3)), ["a.txt", "b.txt", "photo-1.jpg"])
        XCTAssertEqual(model.queueRoom, 0)
        XCTAssertFalse(model.canAddFiles)
        XCTAssertNil(model.sendError)
    }

    func testASelectionMadeWhileAnotherIsBeingPreparedAddsNothing() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        let items = HeldItems()
        XCTAssertTrue(model.prepareFiles(count: 1) { try await items.load($0) })
        await waitUntil { items.isWaiting }

        XCTAssertFalse(model.prepareFiles(count: 1) { Self.pickedItem($0) })
        XCTAssertEqual(model.sendError, "Wait for the files being prepared. No files added.")
        items.release()
        await waitUntil { !model.preparingFiles }

        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg"])
    }

    func testStopPreparingKeepsWhatIsQueuedAndAddsNothingMore() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let items = HeldItems(from: 1)
        XCTAssertTrue(model.prepareFiles(count: 3) { try await items.load($0) })
        await waitUntil { items.isWaiting }
        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg"])

        model.stopPreparing()
        // The copy in flight finished anyway: it must not slip into the queue after Stop.
        items.release()
        await waitUntil { !model.preparingFiles }

        XCTAssertFalse(model.preparingFiles)
        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg"])
        XCTAssertEqual(items.loaded, [0, 1])
        XCTAssertEqual(model.sendError, "Preparation stopped. Files already queued were kept.")
        XCTAssertTrue(model.canSend)
    }

    func testAnItemLoadedAfterTheSessionEndedNeverEntersTheNextQueue() async throws {
        let model = makeModel(client: QueueSendingService(), credentials: MemoryCredentials())
        model.accessPassword = "4444"
        await model.connect()
        let stale = HeldItems()
        XCTAssertTrue(model.prepareFiles(count: 2) { try await stale.load($0) })
        await waitUntil { stale.isWaiting }

        model.disconnect()
        XCTAssertFalse(model.preparingFiles)
        await model.connect()
        let next = HeldItems()
        XCTAssertTrue(model.prepareFiles(count: 1) { try await next.load($0) })
        await waitUntil { next.isWaiting }
        stale.release()
        await waitUntil { stale.finished }
        try await Task.sleep(for: .milliseconds(20)) // The old batch runs to its end.

        XCTAssertTrue(model.files.isEmpty, "A copy from the old session must be discarded")
        XCTAssertTrue(model.preparingFiles, "The old batch must not end the new session's preparation")
        XCTAssertEqual(stale.loaded, [0], "The old batch must not continue into the new session")
        next.release()
        await waitUntil { !model.preparingFiles }
        XCTAssertEqual(model.files.map(\.name), ["photo-1.jpg"])
        XCTAssertNil(model.sendError)
        model.setActive(false)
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

    func testRenderedThumbnailsSurviveCountPressureAndOnlySelectedOriginalIsLoaded() async throws {
        let service = AttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        var rows: [MessagePayload] = []
        for index in 1...70 {
            let object: [String: Any] = ["id": "image-\(index)", "sequence": index, "kind": "file", "sender_name": "Phone",
                "created_at": "2026-08-30T00:00:00Z",
                "file": ["name": "photo.png", "media_type": "image/png", "size": Self.onePixelPNG.count,
                         "download_url": "/api/v1/files/image-\(index)"]]
            rows.append(try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object)))
        }
        for row in rows { model.showImage(row.id); await model.loadImage(for: row) }
        XCTAssertEqual(model.images.count, 70, "Count pressure cannot blank a composed message.")
        for row in rows { XCTAssertNotNil(model.images[row.id] ?? nil) }
        for row in rows.prefix(40) { model.hideImage(row.id) }
        XCTAssertLessThanOrEqual(model.images.count, 64)
        for row in rows.suffix(30) { XCTAssertNotNil(model.images[row.id] ?? nil) }
        let selected = rows[69]
        await model.loadFullImage(for: selected)
        XCTAssertEqual(Set(model.fullImages.keys), [selected.id])
        XCTAssertNotNil(model.fullImages[selected.id] ?? nil)
        XCTAssertEqual(service.attachmentCalls, 71, "Seventy thumbnails and only one explicitly selected original.")
        model.releaseFullImage(selected.id)
        XCTAssertTrue(model.fullImages.isEmpty)
        for row in rows.suffix(30) { model.hideImage(row.id) }
        model.setActive(false)
    }

    func testAQueuedOldSelectionNeverReadsItsOriginalAndTheNewSelectionPrecedesPreviews() async throws {
        let service = QueuedImageService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { service.release(); model.setActive(false) }
        func row(_ id: String) throws -> MessagePayload {
            let object: [String: Any] = ["id": id, "sequence": 1, "kind": "file", "sender_name": "Phone",
                "created_at": "2026-08-30T00:00:00Z",
                "file": ["name": "photo.png", "media_type": "image/png", "size": Self.onePixelPNG.count,
                         "download_url": "/api/v1/files/" + id]]
            return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
        }
        let active = try row("active"), previous = try row("previous")
        let preview = try row("preview"), selected = try row("selected")
        let first = Task { await model.loadImage(for: active) }
        await waitUntil { service.isWaiting }
        XCTAssertTrue(service.isWaiting)
        var previousQueued = false, previewQueued = false, selectedQueued = false
        let old = Task { previousQueued = true; await model.loadFullImage(for: previous) }
        await waitUntil { previousQueued }
        let neighbor = Task { previewQueued = true; await model.loadImage(for: preview) }
        await waitUntil { previewQueued }
        let next = Task { selectedQueued = true; await model.loadFullImage(for: selected) }
        await waitUntil { selectedQueued }
        XCTAssertEqual(service.reads, ["preview:active"])

        service.release()
        await first.value; await old.value; await neighbor.value; await next.value
        XCTAssertEqual(service.reads, ["preview:active", "full:selected", "preview:preview"])
        XCTAssertEqual(Set(model.fullImages.keys), ["selected"])
        XCTAssertNotNil(model.fullImages["selected"] ?? nil)
        XCTAssertNotNil(model.images["preview"] ?? nil)
        model.releaseFullImage("selected")
    }

    /// A lone photo becomes the first of a group while it is still being read: the row that asked first goes away.
    func testAnImageIsReadAgainWhenTheRowThatStartedItsReadLeaves() async throws {
        let service = QueuedImageService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { service.release(); model.setActive(false) }
        let object: [String: Any] = ["id": "active", "sequence": 1, "kind": "file", "sender_name": "Phone",
            "created_at": "2026-08-30T00:00:00Z",
            "file": ["name": "photo.png", "media_type": "image/png", "size": Self.onePixelPNG.count,
                     "download_url": "/api/v1/files/active"]]
        let message = try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
        let alone = Task { await model.loadImage(for: message) }
        await waitUntil { service.isWaiting }
        var joined = false
        let grouped = Task { joined = true; await model.loadImage(for: message) }
        await waitUntil { joined }
        alone.cancel(); service.release()
        await alone.value
        await waitUntil { service.isWaiting }
        XCTAssertEqual(service.reads, ["preview:active", "preview:active"])
        service.release()
        await grouped.value
        XCTAssertNotNil(model.images["active"] ?? nil)
    }

    func testCopyingAGroupWritesOneImagePerPhotoAndSkipsItsOtherFiles() async throws {
        let model = makeModel(client: QueuedImageService(data: Self.onePixelPNG), credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let members = [try decodeImageMessage(id: "a"), try decodeImageMessage(id: "b", type: "application/pdf"), try decodeImageMessage(id: "c")]
        let images = ImageCopy.images(in: members), pasteboard = UIPasteboard.withUniqueName()
        XCTAssertEqual(images.map(\.id), ["a", "c"])
        XCTAssertTrue(ImageCopy.images(in: Array(repeating: members[0], count: ImageCopy.maxImages + 1)).isEmpty)
        model.imageCopy.start(images, key: "batch:g", model: model, pasteboard: pasteboard)
        XCTAssertEqual(model.imageCopy.note, .init(key: "batch:g", text: "Copying 2 images…"))
        await waitUntil { model.imageCopy.note?.text == "Copied" }
        XCTAssertEqual(pasteboard.numberOfItems, 2)
        XCTAssertEqual(pasteboard.data(forPasteboardType: UTType.png.identifier), Self.onePixelPNG)
    }

    func testLeavingDuringAnImageCopyLeavesThePasteboardAlone() async throws {
        let service = SuspendingAttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let pasteboard = UIPasteboard.withUniqueName()
        pasteboard.string = "before"
        model.imageCopy.start([try decodeImageMessage()], key: "m1", model: model, pasteboard: pasteboard)
        await waitUntil { service.isLoading }
        model.setActive(false); service.release()
        await waitUntil { model.imageCopy.note?.failed == true }
        XCTAssertEqual(pasteboard.string, "before")
        XCTAssertFalse(pasteboard.hasImages)
    }

    func testTextCopiedWhileAnImageLoadsIsNotReplaced() async throws {
        let service = SuspendingAttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        let pasteboard = UIPasteboard.withUniqueName()
        model.imageCopy.start([try decodeImageMessage()], key: "m1", model: model, pasteboard: pasteboard)
        await waitUntil { service.isLoading }
        pasteboard.string = "newer"; service.release()
        await waitUntil { model.imageCopy.note?.failed == true }
        XCTAssertEqual(model.imageCopy.note?.text, "Something else was copied meanwhile. Copy again.")
        XCTAssertEqual(pasteboard.string, "newer")
    }

    func testAnImageFewAppsCanPasteIsCopiedAsJPEG() async throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1; format.opaque = true
        let square = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 4), format: format).image { $0.fill(CGRect(x: 0, y: 0, width: 8, height: 4)) }
        let tiff = NSMutableData()
        let output = try XCTUnwrap(CGImageDestinationCreateWithData(tiff, UTType.tiff.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(output, try XCTUnwrap(square.cgImage), nil)
        XCTAssertTrue(CGImageDestinationFinalize(output))
        let item = try await PasteboardImage.item(tiff as Data)
        XCTAssertEqual(item.type, UTType.jpeg.identifier)
        XCTAssertEqual(UIImage(data: item.data)?.size, CGSize(width: 8, height: 4))
        let kept = try await PasteboardImage.item(Self.onePixelPNG)
        XCTAssertEqual(kept.data, Self.onePixelPNG)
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

    func testAnUncooperativeReadCannotReappearAfterForegroundRevalidation() async throws {
        let service = SuspendingAttachmentService(data: Self.onePixelPNG)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()
        let load = Task { await model.loadImage(for: message) }
        await waitUntil { service.isLoading }
        model.setActive(false)
        model.setActive(true)
        // The test transport deliberately returns bytes despite cancellation of its child Task.
        service.release()
        await load.value
        XCTAssertTrue(model.images.isEmpty, "A retired read ticket cannot repopulate the resumed session.")
        model.setActive(false)
    }

    func testInvalidatedSelectedOriginalResolvesUnavailableWithoutRereading() async throws {
        let service = PreviewValidationService()
        service.original = Self.onePixelPNG
        service.holdNextValidation = true
        let model = makeModel(client: service, credentials: MemoryCredentials())
        defer { service.finishValidation(.success([])); model.setActive(false) }
        let startup = Task { await model.connect() }
        await waitUntil { service.validationWaiting }
        let message = try decodeImageMessage()
        await model.loadFullImage(for: message)
        XCTAssertNotNil(model.fullImages[message.id] ?? nil)
        XCTAssertEqual(service.originalReads, 1)
        // A persisted inventory may retire this ID while its explicitly opened original is loading.
        service.finishValidation(.success([message.id]))
        await startup.value
        await waitUntil { model.fullImages[message.id] != nil && (model.fullImages[message.id] ?? nil) == nil }
        XCTAssertTrue(model.fullImages.keys.contains(message.id), "Retirement must resolve the page instead of leaving an idle spinner.")
        XCTAssertNil(model.fullImages[message.id] ?? nil)
        await model.loadFullImage(for: message)
        XCTAssertEqual(service.originalReads, 1, "Invalidation must not implicitly fetch the original again.")
        model.releaseFullImage(message.id)
    }

    func testPreviewValidationFailureDoesNotStopNewMessagesOrRecalls() async throws {
        let service = PreviewValidationService()
        let first = try decodeMessage(kind: "text", text: "Before recall", file: "null")
        let next = try decodeMessage(kind: "text", text: "New message", file: "null", id: "m2", sequence: 2)
        service.feed = { _, _ in MessagesPage(messages: [first], nextCursor: 1) }
        service.holdNextValidation = true
        let model = makeModel(client: service, credentials: MemoryCredentials())
        let startup = Task { await model.connect() }
        defer { service.finishValidation(.success([])); model.setActive(false) }
        await waitUntil { service.validationWaiting }
        await waitUntil { model.messages == [first] }
        XCTAssertTrue(service.validationWaiting)
        XCTAssertEqual(model.messages, [first], "The feed must advance while validation is pending.")

        service.feed = { after, recall in
            MessagesPage(messages: after < 2 ? [next] : [], nextCursor: 2,
                         retractedIDs: recall == 0 ? [first.id] : [], nextRetractionCursor: 1)
        }
        let failure = URLError(.timedOut)
        service.validationError = failure
        service.finishValidation(.failure(failure))
        await startup.value
        await waitUntil(timeout: .seconds(4)) { service.reconciliations >= 2 && model.messages == [next] }
        XCTAssertGreaterThanOrEqual(service.reconciliations, 2)
        XCTAssertEqual(model.messages, [next])
        XCTAssertEqual(model.phase, .connected)
        XCTAssertNil(model.statusMessage)
    }

    func testManualLockInvalidatesImagePreviewValidationBeforeUnlock() async throws {
        let service = PreviewValidationService()
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { service.reconciliations == 1 }
        XCTAssertEqual(service.reconciliations, 1)
        try await model.localLock.configure(current: "", replacement: "local password")
        let beforeLock = service.pauses
        model.lockNow()
        XCTAssertTrue(model.localLock.locked)
        XCTAssertEqual(service.pauses, beforeLock + 1)
        try await model.localLock.unlock("local password")
        await model.resumeAfterUnlock()
        await waitUntil { service.reconciliations == 2 }
        XCTAssertEqual(service.reconciliations, 2, "Unlocking must not wait for the old one-minute validation budget.")
    }

    func testAFailedSaveIsReportedInsteadOfSilentlyDoingNothing() async throws {
        let service = AttachmentService(data: nil)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        let data = await model.fileDownload(for: message)

        XCTAssertNil(data)
        XCTAssertEqual(model.sendError, FerryClient.ClientError.invalidResponse.errorDescription)
        model.setActive(false)
    }

    func testASaveFailingAfterDisconnectDoesNotSurfaceOnTheNewScreen() async throws {
        let service = SuspendingAttachmentService(data: nil)
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        let message = try decodeImageMessage()

        let save = Task { await model.fileDownload(for: message) }
        await waitUntil { service.isLoading }
        model.disconnect()
        service.release()

        let data = await save.value
        XCTAssertNil(data)
        XCTAssertNil(model.sendError)
    }

    func testJumpArrowWaitsUntilTheNewestRowsAreWellOutOfView() {
        // A phone-sized viewport: a third of 780 points is above the 120-point floor.
        XCTAssertFalse(JumpToLatest.isAway(bottomGap: 0, viewportHeight: 780))
        XCTAssertFalse(JumpToLatest.isAway(bottomGap: 260, viewportHeight: 780))
        XCTAssertTrue(JumpToLatest.isAway(bottomGap: 261, viewportHeight: 780))
        // A short viewport keeps the floor, so a few points never show the arrow.
        XCTAssertFalse(JumpToLatest.isAway(bottomGap: 120, viewportHeight: 240))
        XCTAssertTrue(JumpToLatest.isAway(bottomGap: 121, viewportHeight: 240))
    }

    func testAllNewMessagesFollowOnlyFromTheBottom() {
        XCTAssertTrue(JumpToLatest.follows(previousCount: 0, count: 40, atBottom: false), "first load")
        XCTAssertTrue(JumpToLatest.follows(previousCount: 40, count: 41, atBottom: true), "reader at the end")
        XCTAssertFalse(JumpToLatest.follows(previousCount: 40, count: 41, atBottom: false), "own sends and peer arrivals preserve reading position")
        XCTAssertFalse(JumpToLatest.follows(previousCount: 41, count: 40, atBottom: true), "recall")
        let near = JumpToLatest.Position(bottomGap: 40, viewportHeight: 780)
        XCTAssertFalse(near.atBottom, "Following stops before the arrow needs to appear")
        XCTAssertFalse(near.away)
        XCTAssertTrue(JumpToLatest.Position(bottomGap: 2, viewportHeight: 780).atBottom)
    }

    /// Holding the newest message scrolls to it whenever the space changes. A space that included the offset
    /// changed with every one of those scrolls, and two short messages froze the app.
    func testScrollingAloneDoesNotChangeTheChatSpace() {
        func space(offset: CGFloat, content: CGFloat = 418, container: CGFloat = 639, bottom: CGFloat = 118) -> ChatSpace {
            ChatSpace(ScrollGeometry(contentOffset: CGPoint(x: 0, y: offset), contentSize: CGSize(width: 402, height: content),
                                     contentInsets: EdgeInsets(top: 116, leading: 0, bottom: bottom, trailing: 0),
                                     containerSize: CGSize(width: 402, height: container)))
        }
        XCTAssertEqual(space(offset: -116), space(offset: -232))
        XCTAssertNotEqual(space(offset: -116), space(offset: -116, content: 505), "a row grew or arrived")
        XCTAssertNotEqual(space(offset: -116), space(offset: -116, container: 294), "the keyboard or the window")
        XCTAssertNotEqual(space(offset: -116), space(offset: -116, bottom: 162), "the composer grew")
    }

    func testRecallSelectionCountsTogglesAndCancelRecallsNothing() async throws {
        let service = RecallService(messages: try textMessages(3))
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()

        model.toggleRecallSelection("m1")
        XCTAssertNil(model.recallSelection, "Rows are not selectable outside selection mode")
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")
        model.toggleRecallSelection("m2")
        model.toggleRecallSelection("missing")
        model.toggleRecallSelection("m3")
        XCTAssertEqual(model.recallSelection?.ids, ["m1", "m3"])
        XCTAssertEqual(model.recallSelection?.ids.count, 2)
        XCTAssertEqual(model.recallSelection?.attempted, 0)

        model.cancelRecallSelection()
        await model.recallSelected() // A confirmation that outlived Cancel.

        XCTAssertNil(model.recallSelection)
        XCTAssertTrue(service.recallCalls.isEmpty)
        XCTAssertEqual(model.messages.map(\.id), ["m1", "m2", "m3"])
        model.setActive(false)
    }

    func testPartialRecallKeepsOnlyTheFailedItemSelectedForRetry() async throws {
        let service = RecallService(messages: try textMessages(4))
        service.failures["m2"] = FerryClient.ClientError.rejected("Disk unavailable")
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        model.startRecallSelection()
        for id in ["m3", "m1", "m2"] { model.toggleRecallSelection(id) }

        await model.recallSelected()

        XCTAssertEqual(service.recallCalls, ["m1", "m2", "m3"], "One request per item, in timeline order")
        XCTAssertEqual(model.messages.map(\.id), ["m2", "m4"])
        XCTAssertEqual(model.recallSelection?.ids, ["m2"])
        XCTAssertEqual(model.recallSelection?.failures, ["m2": "Disk unavailable"])
        XCTAssertEqual(model.recallSelection?.attempted, 3, "Two of three is reported as partial, not complete")
        XCTAssertEqual(model.recallSelection?.phase, .selecting)

        service.failures = [:]
        await model.recallSelected()

        XCTAssertEqual(service.recallCalls, ["m1", "m2", "m3", "m2"], "A retry sends only the failed item")
        XCTAssertEqual(model.messages.map(\.id), ["m4"])
        XCTAssertNil(model.recallSelection)
        model.setActive(false)
    }

    func testOnlyAFullFeedWithItsOwnAdvancingCursorContinuesImmediately() throws {
        let rows = try textMessages(MessagesPage.limit)
        for count in [0, 1, MessagesPage.limit - 1, MessagesPage.limit] {
            for retractions in [0, 1, MessagesPage.limit - 1, MessagesPage.limit] {
                for next in [9, 10, 11] as [Int64] {
                    for nextRetraction in [19, 20, 21] as [Int64] {
                        let page = MessagesPage(messages: Array(rows.prefix(count)), nextCursor: next,
                                                retractedIDs: rows.prefix(retractions).map(\.id),
                                                nextRetractionCursor: nextRetraction)
                        let backlog = (count == MessagesPage.limit && next == 11) ||
                            (retractions == MessagesPage.limit && nextRetraction == 21)
                        XCTAssertEqual(page.hasMore(after: 10, afterRetraction: 20), backlog)
                    }
                }
            }
        }
    }

    func testOverlappingPagesKeepEachUnrecalledMessageOnceInSequenceOrder() async throws {
        let rows = try textMessages(4)
        for first in 0..<3 {
            for second in 0..<3 where first != second {
                let order = [first, second, 3 - first - second]
                for mask in 0..<8 {
                    let service = RecallService(messages: [rows[2]])
                    let model = makeModel(client: service, credentials: MemoryCredentials())
                    // Connect while active (an inactive app does not connect), then stop the poll so
                    // the test chooses the next page.
                    await model.connect()
                    model.setActive(false)
                    let recalled = (0..<3).filter { mask & (1 << $0) != 0 }.map { rows[$0].id }
                    let arrivals = (order + order).map { rows[$0] } + [rows[3]]
                    service.nextPage = MessagesPage(messages: arrivals, nextCursor: 4, retractedIDs: recalled)
                    model.setActive(true)
                    await waitUntil { model.messages.last?.id == rows[3].id }
                    model.setActive(false)
                    XCTAssertEqual(model.messages, rows.filter { !recalled.contains($0.id) },
                                   "Arrival order \(order), recalled \(recalled)")
                }
            }
        }
    }

    func testAnItemRecalledByAnotherDeviceLeavesTheSelection() async throws {
        let service = RecallService(messages: try textMessages(3))
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")

        service.recalledElsewhere = ["m1"]
        model.setActive(false)
        model.setActive(true)
        await waitUntil { model.messages.count == 2 }

        XCTAssertEqual(model.messages.map(\.id), ["m2", "m3"])
        XCTAssertEqual(model.recallSelection?.ids, ["m2"])
        await model.recallSelected()
        XCTAssertEqual(service.recallCalls, ["m2"])
        XCTAssertEqual(model.messages.map(\.id), ["m3"])
        XCTAssertNil(model.recallSelection)
        model.setActive(false)
    }

    func testStopLetsTheSentRecallFinishAndKeepsTheRestSelected() async throws {
        let service = RecallService(messages: try textMessages(3))
        service.held = ["m1"]
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        model.startRecallSelection()
        for id in ["m1", "m2", "m3"] { model.toggleRecallSelection(id) }
        let run = Task { await model.recallSelected() }
        await waitUntil { service.isHolding }

        await model.recallSelected() // A repeated confirmation must not start a second batch.
        model.toggleRecallSelection("m2") // The confirmed scope cannot change mid-batch.
        model.cancelRecallSelection()
        XCTAssertEqual(model.recallSelection?.phase, .stopping)
        service.release()
        await run.value

        XCTAssertEqual(service.recallCalls, ["m1"])
        XCTAssertEqual(model.messages.map(\.id), ["m2", "m3"])
        XCTAssertEqual(model.recallSelection?.ids, ["m2", "m3"])
        XCTAssertEqual(model.recallSelection?.failures, [:])
        XCTAssertEqual(model.recallSelection?.attempted, 3)
        XCTAssertEqual(model.recallSelection?.phase, .selecting)
        model.setActive(false)
    }

    func testANewSessionEndsSelectionAndALateRecallCannotChangeIt() async throws {
        let service = RecallService(messages: try textMessages(2))
        service.held = ["m1"]
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")
        let run = Task { await model.recallSelected() }
        await waitUntil { service.isHolding }

        model.disconnect()
        XCTAssertNil(model.recallSelection)
        await model.connect()
        model.startRecallSelection()
        model.toggleRecallSelection("m2")
        service.release()
        await run.value

        XCTAssertEqual(service.recallCalls, ["m1"], "The old batch must not continue into the new session")
        XCTAssertEqual(model.messages.map(\.id), ["m1", "m2"])
        XCTAssertEqual(model.recallSelection?.ids, ["m2"])
        XCTAssertEqual(model.recallSelection?.phase, .selecting)
        model.setActive(false)
    }

    func testARevokedDeviceEndsTheBatchInsteadOfOfferingARetry() async throws {
        let service = RecallService(messages: try textMessages(2))
        service.failures["m1"] = FerryClient.ClientError.unauthorized
        let model = makeModel(client: service, credentials: MemoryCredentials())
        await model.connect()
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")

        await model.recallSelected()

        XCTAssertEqual(service.recallCalls, ["m1"])
        XCTAssertEqual(model.phase, .setup)
        XCTAssertNil(model.recallSelection)
        XCTAssertTrue(model.messages.isEmpty)
    }

    /// Text rows m1…mN whose sequences match their numbers.
    private func textMessages(_ count: Int) throws -> [MessagePayload] {
        try (1...count).map { n in
            let data = Data("""
            {"id":"m\(n)","sequence":\(n),"kind":"text","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z","text":"Text \(n)"}
            """.utf8)
            return try JSONDecoder().decode(MessagePayload.self, from: data)
        }
    }

    /// A file message carries no text at all; the decoder rejects a payload
    /// that has both, so this cannot go through `decodeMessage`.
    private func decodeImageMessage(id: String = "m1", type: String = "image/png") throws -> MessagePayload {
        let data = Data("""
        {"id":"\(id)","sequence":1,"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z",
         "file":{"name":"shot.png","media_type":"\(type)","size":70,"download_url":"/api/v1/files/f1"}}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }

    /// Smallest thing UIImage will actually decode; a handful of arbitrary bytes
    /// would make the success test pass for the wrong reason.
    private static let onePixelPNG = Data(base64Encoded: """
    iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==
    """)!

    private func configuration() -> URLSessionConfiguration {
        let value = URLSessionConfiguration.ephemeral
        value.protocolClasses = [URLStub.self]
        return value
    }

    /// What loading the picked item at `index` yields: a file named by its place in the selection.
    fileprivate static func pickedItem(_ index: Int) -> SelectedFile {
        SelectedFile(pasted: Data("photo \(index + 1)".utf8), name: "photo-\(index + 1).jpg", mediaType: "image/jpeg")
    }

    /// Small files named as given, in a fresh temporary folder each time.
    private func queueFixtures(_ names: [String]) throws -> [URL] {
        let folder = FileManager.default.temporaryDirectory.appending(path: "queue-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return try names.map { name in
            let url = folder.appending(path: name)
            try Data(name.utf8).write(to: url)
            return url
        }
    }

    private func makeModel(client: any FerryServicing, credentials: MemoryCredentials) -> AppModel {
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: client, credentials: credentials, defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        model.deviceName = "Test iPhone"
        return model
    }

    private func decodeMessage(kind: String, text: String, file: String, id: String = "m1", sequence: Int = 1) throws -> MessagePayload {
        let data = Data("""
        {"id":"\(id)","sequence":\(sequence),"kind":"\(kind)","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z","text":"\(text)","file":\(file)}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }

    private var fileJSON: String {
        "{\"name\":\"note.txt\",\"media_type\":\"text/plain\",\"size\":4,\"download_url\":\"/api/v1/files/f1\"}"
    }

    private func waitUntil(timeout: Duration = .seconds(1), condition: @escaping @MainActor () -> Bool) async {
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: timeout)
        while !condition(), clock.now < deadline { try? await Task.sleep(for: .milliseconds(10)) }
    }
}

// Only the doubles that exercise attachments implement this. Keeping the
// default here rather than on the production protocol means a real conformance
// that forgets it is still a compile error.
@MainActor
extension FerryServicing {
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64) async throws -> MessagePayload? {
        try await messages(endpoint: endpoint, token: token, after: sequence - 1, afterRetraction: 0, afterEdit: 0).messages.first { $0.sequence == sequence }
    }

    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage { throw FerryClient.ClientError.invalidResponse }

    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice] { throw FerryClient.ClientError.invalidResponse }

    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws { throw FerryClient.ClientError.invalidResponse }
    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws { throw FerryClient.ClientError.invalidResponse }
    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> Data { throw FerryClient.ClientError.invalidResponse }

    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        SessionPayload(device: try await currentDevice(endpoint: endpoint, token: token))
    }
    func fileLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64 { throw FerryClient.ClientError.invalidResponse }
    func setFileLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64 { throw FerryClient.ClientError.invalidResponse }
    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile {
        let data = try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
        let owned = try TransferFile(name: file.name), output = try owned.create()
        defer { try? output.close() }; try output.write(contentsOf: data)
        return owned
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
}

@MainActor
private class BaseService: FerryServicing {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage { throw FerryClient.ClientError.invalidResponse }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws { throw FerryClient.ClientError.invalidResponse }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        throw FerryClient.ClientError.invalidResponse
    }
    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile {
        let data = try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
        let owned = try TransferFile(name: file.name), output = try owned.create()
        defer { try? output.close() }; try output.write(contentsOf: data)
        return owned
    }
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    // Declared here, not inherited from the protocol extension: a member that
    // only exists as an extension default cannot be overridden.
    func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data {
        guard let file = message.file else { throw FerryClient.ClientError.invalidResponse }
        return try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
    }
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        throw FerryClient.ClientError.invalidResponse
    }
}

@MainActor
private final class PreviewValidationService: FerryServicing {
    let device = Device(id: String(repeating: "a", count: 32), name: "Phone", createdAt: "2026-08-30T00:00:00Z")
    var pauses = 0
    var reconciliations = 0
    var original: Data?
    var originalReads = 0
    var holdNextValidation = false
    var validationError: (any Error)?
    var feed: ((Int64, Int64) -> MessagesPage)?
    var validationWaiting: Bool { heldValidation != nil }
    private var heldValidation: CheckedContinuation<Set<String>, Error>?
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var result = SessionPayload(device: device)
        result.supportsImagePreviews = true
        return result
    }
    func pauseImagePreviews() { pauses += 1 }
    func reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>) async throws -> Set<String> {
        reconciliations += 1
        if holdNextValidation {
            holdNextValidation = false
            return try await withCheckedThrowingContinuation { heldValidation = $0 }
        }
        if let validationError { throw validationError }
        return []
    }
    func finishValidation(_ result: Result<Set<String>, Error>) {
        heldValidation?.resume(with: result); heldValidation = nil
    }
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        originalReads += 1
        guard let original else { throw FerryClient.ClientError.invalidResponse }
        return original
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        feed?(after, afterRetraction) ?? MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        throw FerryClient.ClientError.invalidResponse
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        throw FerryClient.ClientError.invalidResponse
    }
}

@MainActor
private final class EditingService: BaseService {
    let original: MessagePayload
    let corrected: MessagePayload
    var hold = false
    var pending: CheckedContinuation<MessagePayload, Error>?
    init(originalText: String) throws {
        func row(_ text: String, edit: Int64) throws -> MessagePayload {
            let value: [String: Any] = ["id": "m1", "sequence": 1, "kind": "text", "sender_name": "Original phone",
                "created_at": "2026-08-30T00:00:00Z", "text": text, "edit_sequence": edit, "edited_by": "Editor phone"]
            return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: value))
        }
        original = try row(originalText, edit: 0); corrected = try row("corrected", edit: 1)
    }
    override func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [original], nextCursor: 1, supportsEdits: true)
    }
    override func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload {
        if hold { return try await withCheckedThrowingContinuation { pending = $0 } }
        return corrected
    }
    override func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {}
    func finish() { pending?.resume(returning: corrected); pending = nil }
}

@MainActor
private final class StorageReadingService: BaseService {
    var reads = 0
    var fails = true
    override func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage {
        reads += 1
        if fails { throw FerryClient.ClientError.unauthorized }
        return try JSONDecoder().decode(ServerStorage.self, from: Data(#"{"available_bytes":0,"total_bytes":100}"#.utf8))
    }
}

@MainActor
private final class ProfileReceiptService: BaseService {
    let identity = Device(id: "0123456789abcdef0123456789abcdef", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    lazy var rows = [try! message(sequence: 1, text: "earlier", name: "Known name", photo: "0123456789abcdef")]
    override func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: identity, token: "token")
    }
    override func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { identity }
    override func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        let page = rows.filter { $0.sequence > after }
        return MessagesPage(messages: page, nextCursor: page.last?.sequence ?? after)
    }
    override func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try message(sequence: 2, text: text)
    }
    func message(sequence: Int64, text: String, name: String? = nil, photo: String? = nil) throws -> MessagePayload {
        var row: [String: Any] = ["id": "m\(sequence)", "sequence": sequence, "kind": "text", "text": text,
            "sender_name": identity.name, "created_at": identity.createdAt, "is_current_device": true]
        if let name { row["sender_id"] = identity.id; row["sender_display_name"] = name; row["sender_photo"] = photo }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }
}

@MainActor
private final class OtherSenderService: BaseService {
    var rows: [MessagePayload] = []
    override func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        let page = rows.filter { $0.sequence > after }
        return MessagesPage(messages: page, nextCursor: page.last?.sequence ?? after)
    }
    func message(sequence: Int64, name: String?, photo: String?) throws -> MessagePayload {
        var row: [String: Any] = ["id": "m\(sequence)", "sequence": sequence, "kind": "text", "text": "hello",
            "sender_name": "Pixel", "created_at": "2026-08-30T00:00:00Z", "sender_id": "fedcba9876543210fedcba9876543210"]
        row["sender_display_name"] = name; row["sender_photo"] = photo
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }
}

@MainActor
private final class ChangingServerService: BaseService {
    var pending: CheckedContinuation<AccessClaim, Error>?
    var refuse = false
    override func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        guard endpoint.origin == "http://next.example" else { return try await super.join(endpoint: endpoint, password: password, name: name) }
        if refuse { throw FerryClient.ClientError.rejected("Wrong password") }
        return try await withCheckedThrowingContinuation { pending = $0 }
    }
    func finish() {
        pending?.resume(returning: AccessClaim(device: Device(id: "new", name: "New server", createdAt: "2026-08-30T00:00:00Z"), token: "new-token"))
        pending = nil
    }
}

@MainActor
private final class AccessSettingsService: BaseService {
    var passwords: [String?] = []
    var tokens: [String] = []
    var delay = false
    var pending: CheckedContinuation<AccessPolicy, Error>?

    override func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        passwords.append(password); tokens.append(token)
        if delay { return try await withCheckedThrowingContinuation { pending = $0 } }
        return AccessPolicy(password_required: password != "")
    }

    func finish(revoked: Bool) {
        let current = pending; pending = nil
        if revoked { current?.resume(throwing: FerryClient.ClientError.unauthorized) }
        else { current?.resume(returning: AccessPolicy(password_required: true)) }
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

@MainActor
private final class QueuedImageService: BaseService {
    private let data: Data
    private var waiter: CheckedContinuation<Void, Never>?
    private(set) var reads: [String] = []
    var isWaiting: Bool { waiter != nil }
    init(data: Data) { self.data = data }
    func release() { waiter?.resume(); waiter = nil }
    override func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data {
        reads.append("preview:" + message.id)
        if message.id == "active" { await withCheckedContinuation { waiter = $0 } }
        return data
    }
    override func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        reads.append("full:" + (path.split(separator: "/").last.map(String.init) ?? path))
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

/// Serves a fixed timeline and records every recall request. A recall of an ID
/// in `failures` throws; one in `held` waits for `release()`, so a test can act
/// while it is in flight. Polls report `recalledElsewhere` as recalled by
/// another device.
@MainActor
private final class RecallService: FerryServicing {
    var nextPage: MessagesPage?
    var failures: [String: any Error] = [:]
    var held: Set<String> = []
    var recalledElsewhere: [String] = []
    private(set) var recallCalls: [String] = []
    private let timeline: [MessagePayload]
    private var waiter: CheckedContinuation<Void, Never>?
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")

    init(messages: [MessagePayload]) { timeline = messages }

    var isHolding: Bool { waiter != nil }

    func release() {
        waiter?.resume()
        waiter = nil
    }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        nextPage ?? MessagesPage(messages: timeline.filter { $0.sequence > after },
                                 nextCursor: max(after, timeline.last?.sequence ?? 0), retractedIDs: recalledElsewhere)
    }
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        recallCalls.append(id)
        if held.contains(id) { await withCheckedContinuation { waiter = $0 } }
        if let error = failures[id] { throw error }
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

private final class URLStub: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: ((URLRequest) throws -> (HTTPURLResponse, Data))?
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
private final class ScriptedService: FerryServicing {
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
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        messageCalls += 1
        if messageCalls == 2 { throw FerryClient.ClientError.unauthorized }
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class DelayedJoinService: FerryServicing {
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
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class DelayedAuthenticationService: FerryServicing {
    var isWaiting = false
    private var continuation: CheckedContinuation<Device, Never>?
    private let oldDevice = Device(id: "old", name: "Old iPhone", createdAt: "2026-08-30T00:00:00Z")
    private let newDevice = Device(id: "new", name: "New iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: newDevice, token: "new-token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        // Only the stored token's check is held; the new connection's own check answers at once.
        guard token == "old-token" else { return newDevice }
        return await withCheckedContinuation { continuation in
            self.continuation = continuation
            isWaiting = true
        }
    }
    func finishOldAuthentication() {
        continuation?.resume(returning: oldDevice)
        continuation = nil
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class CancellablePollingService: FerryServicing {
    var isPolling = false
    private var calls = 0
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        calls += 1
        if calls == 1 { return MessagesPage(messages: [], nextCursor: after) }
        isPolling = true
        defer { isPolling = false }
        try await Task.sleep(for: .seconds(30))
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}

@MainActor
private final class FileSendingService: FerryServicing {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage { MessagesPage(messages: [], nextCursor: after) }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        let data = Data("""
        {"id":"file","sequence":1,"kind":"file","sender_name":"Test iPhone","created_at":"2026-08-30T00:00:00Z","text":null,"file":{"name":"\(file.name)","media_type":"text/plain","size":\(file.size),"download_url":"/api/v1/files/file"}}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }
}

/// Stands in for items the system is still delivering: from index `from` on,
/// each load waits for `release()` and ignores cancellation, as a copy already
/// running inside the system's callback does.
@MainActor
private final class HeldItems {
    private(set) var loaded: [Int] = []
    private(set) var finished = false
    private let from: Int
    private var waiter: CheckedContinuation<Void, Never>?
    var isWaiting: Bool { waiter != nil }

    init(from: Int = 0) { self.from = from }

    func release() {
        waiter?.resume()
        waiter = nil
    }

    func load(_ index: Int) async throws -> SelectedFile {
        loaded.append(index)
        if index >= from {
            await withCheckedContinuation { waiter = $0 }
            finished = true
        }
        return FerryTests.pickedItem(index)
    }
}

/// Confirms each file with its own message, in order, and can fail one upload once.
@MainActor
private final class QueueSendingService: FerryServicing {
    var sent: [String] = []
    var failOnce: String?
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage { MessagesPage(messages: [], nextCursor: after) }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try record("text:" + text)
        let data = Data("""
        {"id":"text-\(sent.count)","sequence":\(sent.count),"kind":"text","sender_name":"Test iPhone","created_at":"2026-08-30T00:00:00Z","text":"\(text)","file":null}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }
    private func record(_ name: String) throws {
        sent.append(name)
        if failOnce == name {
            failOnce = nil
            throw FerryClient.ClientError.rejected("Disk busy")
        }
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        try record(file.name)
        let data = Data("""
        {"id":"file-\(sent.count)","sequence":\(sent.count),"kind":"file","sender_name":"Test iPhone","created_at":"2026-08-30T00:00:00Z","file":{"name":"\(file.name)","media_type":"\(file.mediaType)","size":\(file.size),"download_url":"/api/v1/files/file-\(sent.count)"}}
        """.utf8)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }
}

@MainActor
private final class FailedSendService: FerryServicing {
    var messageCalls = 0
    let error: Error
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    init(error: Error) { self.error = error }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        messageCalls += 1
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw error }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw error }
}

@MainActor
private final class DelayedSendService: FerryServicing {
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
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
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
private final class RevokingDuringSendService: FerryServicing {
    var isPolling = false
    var isSending = false
    var sendWasCancelled = false
    private var messageCalls = 0
    private var pollContinuation: CheckedContinuation<MessagesPage, Error>?
    private let device = Device(id: "ios", name: "Old iPhone", createdAt: "2026-08-30T00:00:00Z")

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "old-token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        messageCalls += 1
        if messageCalls == 1 { return MessagesPage(messages: [], nextCursor: after) }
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
private final class MemoryCredentials: CredentialStoring {
    var token: String?
    var saveError: Error?
    func token(for origin: String) throws -> String? { token }
    func save(token: String, for origin: String) throws {
        if let saveError { throw saveError }
        self.token = token
    }
    func removeToken(for origin: String) throws { token = nil }
    func removeAll() throws { token = nil }
}

private enum TestError: LocalizedError {
    case keychain
    var errorDescription: String? { "Test Keychain failure" }
}

extension FerryTests {
    func testCapturePermissionCallbacksCannotCrossBackgroundOrAReplacementAttempt() async throws {
        let microphone = PendingMicrophone(), cameraAccess = PendingCameraAccess()
        let model = AppModel(client: BaseService(), credentials: MemoryCredentials(),
                             defaults: UserDefaults(suiteName: UUID().uuidString)!,
                             voice: VoiceRecording(input: microphone), camera: CameraCapture(access: cameraAccess))
        await model.connect()
        defer { model.setActive(false) }
        model.draft = "keep draft"; model.queueTextFile("keep attachment")
        let queued = model.files

        model.voice.begin(in: model) { true }
        let staleVoice = try XCTUnwrap(microphone.reply)
        model.didBackground(); model.setActive(true)
        model.voice.begin(in: model) { true }
        staleVoice(true)
        XCTAssertEqual(model.voice.phase, .requesting)
        XCTAssertEqual(microphone.starts, 0)
        model.setActive(false); microphone.reply?(true)
        XCTAssertEqual(model.voice.phase, .authorized)
        model.setActive(true)
        XCTAssertEqual(model.voice.phase, .recording)
        XCTAssertFalse(model.canSend)
        await model.send() // Must not reach the service's sending methods.
        model.didBackground(); model.setActive(true)
        XCTAssertFalse(model.voice.busy)

        model.camera.begin(.photo, in: model) { true }
        let staleCamera = try XCTUnwrap(cameraAccess.reply)
        model.didBackground(); model.setActive(true)
        model.camera.begin(.photo, in: model) { true }
        staleCamera(true)
        XCTAssertNil(model.camera.picker)
        cameraAccess.reply?(true)
        XCTAssertNotNil(model.camera.picker)
        XCTAssertFalse(model.canSend)
        XCTAssertTrue(cameraAccess.media.allSatisfy { $0 == .video }, "Still photography never asks for audio")
        model.camera.cancel()
        XCTAssertEqual(model.files, queued)
        XCTAssertEqual(model.draft, "keep draft")
    }
}

@MainActor private final class PendingMicrophone: VoiceInput {
    var reply: (@MainActor @Sendable (Bool) -> Void)?
    var starts = 0
    func permission(_ reply: @escaping @MainActor @Sendable (Bool) -> Void) { self.reply = reply }
    func start(at url: URL, limit: TimeInterval, finished: @escaping @MainActor @Sendable (Result<Void, TransferIssue>) -> Void) throws { starts += 1 }
    func stop() {}
    func close() {}
}

@MainActor private final class PendingCameraAccess: CameraAccess {
    var reply: (@MainActor @Sendable (Bool) -> Void)?
    var media: [AVMediaType] = []
    func available(_ kind: CameraKind) -> Bool { true }
    func request(_ media: AVMediaType, reply: @escaping @MainActor @Sendable (Bool) -> Void) {
        self.media.append(media); self.reply = reply
    }
}
