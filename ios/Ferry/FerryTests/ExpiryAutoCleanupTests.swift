import XCTest
@testable import Ferry

private enum Expiry {
    static let work = String(repeating: "b", count: 32)
    static let revision = String(repeating: "e", count: 32)
    static let fileReply = #"{"id":"f1","sequence":2,"kind":"file","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z","file":{"name":"a.txt","media_type":"text/plain","size":3,"download_url":"/api/v1/files/f1"}}"#

    static func id(_ n: Int) -> String { String(format: "%032x", n) }

    static func ok(_ request: URLRequest, _ status: Int = 200, _ body: String) -> (HTTPURLResponse, Data) {
        (HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!, Data(body.utf8))
    }

    static func body(_ request: URLRequest) throws -> [String: Any] {
        let json: Any
        if let data = request.httpBody { json = try JSONSerialization.jsonObject(with: data) }
        else {
            let stream = try XCTUnwrap(request.httpBodyStream); stream.open(); defer { stream.close() }
            json = try JSONSerialization.jsonObject(with: stream)
        }
        return try XCTUnwrap(json as? [String: Any])
    }

    static func instant(_ raw: String) throws -> Date { try XCTUnwrap(ISO8601DateFormatter().date(from: raw)) }

    /// A stored row; `expiresIn` adds the `expires_at` a current server reports.
    static func message(_ n: Int, file: SelectedFile? = nil, text: String = "hi", expiresIn: Int? = nil) throws -> MessagePayload {
        var row: [String: Any] = ["id": id(n), "sequence": n, "sender_name": "Test iPhone", "created_at": "2026-11-28T10:00:00Z",
                                  "is_current_device": true]
        if let expiresIn {
            let due = try instant("2026-11-28T10:00:00Z").addingTimeInterval(TimeInterval(expiresIn))
            row["expires_at"] = ISO8601DateFormatter().string(from: due)
        }
        if let file {
            row["kind"] = "file"
            row["file"] = ["name": file.name, "media_type": file.mediaType, "size": file.size, "download_url": "/api/v1/files/\(id(n))"]
        } else {
            row["kind"] = "text"; row["text"] = text
        }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }
}

private struct Upload: Equatable { let name: String; let expiresIn: Int?; let batch: String? }
private struct RetentionRead: Equatable { let id: String; let seconds: Int? }
private struct RetentionWrite: Equatable { let id: String; let seconds: Int?; let expected: Int? }

extension FerryTests {
    // MARK: Durations

    func testDurationLabelsCompactFormsAndRemainingTimeFollowTheSharedList() throws {
        XCTAssertEqual(MessageExpiry.label(nil), "Don't expire")
        XCTAssertEqual(MessageExpiry.label(nil, off: "Off"), "Off")
        XCTAssertEqual(MessageExpiry.presets.map { MessageExpiry.label($0) }, ["5 minutes", "1 hour", "1 day", "1 week"])
        XCTAssertEqual(MessageExpiry.label(60), "1 minute")
        XCTAssertEqual(MessageExpiry.label(5_400), "90 minutes")
        XCTAssertEqual(MessageExpiry.label(7_200), "2 hours")
        XCTAssertEqual(MessageExpiry.label(259_200), "3 days")
        XCTAssertEqual(MessageExpiry.label(1_209_600), "2 weeks")
        XCTAssertEqual(MessageExpiry.label(31_536_000), "365 days")
        XCTAssertEqual(MessageExpiry.label(150), "2 minutes", "A server value off the minute grid shows whole minutes")

        XCTAssertEqual(MessageExpiry.presets.map { MessageExpiry.compact($0) }, ["5m", "1h", "1d", "1w"])
        XCTAssertEqual(MessageExpiry.compact(59 * 60), "59m", "Minutes below an hour")
        XCTAssertEqual(MessageExpiry.compact(7_200), "2h", "Hours below a day")
        XCTAssertEqual(MessageExpiry.compact(5_400), "90m", "A setting is never shown as a different duration")
        XCTAssertEqual(MessageExpiry.compact(36 * 3_600), "36h")
        XCTAssertEqual(MessageExpiry.compact(259_200), "3d")
        XCTAssertEqual(MessageExpiry.compact(1_209_600), "2w", "Whole weeks only when the days divide by 7")
        XCTAssertEqual(MessageExpiry.compact(9 * 86_400), "9d")
        XCTAssertEqual(MessageExpiry.compact(31_536_000), "365d")

        let now = try Expiry.instant("2026-11-28T10:00:00Z")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(59), now: now), "<1m")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(-30), now: now), "<1m", "Due rows stay until the recall")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(60), now: now), "1m")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(3_599), now: now), "59m")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(3_600), now: now), "1h")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(5_400), now: now), "1h", "Time left rounds down")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(86_399), now: now), "23h")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(3 * 86_400 + 5), now: now), "3d")
        XCTAssertEqual(MessageExpiry.remaining(until: now.addingTimeInterval(14 * 86_400), now: now), "14d", "Time left is never in weeks")
    }

    func testCustomDurationStaysWithinOneMinuteAndThreeHundredSixtyFiveDays() {
        XCTAssertEqual(MessageExpiry.rangeMessage, "Choose between 1 minute and 365 days.")
        XCTAssertEqual(MessageExpiry.Unit.allCases.map(\.title), ["Minutes", "Hours", "Days"])
        XCTAssertEqual(MessageExpiry.custom("1", .minutes), 60)
        XCTAssertEqual(MessageExpiry.custom(" 2 ", .hours), 7_200)
        XCTAssertEqual(MessageExpiry.custom("365", .days), 31_536_000)
        XCTAssertEqual(MessageExpiry.custom("8760", .hours), 31_536_000)
        XCTAssertEqual(MessageExpiry.custom("525600", .minutes), 31_536_000)
        for (amount, unit) in [("0", MessageExpiry.Unit.minutes), ("366", .days), ("8761", .hours), ("525601", .minutes),
                               ("-1", .days), ("+5", .minutes), ("", .hours), ("1.5", .hours), ("abc", .days), ("٣", .days),
                               ("0000000001", .minutes), ("9223372036854775807", .days)] {
            XCTAssertNil(MessageExpiry.custom(amount, unit), "\(amount) \(unit)")
        }
        func split(_ seconds: Int?) -> String {
            let parts = MessageExpiry.split(seconds)
            return "\(parts.amount) \(parts.unit.title)"
        }
        XCTAssertEqual(split(nil), " Minutes", "Custom… from Don't expire starts empty")
        XCTAssertEqual(split(7_200), "2 Hours")
        XCTAssertEqual(split(604_800), "7 Days")
        XCTAssertEqual(split(5_400), "90 Minutes")

        XCTAssertNil(MessageExpiry.stored(0), "The initial default is Don't expire")
        XCTAssertNil(MessageExpiry.stored(59))
        XCTAssertEqual(MessageExpiry.stored(60), 60)
        XCTAssertNil(MessageExpiry.stored(31_536_001))
        XCTAssertTrue(MessageExpiry.isCustom(5_400))
        XCTAssertFalse(MessageExpiry.isCustom(3_600))
        XCTAssertFalse(MessageExpiry.isCustom(nil))
    }

    func testExpiryTickerRunsOnlyWhileABadgeIsShown() {
        let ticker = ExpiryTicker()
        XCTAssertFalse(ticker.running)
        ticker.attach(); ticker.attach()
        XCTAssertTrue(ticker.running)
        ticker.detach()
        XCTAssertTrue(ticker.running, "Another badge is still on screen")
        ticker.detach()
        XCTAssertFalse(ticker.running)
        ticker.detach()
        XCTAssertFalse(ticker.running, "An unbalanced disappearance is harmless")
        ticker.attach()
        XCTAssertTrue(ticker.running)
        ticker.detach()
    }

    // MARK: Parsing

    func testMessagesParseExpiresAtOnlyWhenPresentAndValid() throws {
        func payload(_ extra: String) throws -> MessagePayload {
            try JSONDecoder().decode(MessagePayload.self, from: Data(#"{"id":"m1","sequence":1,"kind":"text","text":"hi","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z"\#(extra)}"#.utf8))
        }
        let due = try Expiry.instant("2026-11-28T11:00:00Z")
        XCTAssertEqual(try payload(#","expires_at":"2026-11-28T11:00:00Z""#).expiresAt, due)
        XCTAssertEqual(try payload(#","expires_at":"2026-11-28T11:00:00.250Z""#).expiresAt, due)
        XCTAssertNil(try payload("").expiresAt)
        XCTAssertNil(try payload(#","expires_at":null"#).expiresAt)
        XCTAssertNil(try payload(#","expires_at":"soon""#).expiresAt, "A malformed time shows no timer and never fails the row")
        XCTAssertNil(try payload(#","expires_at":7"#).expiresAt)

        // Edit stream rows and live rows decode through the same payload.
        let page = try JSONDecoder().decode(MessagesPage.self, from: Data("""
        {"messages":[{"id":"m2","sequence":2,"kind":"text","text":"b","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z","expires_at":"2026-11-28T11:00:00Z"}],
         "next_cursor":2,"retracted_ids":[],"next_retraction_cursor":0,"favorite_changes":[],"next_favorite_cursor":0,"next_edit_cursor":3,
         "edited_messages":[{"id":"m1","sequence":1,"kind":"text","text":"a2","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z","edit_sequence":3,"expires_at":"2026-11-28T11:00:00Z"}]}
        """.utf8))
        XCTAssertEqual(page.messages.first?.expiresAt, due)
        XCTAssertEqual(page.edits.first?.expiresAt, due)
    }

    func testCatalogAndDetailCarryRetentionOnlyWhenSetAndInRange() throws {
        func catalog(_ entry: String) throws -> [TimelineInfo] {
            try TimelineJSON.catalog(Data(#"{"timelines":[{"id":"default","name":"Default"\#(entry)},{"id":"\#(Expiry.work)","name":"Work"}]}"#.utf8))
        }
        XCTAssertEqual(try catalog(#","retention_seconds":86400"#).map(\.retentionSeconds), [86400, nil])
        XCTAssertEqual(try catalog("").map(\.retentionSeconds), [nil, nil])
        for bad in ["0", "59", "31536001", #""1d""#, "1.5"] {
            XCTAssertThrowsError(try catalog(#","retention_seconds":\#(bad)"#), bad)
        }
        XCTAssertNil(try catalog(#","retention_seconds":null"#).first?.retentionSeconds, "null is the same as absent")
        let detail = try TimelineJSON.detail(Data(#"{"id":"\#(Expiry.work)","name":"Work","revision":"\#(Expiry.revision)","message_count":3,"retention_seconds":3600}"#.utf8),
                                             expected: Expiry.work)
        XCTAssertEqual(detail.info.retentionSeconds, 3_600)
    }

    // MARK: Wire

    func testTextSendCarriesExpiresInOnlyWhenSet() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let server = try ServerEndpoint("http://127.0.0.1:8080")
        let work = try server.scoped(Expiry.work)
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.path, "/api/v1/timelines/\(Expiry.work)/messages/text")
            let body = try Expiry.body(request)
            XCTAssertEqual(body.keys.sorted(), ["expires_in", "text"])
            XCTAssertEqual(body["text"] as? String, "hi")
            XCTAssertEqual(body["expires_in"] as? Int, 3_600)
            return Expiry.ok(request, 201, #"{"id":"m1","sequence":1,"kind":"text","text":"hi","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z","expires_at":"2026-11-28T11:00:00Z"}"#)
        }
        defer { URLStub.handler = nil }
        let sent = try await client.sendText(endpoint: work, token: "device", text: "hi", expiresIn: 3_600)
        XCTAssertEqual(sent.expiresAt, try Expiry.instant("2026-11-28T11:00:00Z"))

        URLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/messages/text")
            XCTAssertEqual(try Expiry.body(request).keys.sorted(), ["text"], "Don't expire sends no field")
            return Expiry.ok(request, 201, #"{"id":"m2","sequence":2,"kind":"text","text":"hi","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z"}"#)
        }
        let plain = try await client.sendText(endpoint: server, token: "device", text: "hi", expiresIn: nil)
        XCTAssertNil(plain.expiresAt)

        URLStub.handler = { request in
            XCTFail("An out-of-range expiry reached the network")
            return Expiry.ok(request, 500, "")
        }
        for bad in [0, 59, 31_536_001] {
            do {
                _ = try await client.sendText(endpoint: server, token: "device", text: "hi", expiresIn: bad)
                XCTFail("\(bad) was sent")
            } catch { XCTAssertEqual(error.localizedDescription, MessageExpiry.rangeMessage) }
        }
    }

    func testFileSendCarriesTheExpiryHeaderOnlyWhenSet() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let server = try ServerEndpoint("http://127.0.0.1:8080")
        var file = SelectedFile(pasted: Data("abc".utf8), name: "a.txt", mediaType: "text/plain")
        file.expiresIn = 300
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/messages/file")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Ferry-Expires-In"), "300")
            return Expiry.ok(request, 201, Expiry.fileReply)
        }
        defer { URLStub.handler = nil }
        _ = try await client.sendFile(endpoint: server, token: "device", file: file)

        file.expiresIn = nil
        URLStub.handler = { request in
            XCTAssertNil(request.value(forHTTPHeaderField: "X-Ferry-Expires-In"))
            return Expiry.ok(request, 201, Expiry.fileReply)
        }
        _ = try await client.sendFile(endpoint: server, token: "device", file: file)

        file.expiresIn = 31_536_001
        URLStub.handler = { request in
            XCTFail("An out-of-range expiry reached the network")
            return Expiry.ok(request, 500, "")
        }
        do { _ = try await client.sendFile(endpoint: server, token: "device", file: file); XCTFail("Sent") }
        catch { XCTAssertEqual(error.localizedDescription, MessageExpiry.rangeMessage) }
    }

    func testRetentionRoutesAreServerWideWithExactBodies() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let work = try ServerEndpoint("http://127.0.0.1:8080").scoped(Expiry.work)
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/timelines/\(Expiry.work)/retention", "Server-wide; the scope never prefixes it")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer device")
            switch (request.httpMethod ?? "", request.url?.query ?? "") {
            case ("GET", ""): return Expiry.ok(request, 200, #"{"retention_seconds":0}"#)
            case ("GET", "seconds=3600"): return Expiry.ok(request, 200, #"{"retention_seconds":86400,"affected":4}"#)
            case ("PUT", ""):
                let body = try Expiry.body(request)
                XCTAssertEqual(body.keys.sorted(), ["expected_seconds", "seconds"])
                XCTAssertEqual(body["seconds"] as? Int, 3_600)
                XCTAssertEqual(body["expected_seconds"] as? Int, 86_400)
                return Expiry.ok(request, 200, #"{"retention_seconds":3600}"#)
            default:
                XCTFail("Unexpected \(request.httpMethod ?? "") \(request.url?.absoluteString ?? "")")
                throw URLError(.badURL)
            }
        }
        defer { URLStub.handler = nil }
        let read = try await client.retention(endpoint: work, token: "device", id: Expiry.work, seconds: nil)
        XCTAssertEqual(read, RetentionPreview(current: nil, affected: nil))
        let preview = try await client.retention(endpoint: work, token: "device", id: Expiry.work, seconds: 3_600)
        XCTAssertEqual(preview, RetentionPreview(current: 86_400, affected: 4))
        let saved = try await client.setRetention(endpoint: work, token: "device", id: Expiry.work, seconds: 3_600, expected: 86_400)
        XCTAssertEqual(saved, 3_600)

        URLStub.handler = { request in
            Expiry.ok(request, 409, #"{"error":{"code":"timeline_changed","message":"The timeline changed."}}"#)
        }
        do { _ = try await client.setRetention(endpoint: work, token: "device", id: Expiry.work, seconds: nil, expected: 3_600); XCTFail("409") }
        catch {
            XCTAssertEqual((error as? FerryAPIError)?.status, 409)
            XCTAssertEqual((error as? FerryAPIError)?.code, "timeline_changed")
        }

        // Off is 0 both ways, and only the two fields are sent.
        let off = try XCTUnwrap(JSONSerialization.jsonObject(with: RetentionJSON.body(seconds: nil, expected: 3_600)) as? [String: Int])
        XCTAssertEqual(off, ["seconds": 0, "expected_seconds": 3_600])
        XCTAssertThrowsError(try RetentionJSON.body(seconds: 59, expected: nil))
        // Malformed replies are invalid: a preview must count, values must be in range, and a write must store what was sent.
        XCTAssertThrowsError(try RetentionJSON.preview(Data(#"{"retention_seconds":0}"#.utf8), asked: 3_600))
        XCTAssertThrowsError(try RetentionJSON.preview(Data(#"{"retention_seconds":0,"affected":-1}"#.utf8), asked: 3_600))
        XCTAssertThrowsError(try RetentionJSON.preview(Data(#"{"retention_seconds":59}"#.utf8), asked: nil))
        XCTAssertThrowsError(try RetentionJSON.saved(Data(#"{"retention_seconds":86400}"#.utf8), sent: 3_600))
        XCTAssertNil(try RetentionJSON.saved(Data(#"{"retention_seconds":0}"#.utf8), sent: nil))
        URLStub.handler = { request in XCTFail("Not a timeline ID"); return Expiry.ok(request, 500, "") }
        do { _ = try await client.retention(endpoint: work, token: "device", id: "../x", seconds: nil); XCTFail("Sent") }
        catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
    }

    // MARK: Composer choice

    func testExpiryChoiceResetsAfterSuccessStaysAfterFailureAndResetsOnSwitch() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        XCTAssertNil(model.expiryChoice, "The initial default is Don't expire")

        model.chooseExpiry(3_600)
        model.draft = "hello"
        await model.send()
        XCTAssertEqual(service.textExpiries, [3_600])
        XCTAssertNil(model.sendError)
        XCTAssertNil(model.expiryChoice, "A successful send returns to the default")

        model.setExpiryDefault(300)
        XCTAssertEqual(model.expiryDefault, 300)
        XCTAssertEqual(model.expiryChoice, 300, "A choice still at the old default follows the new one")
        model.chooseExpiry(86_400)
        model.setExpiryDefault(604_800)
        XCTAssertEqual(model.expiryChoice, 86_400, "An explicit pick waits for the next reset")
        model.chooseExpiry(59)
        model.chooseExpiry(31_536_001)
        XCTAssertEqual(model.expiryChoice, 86_400, "Out of range is ignored")

        service.failText = true
        model.draft = "again"
        await model.send()
        XCTAssertEqual(service.textExpiries, [3_600, 86_400])
        XCTAssertEqual(model.sendError, "Send refused")
        XCTAssertEqual(model.expiryChoice, 86_400, "A failed send keeps the choice")
        XCTAssertEqual(model.draft, "again")

        await waitUntil { model.timelines.count == 2 }
        model.draft = ""
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Expiry.work }))
        XCTAssertEqual(model.timeline.id, Expiry.work)
        XCTAssertEqual(model.expiryChoice, 604_800, "A timeline switch resets to the default")

        model.chooseExpiry(300)
        model.disconnect()
        XCTAssertEqual(model.expiryChoice, 604_800, "Leaving the server resets to the default")

        // The default is per installation and read at start.
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(86_400, forKey: LocalPreferences.expiryDefaultKey)
        XCTAssertEqual(AppModel(client: ExpiryService(), credentials: MemoryCredentials(), defaults: defaults).expiryChoice, 86_400)
        defaults.set(42, forKey: LocalPreferences.expiryDefaultKey)
        XCTAssertNil(AppModel(client: ExpiryService(), credentials: MemoryCredentials(), defaults: defaults).expiryChoice)
    }

    func testOneQueuedSendGivesEveryFileTheSameExpiryAndRetryKeepsIt() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.chooseExpiry(3_600)
        model.queueTextFile("one")
        model.queueTextFile("two")
        XCTAssertEqual(model.files.count, 2)
        service.failFileNamed = model.files[1].name

        await model.send()
        XCTAssertEqual(service.uploads.map(\.expiresIn), [3_600, 3_600])
        let batch = try XCTUnwrap(service.uploads.first?.batch)
        XCTAssertEqual(service.uploads.map(\.batch), [batch, batch])
        XCTAssertEqual(model.files.count, 1)
        XCTAssertEqual(model.files.first?.expiresIn, 3_600, "The remaining file already carries its send's expiry")
        XCTAssertEqual(model.expiryChoice, 3_600, "A partly failed queue keeps the choice")
        model.chooseExpiry(300)
        XCTAssertEqual(model.expiryChoice, 300, "A new choice applies to files claimed by a later send")

        await model.send()
        XCTAssertEqual(service.uploads.count, 3)
        XCTAssertEqual(service.uploads.last, Upload(name: service.uploads[1].name, expiresIn: 3_600, batch: batch),
                       "The retried suffix keeps its batch and its expiry")
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertNil(model.expiryChoice, "The whole queue was acknowledged: back to the default")

        // Don't expire leaves the header out for every file.
        model.queueTextFile("three")
        await model.send()
        XCTAssertEqual(service.uploads.count, 4)
        XCTAssertNil(service.uploads[3].expiresIn)
    }

    func testAServerThatIgnoresTheExpirySaysSoAndKeepsTheChoice() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        service.ignoresExpiry = true
        model.chooseExpiry(3_600)
        model.draft = "hello"
        await model.send()
        XCTAssertEqual(service.textExpiries, [3_600], "Never resent")
        XCTAssertEqual(model.sendError, MessageExpiry.ignored)
        XCTAssertEqual(model.draft, "", "The message itself was stored")
        XCTAssertEqual(model.expiryChoice, 3_600)

        model.queueTextFile("one")
        model.queueTextFile("two")
        await model.send()
        XCTAssertEqual(service.uploads.count, 1, "The queue stops after the first file stored without expiry")
        XCTAssertEqual(model.files.count, 1)
        XCTAssertEqual(model.sendError, MessageExpiry.ignored)
        XCTAssertEqual(model.expiryChoice, 3_600)
    }

    // MARK: Auto-cleanup

    func testAutoCleanupPreviewsAndConfirmsTurningOnOrShorteningButNotLengtheningOrOff() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.timelines.count == 2 }
        XCTAssertTrue(model.canConfigureAutoCleanup)
        XCTAssertNil(model.retentionSeconds)
        XCTAssertEqual(AutoCleanupReview.menuTitle(model.retentionSeconds), "Auto-cleanup")

        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        XCTAssertEqual(model.autoCleanup?.intro,
                       "Automatically delete messages in “Default” after they reach this age. Applies to all devices.")
        XCTAssertNil(model.autoCleanup?.choice, "Off is checked")

        // Turning it on: preview, then the destructive confirmation; nothing is written before it.
        model.chooseAutoCleanup(86_400)
        service.affected = 3
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup?.affected != nil }
        XCTAssertEqual(service.reads, [RetentionRead(id: "default", seconds: nil), RetentionRead(id: "default", seconds: 86_400)])
        XCTAssertTrue(service.writes.isEmpty)
        XCTAssertEqual(model.autoCleanup?.affected, 3)
        XCTAssertEqual(model.autoCleanup?.confirmTitle, "Turn on auto-cleanup")
        XCTAssertEqual(AutoCleanupReview.confirmation(name: "Default", seconds: 86_400, affected: 3),
                       "Messages in “Default” older than 1 day will be deleted from all devices, including favorites and tagged messages. 3 messages are already older and will be deleted within a few seconds.")
        model.chooseAutoCleanup(300)
        XCTAssertEqual(model.autoCleanup?.choice, 86_400, "The reviewed value cannot change under the confirmation")

        let catalogReads = service.catalogReads
        model.confirmAutoCleanup()
        await waitUntil { model.autoCleanup == nil }
        XCTAssertEqual(service.writes, [RetentionWrite(id: "default", seconds: 86_400, expected: nil)])
        XCTAssertEqual(model.retentionSeconds, 86_400)
        XCTAssertEqual(AutoCleanupReview.menuTitle(model.retentionSeconds), "Auto-cleanup: 1d")
        XCTAssertEqual(AutoCleanupReview.subtitle(model.timeline.name, model.retentionSeconds), "Default · Auto-cleanup 1d")
        await waitUntil { service.catalogReads > catalogReads }
        XCTAssertGreaterThan(service.catalogReads, catalogReads, "Saving refreshes the catalog")

        // Lengthening is written directly against the value shown.
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        XCTAssertEqual(model.autoCleanup?.current, 86_400)
        XCTAssertEqual(model.autoCleanup?.choice, 86_400)
        let reads = service.reads.count
        model.chooseAutoCleanup(604_800)
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup == nil }
        XCTAssertEqual(service.reads.count, reads, "No preview")
        XCTAssertEqual(service.writes.last, RetentionWrite(id: "default", seconds: 604_800, expected: 86_400))

        // Shortening is previewed; Cancel changes nothing.
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        model.chooseAutoCleanup(3_600)
        service.affected = 0
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup?.affected != nil }
        XCTAssertEqual(model.autoCleanup?.confirmTitle, "Change auto-cleanup")
        XCTAssertTrue(AutoCleanupReview.confirmation(name: "Default", seconds: 3_600, affected: 0).hasSuffix(" No messages are older yet."))
        XCTAssertTrue(AutoCleanupReview.confirmation(name: "Default", seconds: 3_600, affected: 1)
            .hasSuffix(" 1 message is already older and will be deleted within a few seconds."))
        model.reviewAutoCleanupChoices()
        XCTAssertNotNil(model.autoCleanup, "Cancel on the confirmation returns to the choices")
        XCTAssertNil(model.autoCleanup?.affected)
        XCTAssertEqual(model.autoCleanup?.choice, 3_600)
        XCTAssertEqual(service.writes.count, 2)
        model.closeAutoCleanup()
        XCTAssertNil(model.autoCleanup)
        XCTAssertEqual(service.writes.count, 2)
        XCTAssertEqual(model.retentionSeconds, 604_800)

        // Off is written directly; an unchanged value closes without a request.
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        model.chooseAutoCleanup(nil)
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup == nil }
        XCTAssertEqual(service.writes.last, RetentionWrite(id: "default", seconds: nil, expected: 604_800))
        XCTAssertNil(model.retentionSeconds)
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        model.saveAutoCleanup()
        XCTAssertNil(model.autoCleanup)
        XCTAssertEqual(service.writes.count, 3)
    }

    func testAutoCleanupConflictIsReportedAndReloadedNeverRetried() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        service.stored["default"] = 86_400
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.timelines.count == 2 }
        XCTAssertEqual(model.retentionSeconds, 86_400)

        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        service.stored["default"] = 3_600 // Another device shortened it meanwhile.
        model.chooseAutoCleanup(604_800)
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true && model.autoCleanup?.working == nil && model.autoCleanup?.current == 3_600 }
        XCTAssertEqual(service.writes, [RetentionWrite(id: "default", seconds: 604_800, expected: 86_400)], "Never retried")
        XCTAssertEqual(model.autoCleanup?.error, "Auto-cleanup was changed on another device. Review the current setting.")
        XCTAssertEqual(model.autoCleanup?.choice, 3_600, "The reloaded value is checked")
        XCTAssertEqual(model.retentionSeconds, 3_600, "The header follows the reloaded value")

        // A preview that sees another change confirms nothing.
        service.stored["default"] = 7_200
        model.chooseAutoCleanup(300)
        model.saveAutoCleanup()
        await waitUntil { model.autoCleanup?.current == 7_200 }
        XCTAssertNil(model.autoCleanup?.affected)
        XCTAssertEqual(model.autoCleanup?.error, AutoCleanupReview.changed)
        XCTAssertEqual(service.writes.count, 1)

        // An unconfirmed write is reported and never retried; the dialog stays bound to the value it showed.
        service.writeError = URLError(.timedOut)
        let reads = service.reads.count
        model.chooseAutoCleanup(604_800)
        model.saveAutoCleanup()
        await waitUntil { service.writes.count == 2 && model.autoCleanup?.working == nil }
        XCTAssertTrue(model.autoCleanup?.error?.hasPrefix("Not confirmed: ") == true)
        XCTAssertTrue(model.autoCleanup?.error?.hasSuffix(" Review the current setting before trying again.") == true)
        XCTAssertEqual(model.autoCleanup?.loaded, true)
        XCTAssertEqual(model.autoCleanup?.current, 7_200)
        XCTAssertEqual(service.reads.count, reads)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(service.writes.count, 2, "Never retried")

        // A server without the retention routes says so.
        model.closeAutoCleanup()
        service.readError = FerryAPIError(status: 404, code: "not_found", message: "Not found")
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.error != nil }
        XCTAssertEqual(model.autoCleanup?.error, AutoCleanupReview.unavailable)
        XCTAssertEqual(model.autoCleanup?.loaded, false)
        model.saveAutoCleanup()
        XCTAssertEqual(service.writes.count, 2, "Nothing to save before a value was read")
    }

    func testAutoCleanupRepliesAfterATimelineOrSessionChangeAreDropped() async throws {
        let service = ExpiryService(), model = makeModel(client: service)
        service.stored["default"] = 3_600
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.timelines.count == 2 }

        // A read still in flight when the timeline changes.
        service.holdNextRead = true
        model.openAutoCleanup()
        await waitUntil { service.holding }
        service.stored["default"] = 60
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Expiry.work }))
        XCTAssertEqual(model.timeline.id, Expiry.work)
        XCTAssertNil(model.autoCleanup, "A switch closes the dialog")
        service.release()
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertNil(model.autoCleanup, "A late reply never reopens or fills a dialog")
        XCTAssertEqual(model.timelines.first { $0.isDefault }?.retentionSeconds, 3_600, "Nor rewrites the catalog")

        // A write in flight blocks a switch, and a session change drops its reply.
        service.stored[Expiry.work] = 3_600
        model.openAutoCleanup()
        await waitUntil { model.autoCleanup?.loaded == true }
        XCTAssertEqual(model.autoCleanup?.timelineID, Expiry.work)
        service.holdNextWrite = true
        model.chooseAutoCleanup(86_400)
        model.saveAutoCleanup()
        await waitUntil { service.holding }
        XCTAssertTrue(model.timelineBusy)
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.isDefault }))
        XCTAssertEqual(model.timelineError, AppModel.switchBusy)
        XCTAssertEqual(model.timeline.id, Expiry.work)
        model.closeAutoCleanup()
        XCTAssertNotNil(model.autoCleanup, "A sent write reports its outcome before the dialog closes")
        model.disconnect()
        XCTAssertNil(model.autoCleanup)
        service.release()
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertNil(model.autoCleanup)
        XCTAssertTrue(model.timelines.isEmpty)
        XCTAssertEqual(model.phase, .setup)
    }
}

@MainActor
private final class ExpiryService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    var catalog = [TimelineInfo.defaultTimeline, TimelineInfo(id: Expiry.work, name: "Work")]
    private(set) var catalogReads = 0
    private var sequence = 0
    // Sends
    private(set) var textExpiries: [Int?] = []
    private(set) var uploads: [Upload] = []
    var failText = false
    var failFileNamed: String?
    /// A server that predates expiring messages: accepted, stored without expiry.
    var ignoresExpiry = false
    // Retention: the server's stored value per timeline.
    var stored: [String: Int] = [:]
    var affected: Int64 = 0
    var writeError: Error?
    var readError: Error?
    private(set) var reads: [RetentionRead] = []
    private(set) var writes: [RetentionWrite] = []
    var holdNextRead = false
    var holdNextWrite = false
    private(set) var holding = false
    private var held: CheckedContinuation<Void, Never>?

    func release() { holding = false; held?.resume(); held = nil }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text, expiresIn: nil)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload {
        textExpiries.append(expiresIn)
        if failText { throw FerryClient.ClientError.rejected("Send refused") }
        sequence += 1
        return try Expiry.message(sequence, text: text, expiresIn: ignoresExpiry ? nil : expiresIn)
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        uploads.append(Upload(name: file.name, expiresIn: file.expiresIn, batch: file.batchID))
        if file.name == failFileNamed {
            failFileNamed = nil
            throw FerryClient.ClientError.rejected("Upload refused")
        }
        sequence += 1
        return try Expiry.message(sequence, file: file, expiresIn: ignoresExpiry ? nil : file.expiresIn)
    }
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        catalogReads += 1
        return catalog.map { TimelineInfo(id: $0.id, name: $0.name, protected: $0.protected, retentionSeconds: stored[$0.id]) }
    }
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview {
        reads.append(RetentionRead(id: id, seconds: seconds))
        if holdNextRead { holdNextRead = false; holding = true; await withCheckedContinuation { held = $0 } }
        if let readError { self.readError = nil; throw readError }
        return RetentionPreview(current: stored[id], affected: seconds == nil ? nil : affected)
    }
    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int? {
        writes.append(RetentionWrite(id: id, seconds: seconds, expected: expected))
        if holdNextWrite { holdNextWrite = false; holding = true; await withCheckedContinuation { held = $0 } }
        if let writeError { self.writeError = nil; throw writeError }
        guard stored[id] == expected else { throw FerryAPIError(status: 409, code: "timeline_changed", message: "The timeline changed.") }
        stored[id] = seconds
        return seconds
    }
}
