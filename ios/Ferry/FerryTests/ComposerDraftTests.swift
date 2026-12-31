import XCTest
@testable import Ferry

@MainActor final class ComposerDraftTests: XCTestCase {
    func testDiskRoundTripScopesTextToServerDeviceAndTimelineAndRetiresOnlyOneProfile() throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let normal = fixture.scope(), named = fixture.scope(timeline: DraftFixture.work.id)
        let agent = fixture.scope(timeline: DraftFixture.agent.id)
        let otherServer = fixture.scope(origin: "http://127.0.0.1:9090")
        let otherDevice = fixture.scope(device: String(repeating: "f", count: 32))
        let values = [normal: "  a draft\nwith emoji 🚢  ", named: "Work", agent: "/status", otherServer: "Other server", otherDevice: "Other device"]
        for (scope, text) in values { try fixture.store.save(text, for: scope) }
        let reopened = ComposerDraftStore(directory: fixture.directory)
        for (scope, text) in values { XCTAssertEqual(try reopened.load(scope), text) }
        try reopened.save("", for: named)
        XCTAssertEqual(try fixture.store.load(named), "")
        XCTAssertEqual(try fixture.store.load(normal), values[normal])
        try reopened.retire(normal)
        XCTAssertEqual(try fixture.store.load(normal), "")
        XCTAssertEqual(try fixture.store.load(agent), "")
        XCTAssertEqual(try fixture.store.load(otherServer), "Other server")
        XCTAssertEqual(try fixture.store.load(otherDevice), "Other device")
    }

    func testUTF8LimitRejectsWithoutTruncatingOrReplacingTheLastSavedDraft() throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let scope = fixture.scope()
        let exact = String(repeating: "🚢", count: ComposerDraftStore.maximumBytes / 4)
        try fixture.store.save(exact, for: scope)
        XCTAssertEqual(try fixture.store.load(scope), exact)
        XCTAssertThrowsError(try fixture.store.save(exact + "x", for: scope))
        XCTAssertEqual(try fixture.store.load(scope), exact)
    }

    func testRestartAndTimelineReturnRestoreTextButNeverAttachmentsOrAutomaticSends() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        await loadTimelineCatalog(first)
        first.draft = "Default draft"
        first.requestTimeline(DraftFixture.work)
        XCTAssertNil(first.pendingTimeline, "Text alone does not ask to discard")
        await waitUntil { first.phase == .connected && first.timeline.id == DraftFixture.work.id }
        XCTAssertEqual(first.draft, "")
        first.draft = "Work draft"
        first.requestTimeline(.defaultTimeline)
        await waitUntil { first.phase == .connected && first.timeline.isDefault }
        XCTAssertEqual(first.draft, "Default draft")
        first.requestTimeline(DraftFixture.agent)
        await waitUntil { first.phase == .connected && first.timeline.id == DraftFixture.agent.id }
        first.draft = "/status stays unsent"
        first.requestTimeline(.defaultTimeline)
        await waitUntil { first.phase == .connected && first.timeline.isDefault }
        first.queueTextFile("an attachment is not a durable draft")
        XCTAssertEqual(first.files.count, 1)
        first.setActive(false)
        try fixture.credentials.save(token: "rotated-token", for: DraftFixture.origin)

        let restarted = fixture.model()
        await restarted.start()
        await loadTimelineCatalog(restarted)
        XCTAssertEqual(restarted.draft, "Default draft")
        XCTAssertEqual(try fixture.store.owner(origin: DraftFixture.origin, credential: "rotated-token")?.device, fixture.service.device.id)
        XCTAssertNil(try fixture.store.owner(origin: DraftFixture.origin, credential: "test-token"))
        XCTAssertTrue(restarted.files.isEmpty)
        restarted.requestTimeline(DraftFixture.agent)
        await waitUntil { restarted.phase == .connected && restarted.timeline.id == DraftFixture.agent.id }
        XCTAssertEqual(restarted.draft, "/status stays unsent")
        XCTAssertTrue(fixture.service.sentTexts.isEmpty)
        XCTAssertEqual(fixture.service.interactions, 0)
    }

    func testFailedOrUncertainSendKeepsDiskTextAndConfirmedSendClearsIt() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        first.draft = "Keep this after a timeout"
        fixture.service.sendFailure = URLError(.timedOut)
        await first.send()
        XCTAssertEqual(first.draft, "Keep this after a timeout")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), first.draft)
        first.setActive(false)

        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.draft, "Keep this after a timeout")
        fixture.service.sendFailure = nil
        await restarted.send()
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "")
        restarted.draft = "User clears this"
        restarted.draft = ""
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "")
    }

    func testTypingAwayAndBackDuringSendPreservesTheNewRevisionOnDisk() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let model = fixture.model()
        await model.connect()
        model.draft = "first"
        fixture.service.holdSend = true
        let send = Task { await model.send() }
        await fixture.service.waitForSend()
        model.draft = "temporary"
        model.draft = "first"
        try fixture.service.finishSend()
        await send.value
        XCTAssertEqual(model.draft, "first")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "first")
        model.setActive(false)
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.draft, "first")
    }

    func testLateSendAfterLogoutCannotRewriteEitherRetiredOrNewIdentity() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let model = fixture.model()
        await model.connect()
        let oldScope = fixture.scope()
        model.draft = "Old identity"
        fixture.service.holdSend = true
        let send = Task { await model.send() }
        await fixture.service.waitForSend()
        model.disconnect()
        XCTAssertEqual(try fixture.store.load(oldScope), "")
        fixture.service.device = Device(id: String(repeating: "f", count: 32), name: "New identity", createdAt: DraftFixture.date)
        await model.connect()
        model.draft = "New identity's unsent text"
        try fixture.service.finishSend()
        await send.value
        XCTAssertEqual(model.draft, "New identity's unsent text")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), model.draft)
        XCTAssertEqual(try fixture.store.load(oldScope), "")
    }

    func testFailedServerChangeKeepsDraftAndConfirmedReplacementRetiresOnlyOldProfile() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let model = fixture.model()
        await model.connect()
        let retired = fixture.scope(), oldNamed = fixture.scope(timeline: DraftFixture.work.id)
        let unrelated = fixture.scope(origin: "http://127.0.0.1:9091")
        model.draft = "Keep until replacement is confirmed"
        try fixture.store.save("Other old timeline", for: oldNamed)
        try fixture.store.save("Unrelated server", for: unrelated)
        model.beginServerChange()
        model.newServerAddress = "http://127.0.0.1:9090"
        fixture.service.joinFailure = URLError(.cannotConnectToHost)
        await model.confirmServerChange()
        XCTAssertEqual(model.draft, "Keep until replacement is confirmed")
        XCTAssertEqual(try fixture.store.load(retired), model.draft)
        model.cancelServerChange()
        fixture.service.joinFailure = nil
        model.beginServerChange()
        model.newServerAddress = "http://127.0.0.1:9090"
        await model.confirmServerChange()
        XCTAssertEqual(model.draft, "")
        XCTAssertEqual(try fixture.store.load(retired), "")
        XCTAssertEqual(try fixture.store.load(oldNamed), "")
        XCTAssertEqual(try fixture.store.load(unrelated), "Unrelated server")
    }

    func testLocalLockDefersRestoreUntilUnlockAndRevocationRetiresTheSavedProfile() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        first.draft = "Only after unlocking"
        try await first.localLock.configure(current: "", replacement: "test-password")
        first.lockNow()
        first.setActive(false)
        let reads = fixture.service.sessionReads
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertTrue(restarted.localLock.locked)
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(fixture.service.sessionReads, reads)
        try await restarted.localLock.unlock("test-password")
        await restarted.resumeAfterUnlock()
        XCTAssertEqual(restarted.draft, "Only after unlocking")
        fixture.service.revoked = true
        await restarted.resumeAfterUnlock()
        XCTAssertEqual(restarted.phase, .setup)
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "")
    }

    func testPersistenceFailureIsVisibleBlocksLeavingAndCanRetryWithoutLosingText() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try Data("occupy the draft directory".utf8).write(to: URL(fileURLWithPath: fixture.directory.path, isDirectory: false))
        let model = fixture.model()
        await model.connect()
        await loadTimelineCatalog(model)
        model.draft = "Kept in the composer"
        XCTAssertNotNil(model.draftStorageIssue)
        model.requestTimeline(DraftFixture.work)
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertEqual(model.draft, "Kept in the composer")
        try FileManager.default.removeItem(at: fixture.directory)
        model.retryComposerDraft()
        XCTAssertNil(model.draftStorageIssue)
        XCTAssertEqual(try fixture.store.load(fixture.scope()), model.draft)
        let saved = model.draft
        model.draft = String(repeating: "x", count: ComposerDraftStore.maximumBytes + 1)
        model.requestTimeline(DraftFixture.work)
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertNotNil(model.draftStorageIssue)
        XCTAssertEqual(model.draft.utf8.count, ComposerDraftStore.maximumBytes + 1)
        XCTAssertEqual(try fixture.store.load(fixture.scope()), saved)
    }

    func testUnreadableSavedTextSurvivesBackgroundAndRetryRestoresItWithoutAnEmptyWrite() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try fixture.store.save("Saved original", for: fixture.scope())
        let profile = try XCTUnwrap(FileManager.default.contentsOfDirectory(at: fixture.directory, includingPropertiesForKeys: nil).first)
        let file = try XCTUnwrap(FileManager.default.contentsOfDirectory(at: profile, includingPropertiesForKeys: nil).first)
        let unreadable = Data([0xff, 0xfe])
        try unreadable.write(to: file, options: .atomic)
        let model = fixture.model()
        await model.connect()
        XCTAssertEqual(model.draft, "")
        XCTAssertNotNil(model.draftStorageIssue)
        model.setActive(false)
        XCTAssertEqual(try Data(contentsOf: file), unreadable, "A failed read must never replace the stored draft with empty UI")
        try fixture.store.save("Recovered original", for: fixture.scope())
        model.setActive(true)
        model.retryComposerDraft()
        XCTAssertEqual(model.draft, "Recovered original")
        XCTAssertNil(model.draftStorageIssue)
    }

    func testColdStartRevocationPurgesOnlyTheKnownCredentialOwner() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        first.draft = "Retire on confirmed revocation"
        let known = fixture.scope(), named = fixture.scope(timeline: DraftFixture.work.id)
        let unrelated = fixture.scope(device: String(repeating: "f", count: 32))
        let otherServer = fixture.scope(origin: "http://127.0.0.1:9090")
        try fixture.store.save("Same owner, other timeline", for: named)
        try fixture.store.save("Another identity", for: unrelated)
        try fixture.store.save("Another server", for: otherServer)
        first.setActive(false)
        fixture.service.revoked = true
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.phase, .setup)
        XCTAssertEqual(try fixture.store.load(known), "")
        XCTAssertEqual(try fixture.store.load(named), "")
        XCTAssertEqual(try fixture.store.load(unrelated), "Another identity")
        XCTAssertEqual(try fixture.store.load(otherServer), "Another server")
    }

    func testUnknownColdStartCredentialCannotRetireAnotherCredentialsDraftOwner() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        first.draft = "Belongs to the previously verified identity"
        first.setActive(false)
        try fixture.credentials.save(token: "different-unverified-token", for: DraftFixture.origin)
        fixture.service.revoked = true
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.phase, .setup)
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "Belongs to the previously verified identity")
    }

    func testExplicitClearWhileColdAuthenticationIsOfflineDoesNotResurrectOlderDiskText() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        first.draft = "Older saved draft"
        first.setActive(false)
        fixture.service.sessionFailure = URLError(.cannotConnectToHost)
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.phase, .offline)
        XCTAssertEqual(restarted.draft, "")
        restarted.draft = "Temporary new input"
        restarted.draft = ""
        XCTAssertNotNil(restarted.draftStorageIssue, "The unknown identity cannot claim the clear was persisted")
        fixture.service.sessionFailure = nil
        await restarted.resumeAfterUnlock()
        XCTAssertEqual(restarted.phase, .connected)
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "")
        XCTAssertNil(restarted.draftStorageIssue)
    }

    func testServerChangeConfirmationIncludesSavedTextOutsideTheOpenTimeline() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let model = fixture.model()
        await model.connect()
        await loadTimelineCatalog(model)
        XCTAssertFalse(model.requiresServerChangeConfirmation())
        model.draft = "Saved in Default"
        model.requestTimeline(DraftFixture.work)
        await waitUntil { model.phase == .connected && model.timeline.id == DraftFixture.work.id }
        XCTAssertEqual(model.draft, "")
        XCTAssertTrue(model.requiresServerChangeConfirmation(), "Replacing this connection would retire the hidden Default draft")
        model.beginServerChange()
        model.cancelServerChange()
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "Saved in Default")
        model.requestTimeline(.defaultTimeline)
        await waitUntil { model.phase == .connected && model.timeline.isDefault }
        model.draft = ""
        XCTAssertFalse(model.requiresServerChangeConfirmation(), "No new confirmation is needed once every saved draft is empty")
    }

    func testLastTimelineSurvivesRestartAndRestoresOnlyItsOwnDraft() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        await loadTimelineCatalog(first)
        first.draft = "Default stays here"
        first.requestTimeline(DraftFixture.work)
        await waitUntil { first.phase == .connected && first.timeline.id == DraftFixture.work.id }
        first.draft = "Work stays here"
        first.setActive(false)
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertEqual(restarted.timeline.id, DraftFixture.work.id)
        XCTAssertEqual(restarted.draft, "Work stays here")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "Default stays here")
        XCTAssertTrue(fixture.service.sentTexts.isEmpty)
    }

    func testRemovedLastTimelineFallsBackWithoutRestoringItsDraftElsewhere() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let first = fixture.model()
        await first.connect()
        await loadTimelineCatalog(first)
        first.requestTimeline(DraftFixture.work)
        await waitUntil { first.phase == .connected && first.timeline.id == DraftFixture.work.id }
        first.draft = "Must not move"
        first.setActive(false)
        fixture.service.timelineRows = [.defaultTimeline]
        let restarted = fixture.model()
        await restarted.start()
        XCTAssertTrue(restarted.timeline.isDefault)
        XCTAssertEqual(restarted.draft, "")
        XCTAssertEqual(try fixture.store.load(fixture.scope(timeline: DraftFixture.work.id)), "Must not move")
        XCTAssertEqual(TimelineSelection.read(fixture.defaults, origin: DraftFixture.origin,
                                              device: fixture.service.device.id), "default")
    }

    func testLaunchNotificationTakesPrecedenceBeforeAuthenticationStarts() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try fixture.saveConnection()
        TimelineSelection.save(DraftFixture.work.id, in: fixture.defaults, origin: DraftFixture.origin,
                               device: fixture.service.device.id)
        try fixture.store.save("Saved Work draft", for: fixture.scope(timeline: DraftFixture.work.id))
        let model = fixture.model()
        model.openNotification(origin: DraftFixture.origin, timeline: "default")
        await model.start()
        XCTAssertEqual(model.phase, .connected)
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertEqual(model.draft, "")
        XCTAssertTrue(fixture.service.sentTexts.isEmpty)
    }

    func testTypingWhileTheStartupCatalogIsPendingKeepsTheDraftInDefault() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try fixture.saveConnection()
        TimelineSelection.save(DraftFixture.work.id, in: fixture.defaults, origin: DraftFixture.origin,
                               device: fixture.service.device.id)
        let named = fixture.scope(timeline: DraftFixture.work.id)
        try fixture.store.save("Saved Work draft", for: named)
        fixture.service.holdNextCatalog = true
        let model = fixture.model()
        let startup = Task { await model.start() }
        await waitUntil { fixture.service.catalogWaiting }
        model.draft = "Typed while connecting"
        fixture.service.finishCatalog()
        await startup.value
        XCTAssertEqual(model.phase, .connected)
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertEqual(model.draft, "Typed while connecting")
        XCTAssertEqual(try fixture.store.load(fixture.scope()), "Typed while connecting")
        XCTAssertEqual(try fixture.store.load(named), "Saved Work draft")
        XCTAssertTrue(fixture.service.sentTexts.isEmpty)
    }

    func testNotificationDuringStartupCatalogDoesNotOpenTheRememberedRoom() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try fixture.saveConnection()
        TimelineSelection.save(DraftFixture.work.id, in: fixture.defaults, origin: DraftFixture.origin,
                               device: fixture.service.device.id)
        try fixture.store.save("Saved Work draft", for: fixture.scope(timeline: DraftFixture.work.id))
        fixture.service.holdNextCatalog = true
        let model = fixture.model()
        let startup = Task { await model.start() }
        await waitUntil { fixture.service.catalogWaiting }
        model.openNotification(origin: DraftFixture.origin, timeline: "default")
        fixture.service.finishCatalog()
        await startup.value
        XCTAssertEqual(model.phase, .connected)
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertEqual(model.draft, "")
        model.resolveNotificationRoute()
        XCTAssertTrue(model.timeline.isDefault)
        XCTAssertTrue(fixture.service.sentTexts.isEmpty)
    }

    func testSharesFollowTheOrdinaryTimelineLastOpen() async throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        try fixture.saveConnection()
        let settings = try TransferFile()
        func target() -> String? { (try? ShareConnection.load(from: settings.url))?.destination?.id }
        let model = fixture.model(shareFile: settings.url)
        await model.start()
        await waitUntil { model.timelines.count == 3 }
        XCTAssertEqual(target(), "default")
        model.requestTimeline(DraftFixture.work)
        XCTAssertEqual(target(), DraftFixture.work.id, "Before the server confirms the switch")
        await waitUntil { model.phase == .connected }
        model.requestTimeline(DraftFixture.agent)
        await waitUntil { model.timeline.protected && model.phase == .connected }
        XCTAssertEqual(target(), DraftFixture.work.id, "Agent takes no shares")
        fixture.service.timelineRows = [.defaultTimeline, DraftFixture.agent]
        await waitUntil { model.loadTimelines(); return target() == "default" }
        withExtendedLifetime(settings) {}
    }

    func testLastTimelinePreferenceSeparatesServersAndDevices() throws {
        let fixture = try DraftFixture()
        defer { fixture.close() }
        let device = fixture.service.device.id
        TimelineSelection.save(DraftFixture.work.id, in: fixture.defaults, origin: DraftFixture.origin, device: device)
        XCTAssertNil(TimelineSelection.read(fixture.defaults, origin: "http://127.0.0.1:9090", device: device))
        XCTAssertNil(TimelineSelection.read(fixture.defaults, origin: DraftFixture.origin, device: String(repeating: "f", count: 32)))
    }

    private func loadTimelineCatalog(_ model: AppModel) async {
        model.loadTimelines()
        await waitUntil { model.timelines == [.defaultTimeline, DraftFixture.work, DraftFixture.agent] }
    }

    private func waitUntil(_ condition: @escaping @MainActor () -> Bool) async {
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: .seconds(2))
        while !condition(), clock.now < deadline { try? await Task.sleep(for: .milliseconds(5)) }
        XCTAssertTrue(condition(), "Expected the current timeline to finish authentication")
    }
}

@MainActor private final class DraftFixture {
    static let origin = "http://127.0.0.1:8080"
    static let date = "2026-12-05T10:00:00Z"
    static let work = TimelineInfo(id: String(repeating: "b", count: 32), name: "Work")
    static let agent = TimelineInfo(id: String(repeating: "c", count: 32), name: "Agent", protected: true)
    let directory: URL
    let suite = "ComposerDraftTests." + UUID().uuidString
    let defaults: UserDefaults
    let store: ComposerDraftStore
    let credentials = DraftCredentials()
    let service = DraftService()
    var models: [AppModel] = []

    init() throws {
        directory = FileManager.default.temporaryDirectory.appending(path: "ferry-composer-draft-" + UUID().uuidString, directoryHint: .isDirectory)
        defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        store = ComposerDraftStore(directory: directory)
    }

    func scope(origin: String = DraftFixture.origin, device: String? = nil, timeline: String = "default") -> ComposerDraftScope {
        ComposerDraftScope(origin: origin, device: device ?? service.device.id, timeline: timeline)
    }

    /// A cold restart has both a saved origin and a credential; a fresh install deliberately retires orphaned tokens.
    func saveConnection() throws {
        defaults.set(Self.origin, forKey: "ferry.server.origin")
        try credentials.save(token: "test-token", for: Self.origin)
    }

    func model(shareFile: URL? = nil) -> AppModel {
        let model = AppModel(client: service, credentials: credentials, defaults: defaults, draftStore: store, shareFile: shareFile)
        model.serverAddress = defaults.string(forKey: "ferry.server.origin") ?? Self.origin
        models.append(model)
        return model
    }

    func close() {
        for model in models where model.isActive { model.setActive(false) }
        service.cancelHeldSend()
        service.cancelHeldCatalog()
        defaults.removePersistentDomain(forName: suite)
        try? FileManager.default.removeItem(at: directory)
    }

    static func message(_ text: String) throws -> MessagePayload {
        let object: [String: Any] = ["id": String(repeating: "d", count: 32), "sequence": 1, "kind": "text", "text": text,
                                     "sender_name": "Phone", "created_at": date]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class DraftService: FerryServicing {
    var device = Device(id: String(repeating: "a", count: 32), name: "Phone", createdAt: DraftFixture.date)
    var sessionReads = 0
    var sessionFailure: Error?
    var revoked = false
    var joinFailure: Error?
    var sendFailure: Error?
    var holdSend = false
    var sentTexts: [String] = []
    var interactions = 0
    var timelineRows: [TimelineInfo] = [.defaultTimeline, DraftFixture.work, DraftFixture.agent]
    var holdNextCatalog = false
    var catalogWaiting: Bool { heldCatalog != nil }
    private var heldCatalog: CheckedContinuation<[TimelineInfo], Error>?
    private var heldSend: CheckedContinuation<MessagePayload, Error>?
    private var sendStarted: CheckedContinuation<Void, Never>?

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        if let joinFailure { throw joinFailure }
        return AccessClaim(device: device, token: "test-token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        if revoked { throw FerryClient.ClientError.unauthorized }
        return device
    }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        sessionReads += 1
        if let sessionFailure { throw sessionFailure }
        if revoked { throw FerryClient.ClientError.unauthorized }
        var info = SessionPayload(device: device)
        info.supportsHistory = true
        return info
    }
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        if holdNextCatalog {
            holdNextCatalog = false
            return try await withCheckedThrowingContinuation { heldCatalog = $0 }
        }
        return timelineRows
    }
    func finishCatalog() {
        heldCatalog?.resume(returning: timelineRows); heldCatalog = nil
    }
    func cancelHeldCatalog() {
        heldCatalog?.resume(throwing: CancellationError()); heldCatalog = nil
    }
    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot {
        try JSONDecoder().decode(HistorySnapshot.self, from: Data("""
        {"messages":[],"favorite_changes":[],"has_more":false,"next_before":0,"next_cursor":0,"next_retraction_cursor":0,"next_edit_cursor":0,"next_favorite_cursor":0}
        """.utf8))
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        if revoked { throw FerryClient.ClientError.unauthorized }
        return MessagesPage(messages: [], nextCursor: after, supportsEdits: true)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        sentTexts.append(text)
        if holdSend {
            return try await withCheckedThrowingContinuation { continuation in
                heldSend = continuation
                sendStarted?.resume(); sendStarted = nil
            }
        }
        if let sendFailure { throw sendFailure }
        return try DraftFixture.message(text)
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt {
        interactions += 1
        return AIReceipt(id: id, state: "queued")
    }
    func waitForSend() async {
        if heldSend != nil { return }
        await withCheckedContinuation { sendStarted = $0 }
    }
    func finishSend() throws {
        let receipt = try DraftFixture.message(sentTexts.last ?? "")
        heldSend?.resume(returning: receipt); heldSend = nil
    }
    func cancelHeldSend() {
        heldSend?.resume(throwing: CancellationError()); heldSend = nil
        sendStarted?.resume(); sendStarted = nil
    }
}

@MainActor private final class DraftCredentials: CredentialStoring {
    private var values: [String: String] = [:]
    func token(for origin: String) throws -> String? { values[origin] }
    func save(token: String, for origin: String) throws { values[origin] = token }
    func removeToken(for origin: String) throws { values.removeValue(forKey: origin) }
    func removeAll() throws { values = [:] }
}
