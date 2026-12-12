import XCTest
import SwiftUI
@testable import Ferry

@MainActor final class TimeDisplayTests: XCTestCase {
    private let locale = Locale(identifier: "en_US_POSIX")

    func testIANAChoicesUseDSTNamesAndRejectAbbreviationsOrPaths() {
        for id in ["UTC", "America/New_York", "America/Sao_Paulo", "Asia/Tokyo", "Europe/London"] {
            XCTAssertTrue(TimeDisplay.identifiers.contains(id), id)
            XCTAssertNotNil(TimeDisplay.zone(id))
        }
        XCTAssertTrue(TimeDisplay.identifiers.allSatisfy { $0 == "UTC" || $0.contains("/") })
        XCTAssertEqual(Set(TimeDisplay.identifiers).count, TimeDisplay.identifiers.count)
        for invalid in ["", "EST", "PST", "GMT+3", "Local", "../UTC", "/etc/localtime", "America//New_York", "Asia/Tokyo\n"] {
            XCTAssertFalse(TimeDisplay.validIdentifier(invalid), invalid)
            XCTAssertNil(TimeDisplay.zone(invalid), invalid)
        }
        XCTAssertEqual(TimeDisplay.zone("Asia/Kathmandu")?.secondsFromGMT(for: Date(timeIntervalSince1970: 1_800_000_000)), 20_700)
    }

    func testDeviceOverridePersistsAndTurningItOffImmediatelyFollowsTheServer() {
        let suite = "TimeDisplayTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let enabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let selected = AppStorage(wrappedValue: "UTC", TimeDisplay.deviceKey, store: defaults)
        XCTAssertFalse(enabled.wrappedValue)
        XCTAssertEqual(TimeDisplay.effective(server: "Asia/Tokyo", custom: enabled.wrappedValue, device: selected.wrappedValue).identifier, "Asia/Tokyo")

        selected.wrappedValue = "America/Sao_Paulo"
        enabled.wrappedValue = true
        let reopenedEnabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let reopenedZone = AppStorage(wrappedValue: "UTC", TimeDisplay.deviceKey, store: defaults)
        XCTAssertTrue(reopenedEnabled.wrappedValue)
        XCTAssertEqual(reopenedZone.wrappedValue, "America/Sao_Paulo")
        XCTAssertEqual(TimeDisplay.effective(server: "Europe/London", custom: reopenedEnabled.wrappedValue, device: reopenedZone.wrappedValue).identifier, "America/Sao_Paulo")
        enabled.wrappedValue = false
        XCTAssertEqual(TimeDisplay.effective(server: "Europe/London", custom: enabled.wrappedValue, device: selected.wrappedValue).identifier, "Europe/London")
        XCTAssertEqual(selected.wrappedValue, "America/Sao_Paulo", "Disabling the override keeps the previous device choice.")
    }

    func testMidnightAndDeviceDatesUseTheChosenZoneWithoutChangingTheInstant() throws {
        let raw = "2026-12-12T00:15:00.125Z"
        let instant = try XCTUnwrap(DeviceJSON.instant(raw))
        let saoPaulo = try XCTUnwrap(TimeDisplay.zone("America/Sao_Paulo"))
        let tokyo = try XCTUnwrap(TimeDisplay.zone("Asia/Tokyo"))
        XCTAssertTrue(TimeDisplay.text(raw, in: saoPaulo, locale: locale).contains("Dec 11"))
        XCTAssertTrue(TimeDisplay.text(raw, in: tokyo, locale: locale).contains("Dec 12"))
        XCTAssertTrue(TimeDisplay.text(instant, in: saoPaulo, locale: locale, date: .omitted).contains("9:15"))
        let device = ConnectedDevice(id: String(repeating: "a", count: 32), name: "Phone", kind: "iphone", createdAt: raw)
        XCTAssertTrue(device.joined(in: saoPaulo, locale: locale).contains("Dec 11"))
        XCTAssertTrue(device.joined(in: tokyo, locale: locale).contains("Dec 12"))
        XCTAssertEqual(DeviceJSON.instant(raw), instant)
        XCTAssertEqual(device.createdAt, raw, "Display preferences never rewrite wire/export timestamps.")
        XCTAssertEqual(instant.timeIntervalSince1970.truncatingRemainder(dividingBy: 1), 0.125, accuracy: 0.000_01)
    }

    func testDSTGapAndOverlapAreResolvedPerInstantNotByTheCurrentOffset() throws {
        let zone = try XCTUnwrap(TimeDisplay.zone("America/New_York"))
        let beforeGap = try XCTUnwrap(DeviceJSON.instant("2026-03-08T06:59:00Z"))
        let afterGap = try XCTUnwrap(DeviceJSON.instant("2026-03-08T07:00:00Z"))
        XCTAssertTrue(TimeDisplay.text(beforeGap, in: zone, locale: locale, date: .omitted).contains("1:59"))
        XCTAssertTrue(TimeDisplay.text(afterGap, in: zone, locale: locale, date: .omitted).contains("3:00"))
        XCTAssertEqual(afterGap.timeIntervalSince(beforeGap), 60)
        XCTAssertEqual(MessageExpiry.remaining(until: afterGap, now: beforeGap), "1m", "Changing the display zone cannot change expiry.")

        let first = try XCTUnwrap(DeviceJSON.instant("2026-11-01T05:30:00Z"))
        let second = try XCTUnwrap(DeviceJSON.instant("2026-11-01T06:30:00Z"))
        XCTAssertEqual(TimeDisplay.text(first, in: zone, locale: locale, date: .omitted),
                       TimeDisplay.text(second, in: zone, locale: locale, date: .omitted))
        XCTAssertEqual(zone.secondsFromGMT(for: first), -14_400)
        XCTAssertEqual(zone.secondsFromGMT(for: second), -18_000)
        XCTAssertEqual(second.timeIntervalSince(first), 3_600)
    }

    func testUnknownDeviceOrNewerServerZoneUsesExplicitUTCFallback() {
        let state = ServerTimeZoneState()
        let session = state.beginSessionRead()
        state.acceptSession("Future/City", ticket: session)
        XCTAssertEqual(state.identifier, "Future/City", "The reviewed server name is retained for CAS.")
        XCTAssertTrue(state.notice?.contains("UTC is used when following") == true)
        XCTAssertEqual(TimeDisplay.effective(server: state.identifier, custom: false, device: "Asia/Tokyo"), TimeDisplay.utc)
        XCTAssertEqual(TimeDisplay.effective(server: state.identifier, custom: true, device: "Asia/Tokyo").identifier, "Asia/Tokyo")
        XCTAssertEqual(TimeDisplay.effective(server: "Asia/Tokyo", custom: true, device: "EST"), TimeDisplay.utc)
    }

    func testDelayedPollCannotUndoASaveAndSessionReadCannotUndoItEither() async throws {
        let state = ServerTimeZoneState(), gate = TimeZoneReadGate()
        state.acceptSession("UTC", ticket: state.beginSessionRead())
        let old = try XCTUnwrap(state.refreshIfDue(force: true) { try await gate.read() })
        await waitFor { gate.waiting }
        XCTAssertNil(state.refreshIfDue(force: true) { XCTFail("Only one periodic read may be in flight"); return "UTC" })
        let staleSession = state.beginSessionRead()
        let saved = try await state.save("Asia/Tokyo", expected: "UTC") { "Asia/Tokyo" }
        XCTAssertEqual(saved, "Asia/Tokyo")
        state.acceptSession("UTC", ticket: staleSession)
        gate.finish("UTC")
        _ = await old.result
        XCTAssertEqual(state.identifier, "Asia/Tokyo")
        XCTAssertFalse(state.reading)
        XCTAssertFalse(state.writing)
    }

    func testSettingsReadRetiresAnEarlierPollAndOldServerCannotReplaceNewServer() async throws {
        let state = ServerTimeZoneState(), oldGate = TimeZoneReadGate(), newGate = TimeZoneReadGate()
        state.acceptSession("UTC", ticket: state.beginSessionRead())
        let old = try XCTUnwrap(state.refreshIfDue(force: true) { try await oldGate.read() })
        await waitFor { oldGate.waiting }
        let reviewed = try await state.read { "America/Sao_Paulo" }
        XCTAssertEqual(reviewed, "America/Sao_Paulo")
        oldGate.finish("UTC")
        _ = await old.result
        XCTAssertEqual(state.identifier, reviewed)

        let priorSession = state.beginSessionRead()
        state.reset()
        XCTAssertNil(state.identifier)
        XCTAssertEqual(state.availability, .unknown)
        state.acceptSession("UTC", ticket: priorSession)
        XCTAssertNil(state.identifier, "A Session response from the previous server is also retired.")
        let current = try XCTUnwrap(state.refreshIfDue { try await newGate.read() })
        await waitFor { newGate.waiting }
        newGate.finish("Europe/London")
        let received = try await current.value
        XCTAssertEqual(received, "Europe/London")
        XCTAssertEqual(state.identifier, "Europe/London")
    }

    func testLateReadFromPreviousServerCannotClearCurrentReadOrItsValue() async throws {
        let state = ServerTimeZoneState(), oldGate = TimeZoneReadGate(), newGate = TimeZoneReadGate()
        let old = try XCTUnwrap(state.refreshIfDue { try await oldGate.read() })
        await waitFor { oldGate.waiting }
        state.reset()
        let current = try XCTUnwrap(state.refreshIfDue { try await newGate.read() })
        await waitFor { newGate.waiting }
        oldGate.finish("America/New_York")
        _ = await old.result
        XCTAssertNil(state.identifier)
        XCTAssertTrue(state.reading, "The obsolete request must not release the new server's lane.")
        newGate.finish("Asia/Tokyo")
        _ = try await current.value
        XCTAssertEqual(state.identifier, "Asia/Tokyo")
    }

    func testPauseKeepsConfirmedDefaultAndResumeCanReadImmediately() async throws {
        let state = ServerTimeZoneState()
        _ = try await state.read { "Asia/Tokyo" }
        XCTAssertNil(state.refreshIfDue { XCTFail("Polling has a 15-second budget"); return "UTC" })
        state.pause()
        XCTAssertEqual(state.identifier, "Asia/Tokyo")
        let resumed = try XCTUnwrap(state.refreshIfDue { "Europe/London" })
        _ = try await resumed.value
        XCTAssertEqual(state.identifier, "Europe/London")
    }

    func testTemporaryFailureKeepsConfirmedStateAndLegacySupportHasAnExplicitFallback() async throws {
        let state = ServerTimeZoneState()
        state.acceptSession("America/Sao_Paulo", ticket: state.beginSessionRead())
        do { _ = try await state.read { throw URLError(.timedOut) }; XCTFail("Expected temporary failure") }
        catch { XCTAssertTrue(error is URLError) }
        XCTAssertEqual(state.identifier, "America/Sao_Paulo")
        XCTAssertEqual(state.availability, .supported)
        XCTAssertTrue(state.notice?.contains("last confirmed") == true)
        for status in [404, 405] {
            do { _ = try await state.read { throw FerryAPIError(status: status, code: "", message: "Legacy") }; XCTFail("Expected unsupported route") }
            catch { XCTAssertEqual((error as? FerryAPIError)?.status, status) }
            XCTAssertNil(state.identifier)
            XCTAssertEqual(state.availability, .unavailable)
            XCTAssertTrue(state.notice?.contains("Update the Ferry server") == true)
            XCTAssertEqual(TimeDisplay.effective(server: state.identifier, custom: false, device: "Asia/Tokyo"), TimeDisplay.utc)
            XCTAssertEqual(TimeDisplay.effective(server: state.identifier, custom: true, device: "Asia/Tokyo").identifier, "Asia/Tokyo")
        }
        _ = try await state.read { "UTC" }
        XCTAssertEqual(state.availability, .supported)
        XCTAssertNil(state.notice)
        state.acceptSession(nil, ticket: state.beginSessionRead())
        XCTAssertEqual(state.availability, .unavailable)
    }

    func testConflictDoesNotReplayWriteAndReadWaitsForSubmittedWrite() async throws {
        let state = ServerTimeZoneState(), gate = TimeZoneReadGate()
        state.acceptSession("UTC", ticket: state.beginSessionRead())
        var writes = 0
        do {
            _ = try await state.save("Asia/Tokyo", expected: "UTC") {
                writes += 1
                throw FerryAPIError(status: 409, code: "time_zone_changed", message: "Changed")
            }
            XCTFail("Expected conflict")
        } catch { XCTAssertEqual((error as? FerryAPIError)?.code, "time_zone_changed") }
        XCTAssertEqual(writes, 1)
        XCTAssertEqual(state.identifier, "UTC")
        _ = try await state.read { "Europe/London" }
        XCTAssertEqual(writes, 1, "Reviewing a conflict must not resubmit it.")

        let saving = Task { try await state.save("Asia/Tokyo", expected: "Europe/London") { try await gate.read() } }
        await waitFor { gate.waiting }
        var readStarted = false
        let reviewing = Task { try await state.read { readStarted = true; return "Asia/Tokyo" } }
        await Task.yield()
        XCTAssertFalse(readStarted, "A GET cannot race an in-flight PUT and observe its old value.")
        gate.finish("Asia/Tokyo")
        _ = try await saving.value
        _ = try await reviewing.value
        XCTAssertTrue(readStarted)
        XCTAssertEqual(state.identifier, "Asia/Tokyo")
    }

    func testWireContractIsServerScopedExactCASAndValidatesAcknowledgements() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [TimeZoneURLStub.self]
        let session = URLSession(configuration: config)
        defer { TimeZoneURLStub.handler = nil; session.invalidateAndCancel() }
        let client = FerryClient(session: session)
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080").scoped(String(repeating: "a", count: 32))
        TimeZoneURLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/settings/time-zone")
            XCTAssertNil(request.url?.query)
            XCTAssertEqual(request.httpMethod, "GET")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
            return (200, Data(#"{"time_zone":"UTC"}"#.utf8))
        }
        let read = try await client.timeZone(endpoint: endpoint, token: "fixture")
        XCTAssertEqual(read, "UTC")
        TimeZoneURLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "PUT")
            let body = try JSONSerialization.jsonObject(with: TimeZoneURLStub.body(request)) as! [String: String]
            XCTAssertEqual(body, ["time_zone": "America/Sao_Paulo", "expected_time_zone": "UTC"])
            return (200, Data(#"{"time_zone":"America/Sao_Paulo"}"#.utf8))
        }
        let written = try await client.setTimeZone(endpoint: endpoint, token: "fixture", identifier: "America/Sao_Paulo", expected: "UTC")
        XCTAssertEqual(written, "America/Sao_Paulo")

        TimeZoneURLStub.handler = { _ in (200, Data(#"{"time_zone":"UTC"}"#.utf8)) }
        do {
            _ = try await client.setTimeZone(endpoint: endpoint, token: "fixture", identifier: "Asia/Tokyo", expected: "UTC")
            XCTFail("A different echoed value cannot confirm the write.")
        } catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
        TimeZoneURLStub.handler = { _ in (409, Data(#"{"error":{"code":"time_zone_changed","message":"Changed elsewhere"}}"#.utf8)) }
        do { _ = try await client.setTimeZone(endpoint: endpoint, token: "fixture", identifier: "Asia/Tokyo", expected: "UTC"); XCTFail("Expected CAS conflict") }
        catch { XCTAssertEqual((error as? FerryAPIError)?.code, "time_zone_changed") }
        for invalid in [#"{"time_zone":"EST"}"#, #"{"time_zone":3}"#, #"{}"#] {
            TimeZoneURLStub.handler = { _ in (200, Data(invalid.utf8)) }
            do { _ = try await client.timeZone(endpoint: endpoint, token: "fixture"); XCTFail("Malformed response must not be applied") }
            catch {}
        }
    }

    func testOptionalSessionMetadataCannotBreakAuthenticationAndAbsenceMeansLegacy() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [TimeZoneURLStub.self]
        let session = URLSession(configuration: config)
        defer { TimeZoneURLStub.handler = nil; session.invalidateAndCancel() }
        let client = FerryClient(session: session), endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        let device = #""device":{"id":"ios","name":"iPhone","created_at":"2026-12-12T00:00:00Z"}"#
        for (addition, value) in [(#", "time_zone":"Asia/Tokyo""#, Optional("Asia/Tokyo")),
                                   ("", nil), (#", "time_zone":3"#, Optional(""))] {
            TimeZoneURLStub.handler = { _ in (200, Data("{\(device)\(addition)}".utf8)) }
            let info = try await client.sessionInfo(endpoint: endpoint, token: "fixture")
            XCTAssertEqual(info.device.id, "ios")
            XCTAssertEqual(info.time_zone, value)
        }
    }

    func testModelAppliesSessionAndOptionalReadFailureDoesNotInterruptMessages() async throws {
        let service = TimeZoneService()
        let suite = "TimeDisplayModelTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        let model = AppModel(client: service, credentials: TimeZoneCredentials(), defaults: defaults)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(model.serverTimeZone.identifier, "Asia/Tokyo")
        await waitFor { service.reads > 0 }
        service.failure = URLError(.notConnectedToInternet)
        do { _ = try await model.readTimeZone(); XCTFail("Expected unavailable settings read") }
        catch {}
        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(model.serverTimeZone.identifier, "Asia/Tokyo")
        service.failure = nil; service.value = "Europe/London"
        model.serverAddress = "http://127.0.0.1:8081"
        await model.connect()
        XCTAssertEqual(model.serverTimeZone.identifier, "Europe/London")
        model.disconnect()
        XCTAssertNil(model.serverTimeZone.identifier)
        XCTAssertEqual(model.serverTimeZone.availability, .unknown)
    }

    private func waitFor(_ predicate: () -> Bool, file: StaticString = #filePath, line: UInt = #line) async {
        for _ in 0..<200 {
            if predicate() { return }
            try? await Task.sleep(for: .milliseconds(5))
        }
        XCTFail("Timed out waiting for the controlled request", file: file, line: line)
    }
}

@MainActor private final class TimeZoneReadGate {
    private var continuation: CheckedContinuation<String, Error>?
    var waiting: Bool { continuation != nil }
    func read() async throws -> String {
        try await withCheckedThrowingContinuation { continuation = $0 }
    }
    func finish(_ value: String) {
        let pending = continuation
        continuation = nil
        pending?.resume(returning: value)
    }
}

@MainActor private final class TimeZoneService: FerryServicing {
    let device = Device(id: String(repeating: "a", count: 32), name: "Phone", createdAt: "2026-12-12T00:00:00Z")
    var value = "Asia/Tokyo"
    var failure: Error?
    var reads = 0
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "fixture") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.time_zone = value
        return info
    }
    func timeZone(endpoint: ServerEndpoint, token: String) async throws -> String {
        reads += 1
        if let failure { throw failure }
        return value
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage { MessagesPage(messages: [], nextCursor: after) }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data { throw FerryClient.ClientError.invalidResponse }
}

@MainActor private final class TimeZoneCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}

private final class TimeZoneURLStub: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: ((URLRequest) throws -> (Int, Data))?
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        do {
            guard let handler = Self.handler else { throw URLError(.badServerResponse) }
            let (status, data) = try handler(request)
            let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: ["Content-Type": "application/json"])!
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
