import XCTest
@testable import Ferry

@MainActor final class MessageResultActionTests: XCTestCase {
    func testAllFourContextsSelectOnlyShownOriginalsInConversationOrder() async throws {
        for surface in ResultTestSurface.allCases {
            let fixture = try await connected()
            defer { fixture.close() }
            let (model, service) = (fixture.model, fixture.service)
            let view = try await ResultTestView(surface: surface, model: model, service: service)
            let source = view.context(model)
            let rows = source.rows(in: model)
            let hidden = service.chat[0]
            model.draft = "Keep the timeline draft"
            model.queueTextFile("Keep the queued file")
            let queue = model.files.map(\.id), chat = model.messages.map(\.id)
            model.startRecallSelection(in: source, selecting: Set(rows.map(\.id) + [hidden.id]))
            XCTAssertEqual(model.recallSelection?.ids, Set(rows.map(\.id)), "\(surface): hidden chat copies are ineligible")
            XCTAssertEqual(model.selectedMessages.map(\.sequence), rows.map(\.sequence).sorted(), "\(surface)")
            XCTAssertFalse(model.selectionContains(hidden, selection: try XCTUnwrap(model.recallSelection?.id)))
            XCTAssertEqual(model.messages.map(\.id), chat, "Selecting a result never locates or imports it into chat")
            XCTAssertEqual(model.draft, "Keep the timeline draft")
            XCTAssertEqual(model.files.map(\.id), queue)
            let review = try XCTUnwrap(model.recallReview())
            await model.recallSelected(confirming: review)
            XCTAssertEqual(service.deletes, rows.sorted { $0.sequence < $1.sequence }.map(\.id), "\(surface)")
            XCTAssertFalse(service.deletes.contains(hidden.id))
            XCTAssertEqual(model.recallSelection?.confirmed, rows.count)
        }
    }

    func testChangedQueryRetiresConfirmationEvenWhenTheSameIDIsStillLoadedInChat() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let (model, service) = (fixture.model, fixture.service)
        let view = try await ResultTestView(surface: .search, model: model, service: service)
        let oldSource = view.context(model)
        let overlapping = service.chat[1]
        model.startRecallSelection(in: oldSource, selecting: [overlapping.id])
        let old = try XCTUnwrap(model.recallReview())
        view.revision = UUID()
        model.reconcileRecallSelection()
        XCTAssertNil(model.recallSelection)
        XCTAssertFalse(oldSource.contains(overlapping, in: model))
        model.startRecallSelection(in: view.context(model), selecting: [overlapping.id])
        await model.recallSelected(confirming: old)
        XCTAssertTrue(service.deletes.isEmpty, "A stale confirmation cannot act on a new selection with the same IDs")
        await model.retract(overlapping, in: oldSource)
        await model.setFavorite(overlapping, value: true, in: oldSource)
        XCTAssertTrue(service.deletes.isEmpty)
        XCTAssertTrue(service.favoriteWrites.isEmpty)
    }

    func testUnfavoriteBatchKeepsAcknowledgementsWhenItsOwnRowsDisappear() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .favorites, model: model, service: fixture.service)
        model.startRecallSelection(in: view.context(model), selecting: Set(view.rows.map(\.id)))
        let selection = try XCTUnwrap(model.recallSelection?.id)
        let batch = MessageSelectionBatch(model.selectedMessages)
        await batch.run(isCurrent: { model.selectionIsCurrent(selection) }) { members in
            let message = members[0]
            XCTAssertTrue(model.selectionContains(message, selection: selection))
            do {
                try await model.setFavorite(message.id, value: false, isCurrent: { model.selectionContains(message, selection: selection) })
                model.reconcileRecallSelection()
                return [message.id: .confirmed]
            } catch { return [message.id: .failed(error.localizedDescription)] }
        }
        XCTAssertEqual(batch.confirmed, 2)
        XCTAssertEqual(fixture.service.favoriteWrites.map(\.0), batch.messages.map(\.id))
        XCTAssertTrue(view.context(model).rows(in: model).isEmpty)
        XCTAssertEqual(model.recallSelection?.ids, [])
        XCTAssertTrue(model.selectionIsCurrent(selection), "An empty result keeps its completed receipt until Cancel")
    }

    func testTagMutationDropsOnlyNonmatchingSelectedResultsWithoutLosingTheBatchReceipt() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .tags, model: model, service: fixture.service)
        model.startRecallSelection(in: view.context(model), selecting: Set(view.rows.map(\.id)))
        let selection = try XCTUnwrap(model.recallSelection?.id)
        let originals = model.selectedMessages
        let batch = MessageSelectionBatch(originals)
        await batch.run(chunkSize: TagJSON.maxMessages, isCurrent: { model.selectionIsCurrent(selection) }) { members in
            let changes = members.map { TagChange(id: $0.id, tags: [], sequence: 20) }
            model.tags.apply(changes, model: model)
            model.reconcileRecallSelection()
            return Dictionary(uniqueKeysWithValues: members.map { ($0.id, MessageSelectionResult.confirmed) })
        }
        XCTAssertEqual(batch.confirmed, 2)
        XCTAssertTrue(model.selectedMessages.isEmpty)
        XCTAssertFalse(model.selectionContains(originals[0], selection: selection))
        XCTAssertTrue(model.selectionIsCurrent(selection))
        XCTAssertEqual(fixture.service.deletes, [])
    }

    func testDisappearingResultIsNotCountedAsADeleteAcknowledgement() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .search, model: model, service: fixture.service)
        model.startRecallSelection(in: view.context(model), selecting: Set(view.rows.map(\.id)))
        let review = try XCTUnwrap(model.recallReview())
        fixture.service.onDelete = { _ in view.rows.removeAll { $0.sequence == 2 } }
        await model.recallSelected(confirming: review)
        XCTAssertEqual(fixture.service.deletes, [ResultTestData.id(1)])
        XCTAssertEqual(model.recallSelection?.attempted, 2)
        XCTAssertEqual(model.recallSelection?.confirmed, 1)
        XCTAssertEqual(model.recallSelection?.ids, [])
        XCTAssertTrue(model.messages.contains { $0.id == ResultTestData.id(2) }, "The hidden chat copy is not deleted")
    }

    func testDeleteAcknowledgementCountsAfterTheInFlightRowLeavesResults() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let (model, service) = (fixture.model, fixture.service)
        let view = try await ResultTestView(surface: .search, model: model, service: service)
        let ids = Set(view.rows.map(\.id))
        model.startRecallSelection(in: view.context(model), selecting: ids)
        service.onDelete = { id in
            view.rows.removeAll { $0.id == id }
            model.reconcileRecallSelection()
        }
        await model.recallSelected(confirming: try XCTUnwrap(model.recallReview()))
        XCTAssertEqual(Set(service.deletes), ids)
        XCTAssertEqual(model.recallSelection?.confirmedIDs, ids)
        XCTAssertEqual(model.recallSelection?.confirmed, ids.count,
                       "An ACK for a dispatched Delete survives tag/unstar/edit removing its visible row")
    }

    func testResultDeleteStopAndRetryPreserveRemainingIDsWithoutReplayingSuccess() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .search, model: model, service: fixture.service)
        model.startRecallSelection(in: view.context(model), selecting: Set(view.rows.map(\.id)))
        fixture.service.onDelete = { _ in model.cancelRecallSelection() }
        await model.recallSelected(confirming: try XCTUnwrap(model.recallReview()))
        XCTAssertEqual(fixture.service.deletes, [ResultTestData.id(1)])
        XCTAssertEqual(model.recallSelection?.ids, [ResultTestData.id(2)])
        XCTAssertEqual(model.recallSelection?.confirmed, 1)
        fixture.service.onDelete = nil
        await model.recallSelected(confirming: try XCTUnwrap(model.recallReview()))
        XCTAssertEqual(fixture.service.deletes, [ResultTestData.id(1), ResultTestData.id(2)])
        XCTAssertTrue(model.recallSelection?.ids.isEmpty == true)
    }

    func testLeavingResultsDuringDeleteStopsTheRemainingFrozenBatch() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .search, model: model, service: fixture.service)
        model.startRecallSelection(in: view.context(model), selecting: Set(view.rows.map(\.id)))
        fixture.service.onDelete = { _ in
            let old = view.revision
            view.revision = UUID()
            model.leaveRecallSelection(context: old)
        }
        await model.recallSelected(confirming: try XCTUnwrap(model.recallReview()))
        XCTAssertEqual(fixture.service.deletes, [ResultTestData.id(1)])
        XCTAssertNil(model.recallSelection)
        XCTAssertTrue(model.messages.contains { $0.id == ResultTestData.id(2) })
    }

    func testOldHistoryEditUpdatesFavoritesWithoutAddingAChatRowAndInvalidatesSearchVersion() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .favorites, model: model, service: fixture.service)
        let original = try XCTUnwrap(view.rows.first { $0.sequence == 1 })
        let chat = model.messages.map(\.id)
        try await model.editText(original, text: "Edited old original")
        XCTAssertEqual(model.messages.map(\.id), chat)
        XCTAssertNil(model.currentHistoryRow(original), "The old search match must be retired after its text changes")
        let favorite = try XCTUnwrap(model.favoriteRows(ids: [original.id], before: 0, since: 100).first)
        XCTAssertEqual(favorite.id, original.id)
        XCTAssertEqual(favorite.text, "Edited old original")
        XCTAssertEqual(favorite.editSequence, 1)
    }

    func testSourceChangeDuringForwardPreflightPreventsDestinationWrite() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .search, model: model, service: fixture.service)
        let source = view.context(model), message = try XCTUnwrap(view.rows.last)
        fixture.service.onRead = { view.revision = UUID() }
        do {
            _ = try await model.forwardMessage(message, to: fixture.service.destination,
                                               requestID: ResultTestData.id(800), expectedBinding: nil,
                                               isCurrent: { source.contains(message, in: model) })
            XCTFail("A query change during the source read must prevent the POST")
        } catch {}
        XCTAssertTrue(fixture.service.forwards.isEmpty)
    }

    func testConfirmedForwardSurvivesItsResultDisappearingDuringDispatch() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .search, model: model, service: fixture.service)
        let source = view.context(model), message = try XCTUnwrap(view.rows.last)
        let batch = MessageSelectionBatch([message])
        fixture.service.onForward = { view.rows.removeAll { $0.id == message.id } }
        await batch.run(isCurrent: { source.isCurrent(in: model) }) { _ in
            do {
                let outcome = try await model.forwardMessage(message, to: fixture.service.destination,
                    requestID: ResultTestData.id(801), expectedBinding: nil,
                    isCurrent: { source.contains(message, in: model) })
                if case .shared = outcome { return [message.id: .confirmed] }
                return [message.id: .unknown("Expected an acknowledged shared copy")]
            } catch { return [message.id: .failed(error.localizedDescription)] }
        }
        XCTAssertFalse(source.contains(message, in: model))
        XCTAssertTrue(source.isCurrent(in: model))
        XCTAssertEqual(batch.confirmed, 1, "A peer removing a row cannot erase a write's acknowledgement")
        XCTAssertEqual(fixture.service.forwards, [message.id])
    }

    func testDeferredTagMenuWriteRejectsAChangedSourceAndNewSessionRejectsOldContext() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .tags, model: model, service: fixture.service)
        model.tags.loadCatalog(model: model)
        for _ in 0..<100 where model.tags.loading { await Task.yield() }
        let tag = try XCTUnwrap(model.tags.catalog?.tags.first)
        let source = view.context(model)
        let row = try XCTUnwrap(view.rows.first)
        let menu = try XCTUnwrap(TagMenuContext(model: model, members: [row], key: row.id, source: source))
        menu.toggle(tag)
        view.revision = UUID() // The task has been scheduled, but no request has started.
        for _ in 0..<100 where !model.tags.pending.isEmpty { await Task.yield() }
        XCTAssertTrue(fixture.service.tagWrites.isEmpty)
        XCTAssertTrue(model.tags.pending.isEmpty)
        let replacement = view.context(model)
        model.startRecallSelection(in: replacement, selecting: [row.id])
        await model.connect()
        XCTAssertNil(model.recallSelection)
        XCTAssertFalse(replacement.contains(row, in: model), "A reconnect cannot reuse a prior menu in the same timeline")
    }

    func testCollapsedGroupSelectionContainsOnlyRepresentedFiles() async throws {
        let fixture = try await connected()
        defer { fixture.close() }
        let model = fixture.model
        let view = try await ResultTestView(surface: .types, model: model, service: fixture.service)
        let shown = try XCTUnwrap(view.rows.first)
        let hiddenSibling = try ResultTestData.file(4)
        XCTAssertEqual(shown.batchID, hiddenSibling.batchID)
        model.startRecallSelection(in: view.context(model), selecting: [shown.id, hiddenSibling.id])
        XCTAssertEqual(model.selectedMessages.map(\.id), [shown.id])
        model.toggleRecallSelection([shown.id, hiddenSibling.id])
        XCTAssertTrue(model.selectedMessages.isEmpty)
        model.toggleRecallSelection([shown.id, hiddenSibling.id])
        XCTAssertEqual(model.selectedMessages.map(\.id), [shown.id])
        XCTAssertNil(MessageSelection.text(model.selectedMessages), "Copy cannot silently omit a file")
    }

    func testFilteredGroupReplyCannotQuoteHiddenSiblingsButIndividualReplyKeepsDraft() async throws {
        let all = try [ResultTestData.file(3), ResultTestData.file(4), ResultTestData.file(5)]
        let fixture = try await connected(chat: Array(all.reversed()))
        defer { fixture.close() }
        let (model, service) = (fixture.model, fixture.service)
        service.originals = Array(all.prefix(2).reversed())
        let view = try await ResultTestView(surface: .types, model: model, service: service)
        let source = view.context(model), shown = source.rows(in: model)
        XCTAssertEqual(shown.count, 2)
        XCTAssertEqual(model.groupReplyTarget(all)?.count, 3, "The ordinary timeline keeps whole-send Reply")
        XCTAssertNil(model.groupReplyTarget(shown, in: source),
                     "Two filtered siblings cannot authorize the protocol's whole-send quote")
        XCTAssertNil(model.groupReplyTarget(all, in: source),
                     "Even a caller's hidden chat copy cannot expand the result's Reply scope")
        model.draft = "Keep the original composer draft"
        model.startGroupReply(shown, in: source)
        XCTAssertNil(model.replyDraft, "Execution must retain the result context instead of falling back to chat")
        let member = try XCTUnwrap(shown.first)
        XCTAssertTrue(model.canReply(to: member, in: source))
        let original = try await model.locate(member)
        model.startReply(to: original)
        XCTAssertEqual(model.replyDraft?.id, member.id)
        XCTAssertEqual(model.replyDraft?.group, 0)
        XCTAssertEqual(model.draft, "Keep the original composer draft")
        model.cancelReply()
        model.startGroupReply(all)
        XCTAssertEqual(model.replyDraft?.group, 3)
        model.cancelReply()
        view.revision = UUID()
        XCTAssertFalse(model.canReply(to: member, in: source), "A late result callback cannot start a reply")
        XCTAssertNil(model.groupReplyTarget(shown, in: source))
        model.startGroupReply(all, in: source)
        XCTAssertNil(model.replyDraft, "A late group callback cannot discard its expired result context")
        XCTAssertEqual(model.draft, "Keep the original composer draft")
    }

    private func connected(chat: [MessagePayload]? = nil) async throws -> ResultTestFixture {
        let suite = "MessageResultActionTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        let service = try ResultTestService()
        if let chat { service.chat = chat }
        let model = AppModel(client: service, credentials: ResultTestCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        try await model.refreshForwardingDestinations()
        XCTAssertEqual(model.phase, .connected)
        return ResultTestFixture(model: model, service: service, defaults: defaults, suite: suite)
    }
}

@MainActor private struct ResultTestFixture {
    let model: AppModel
    let service: ResultTestService
    let defaults: UserDefaults
    let suite: String
    func close() {
        model.cancelRecallSelection()
        model.setActive(false)
        defaults.removePersistentDomain(forName: suite)
    }
}

private enum ResultTestSurface: CaseIterable { case favorites, search, tags, types }

@MainActor private final class ResultTestView {
    let surface: ResultTestSurface
    var revision = UUID()
    var rows: [MessagePayload]
    private var favorites = FavoriteWindow()

    init(surface: ResultTestSurface, model: AppModel, service: ResultTestService) async throws {
        self.surface = surface
        switch surface {
        case .favorites:
            let page = try await model.loadFavorites(before: 0)
            rows = page.results.messages
            favorites.apply(page, requestedBefore: 0, model: model)
        case .search: rows = try await model.search("match", kind: .all, before: 0).messages
        case .tags: rows = try await model.search("", kinds: [], tags: [ResultTestData.tag], before: 0).messages
        case .types: rows = try await model.search("", kinds: [.document], tags: [], before: 0).messages
        }
    }

    func context(_ model: AppModel) -> MessageActionContext {
        let current = revision
        return MessageActionContext(id: current, session: model.sessionID, current: { self.revision == current }) {
            switch self.surface {
            case .favorites: self.favorites.rows(in: model)
            case .tags: self.rows.filter { model.tags.ids(of: $0).contains(ResultTestData.tag) }
            case .search, .types: self.rows
            }
        }
    }
}

private enum ResultTestData {
    static let tag = id(700)
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static func text(_ n: Int, text: String? = nil, edit: Int64 = 0) throws -> MessagePayload {
        let object: [String: Any] = [
            "id": id(n), "sequence": n, "kind": "text", "text": text ?? "match \(n)",
            "sender_name": "Other device", "created_at": "2026-12-12T00:00:00Z",
            "edit_sequence": edit, "tags": [tag]
        ]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
    static func file(_ n: Int) throws -> MessagePayload {
        let object: [String: Any] = [
            "id": id(n), "sequence": n, "kind": "file", "batch_id": id(900),
            "sender_name": "Other device", "created_at": "2026-12-12T00:00:00Z",
            "file": ["name": "match.pdf", "media_type": "application/pdf", "size": 5, "download_url": "/api/v1/files/" + id(n)]
        ]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class ResultTestService: FerryServicing {
    let device = Device(id: ResultTestData.id(600), name: "Test iPhone", createdAt: "2026-12-12T00:00:00Z")
    let destination = TimelineInfo(id: ResultTestData.id(500), name: "Work")
    var chat: [MessagePayload]
    var originals: [MessagePayload]
    var deletes: [String] = []
    var favoriteWrites: [(String, Bool)] = []
    var tagWrites: [[String]] = []
    var forwards: [String] = []
    var onDelete: ((String) -> Void)?
    var onRead: (() -> Void)?
    var onForward: (() -> Void)?
    private var starSequence: Int64 = 10

    init() throws {
        originals = try [ResultTestData.text(2), ResultTestData.text(1), ResultTestData.file(3)]
        chat = try [ResultTestData.text(100, text: "hidden chat original"), ResultTestData.text(2)]
    }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "test") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsHistory = true; info.supportsMessageForward = true; info.replies = true; info.replyGroups = true
        return info
    }
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] { [.defaultTimeline, destination] }
    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot {
        let rows = favorites ? originals.filter { $0.kind == .text } : chat
        let encoded = try rows.map { try JSONSerialization.jsonObject(with: JSONEncoder().encode($0)) }
        let stars: [[String: Any]] = favorites ? rows.map { ["id": $0.id, "favorite": true, "sequence": 1] } : []
        let object: [String: Any] = ["messages": encoded, "favorite_changes": stars, "has_more": false, "next_before": 0,
                                    "next_cursor": 100, "next_retraction_cursor": 0, "next_edit_cursor": 0, "next_favorite_cursor": 10]
        return try JSONDecoder().decode(HistorySnapshot.self, from: JSONSerialization.data(withJSONObject: object))
    }
    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        let rows = originals.filter { kinds.contains(.document) ? $0.kind == .file : $0.kind == .text }
        return HistoryResults(messages: rows, next_before: 0, has_more: false, favorite_changes: [])
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        var page = MessagesPage(messages: [], nextCursor: max(after, 100), supportsEdits: true)
        page.supportsFavorites = true
        return page
    }
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        deletes.append(id); onDelete?(id)
    }
    func setFavorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        favoriteWrites.append((id, value)); starSequence += 1
        return FavoriteChange(id: id, favorite: value, sequence: starSequence)
    }
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog {
        TagCatalog(revision: ResultTestData.id(701), tags: [TagInfo(id: ResultTestData.tag, name: "Work", color: .blue, timelineID: nil)])
    }
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange] {
        tagWrites.append(ids)
        return ids.map { TagChange(id: $0, tags: add, sequence: 20) }
    }
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64, liveOnly: Bool) async throws -> MessagePayload? {
        onRead?()
        return originals.first { $0.sequence == sequence } ?? chat.first { $0.sequence == sequence }
    }
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload {
        let next = try ResultTestData.text(Int(original.sequence), text: text, edit: original.editSequence + 1)
        originals = originals.map { $0.id == next.id ? next : $0 }
        return next
    }
    func forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, original: MessagePayload) async throws -> MessagePayload {
        forwards.append(original.id); onForward?()
        return try ResultTestData.text(800, text: original.text)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
}

@MainActor private final class ResultTestCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}
