import XCTest
@testable import Ferry

extension FerryTests {
    func testServerStorageUsesCurrentDeviceBearerAndUncachedGET() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        defer { URLStub.handler = nil }
        for status in [200, 404, 503] {
            URLStub.handler = { request in
                XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:8080/api/v1/server/storage")
                XCTAssertEqual(request.httpMethod, "GET")
                XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer device-token")
                XCTAssertEqual(request.cachePolicy, .reloadIgnoringLocalCacheData)
                let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
                return (response, Data(#"{"available_bytes":25,"total_bytes":100}"#.utf8))
            }
            do {
                let result = try await client.serverStorage(endpoint: endpoint, token: "device-token")
                XCTAssertEqual(status, 200); XCTAssertEqual(result.used, 0.75)
                XCTAssertEqual(result.availableBytes, 25); XCTAssertEqual(result.totalBytes, 100)
            } catch { XCTAssertNotEqual(status, 200, "Unexpected error: \(error)") }
        }
    }

    func testServerStorageRejectsInvalidCountsAndDistinguishesEmptyFromFull() throws {
        func decode(_ json: String) throws -> ServerStorage { try JSONDecoder().decode(ServerStorage.self, from: Data(json.utf8)) }
        for json in ["{}", #"{"available_bytes":0}"#, #"{"total_bytes":1}"#,
                     #"{"available_bytes":0,"total_bytes":0}"#, #"{"available_bytes":0,"total_bytes":-1}"#,
                     #"{"available_bytes":-1,"total_bytes":1}"#, #"{"available_bytes":2,"total_bytes":1}"#,
                     #"{"available_bytes":0.5,"total_bytes":2}"#, #"{"available_bytes":"1","total_bytes":2}"#,
                     #"{"available_bytes":false,"total_bytes":1}"#, #"{"available_bytes":1,"total_bytes":null}"#] {
            XCTAssertThrowsError(try decode(json), json)
        }
        XCTAssertEqual(try decode(#"{"available_bytes":0,"total_bytes":1}"#).percentUsed, 100)
        XCTAssertEqual(try decode(#"{"available_bytes":1,"total_bytes":1}"#).percentUsed, 0)
        XCTAssertGreaterThan(try decode(#"{"available_bytes":9223372036854775806,"total_bytes":9223372036854775807}"#).used, 0)
    }

    func testStorageSignalClampsAndInterpolatesEveryRGBInterval() {
        let cases: [(Double, StorageRGB)] = [
            (0, .init(33,119,222)), (50, .init(33,119,222)), (55, .init(100,112,209)), (60, .init(166,104,196)),
            (64, .init(193,136,125)), (68, .init(220,168,54)), (70, .init(221,170,48)), (71, .init(222,171,45)), (74, .init(224,174,36)),
            (77, .init(224,172,27)), (80, .init(223,170,17)), (87.5, .init(222,117,49)), (95, .init(220,64,81)), (100, .init(220,64,81))
        ]
        for (percent, rgb) in cases { XCTAssertEqual(StorageRGB.signal(percent: percent), rgb, "\(percent)%") }
    }

    func testHeaderReentryReusesSampleAndDeadlineEvenAfterBackground() async throws {
        let service = StorageService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let session = try XCTUnwrap(model.storageSession)
        let clock = ContinuousClock(), start = clock.now
        let deadline = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertGreaterThanOrEqual(deadline, start.advanced(by: .seconds(60)))
        XCTAssertLessThanOrEqual(deadline, clock.now.advanced(by: .seconds(60)))
        XCTAssertEqual(model.serverStorage?.percentUsed, 75)
        // New view tasks (settings, sheets, style toggle) must not reset the clock.
        for _ in 0..<4 {
            let same = try await model.refreshServerStorageIfDue(session: session)
            XCTAssertEqual(same, deadline)
        }
        model.enterBackground()
        XCTAssertNil(model.storageSession); XCTAssertNil(model.serverStorage)
        do { _ = try await model.refreshServerStorageIfDue(session: session); XCTFail("Inactive probe") } catch is CancellationError { }
        model.setActive(true)
        let same = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(same, deadline); XCTAssertEqual(model.serverStorage?.percentUsed, 75)
        XCTAssertEqual(service.storageCalls, 1)
    }

    func testOlderServerMissIsNeutralAndThrottledWithoutBreakingChat() async throws {
        let service = StorageService(), model = makeModel(client: service)
        service.unsupported = true
        await model.connect(); defer { model.setActive(false) }
        let session = try XCTUnwrap(model.storageSession)
        let deadline = try await model.refreshServerStorageIfDue(session: session)
        let same = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(same, deadline); XCTAssertEqual(service.storageCalls, 1)
        XCTAssertNil(model.serverStorage); XCTAssertNil(model.statusMessage); XCTAssertEqual(model.phase, .connected)
    }

    func testCancelledProbeCannotPublishOrRestartImmediatelyOnUncover() async throws {
        let service = StorageService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let session = try XCTUnwrap(model.storageSession)
        service.holdNext = true
        let old = Task { try await model.refreshServerStorageIfDue(session: session) }
        await waitUntil { service.holding }; XCTAssertTrue(service.holding)
        old.cancel() // Hidden header or disabled preference.
        let reserved = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(service.storageCalls, 1); XCTAssertNil(model.serverStorage)
        service.release()
        if case .success = await old.result { XCTFail("Late result updated a hidden header") }
        let same = try await model.refreshServerStorageIfDue(session: session)
        XCTAssertEqual(same, reserved); XCTAssertNil(model.serverStorage); XCTAssertEqual(service.storageCalls, 1)
    }

    func testLockDropsSampleButPreservesCadenceAndOfflineCannotRead() async throws {
        let service = StorageService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let first = try await model.refreshServerStorageIfDue(session: model.sessionID)
        try await model.localLock.configure(current: "", replacement: "lock")
        model.enterBackground(); model.setActive(true)
        XCTAssertTrue(model.localLock.locked); XCTAssertNil(model.storageSession); XCTAssertNil(model.serverStorage)
        do { _ = try await model.refreshServerStorageIfDue(session: model.sessionID); XCTFail("Locked probe") } catch is CancellationError { }
        try await model.localLock.unlock("lock")
        let same = try await model.refreshServerStorageIfDue(session: model.sessionID)
        XCTAssertEqual(same, first); XCTAssertNil(model.serverStorage)
        service.offline = true; model.setActive(true)
        await waitUntil { model.phase == .offline }; XCTAssertEqual(model.phase, .offline)
        XCTAssertNil(model.storageSession)
        do { _ = try await model.refreshServerStorageIfDue(session: model.sessionID); XCTFail("Offline probe") } catch is CancellationError { }
        XCTAssertEqual(service.storageCalls, 1)
    }

    func testNewJoinOwnsFreshDeadlineAndIgnoresPreviousServersLateResponse() async throws {
        let service = StorageService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let session = try XCTUnwrap(model.storageSession)
        service.holdNext = true
        let old = Task { try await model.refreshServerStorageIfDue(session: session) }
        await waitUntil { service.holding }; XCTAssertTrue(service.holding)
        model.disconnect(); model.serverAddress = "http://new.example"
        await model.connect()
        let newSession = try XCTUnwrap(model.storageSession)
        XCTAssertNotEqual(newSession, session); XCTAssertNil(model.serverStorage)
        _ = try await model.refreshServerStorageIfDue(session: newSession)
        XCTAssertEqual(model.serverStorage?.percentUsed, 50)
        service.release()
        if case .success = await old.result { XCTFail("Old session finished successfully") }
        XCTAssertEqual(model.serverStorage?.percentUsed, 50); XCTAssertEqual(service.storageCalls, 2)
    }
}

@MainActor
private final class StorageService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Phone", createdAt: "2026-08-30T00:00:00Z")
    var holdNext = false, unsupported = false, offline = false
    private var suspended: CheckedContinuation<Void, Never>?
    var holding: Bool { suspended != nil }
    private(set) var storageCalls = 0
    func release() { suspended?.resume(); suspended = nil }
    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage {
        storageCalls += 1
        let available = storageCalls == 1 ? 25 : 50
        if holdNext { holdNext = false; await withCheckedContinuation { suspended = $0 } }
        if unsupported { throw FerryClient.ClientError.invalidResponse }
        return try JSONDecoder().decode(ServerStorage.self, from: Data("{\"available_bytes\":\(available),\"total_bytes\":100}".utf8))
    }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "session") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        if offline { throw URLError(.notConnectedToInternet) }
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
}
