import Foundation
import Observation

// ---- Wire model ------------------------------------------------------------------------------------
// Every tag is either shared with all timelines (`scope: all`) or belongs to one timeline
// (`scope: timeline` with `timeline_id`). A timeline offers, shows and manages only the shared tags
// and its own. Assignments live on messages; names and colors come from the catalog.

/// The 27 catalog colors, in the order of the Edit form. `label` names each swatch.
/// The server palette may grow: a color this build does not know decodes as gray, never as a failed catalog.
nonisolated enum TagColor: String, CaseIterable, Decodable, Identifiable, Sendable {
    case gray, red, orange, yellow, green, teal, blue, purple, pink
    case slate, coral, amber, lime, mint, cyan, sky, violet, rose
    case brown, maroon, gold, olive, tan, navy, indigo, lavender, magenta
    var id: String { rawValue }
    var label: String { rawValue.prefix(1).uppercased() + rawValue.dropFirst() }

    init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        guard !raw.isEmpty else {
            throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "Empty tag color"))
        }
        self = TagColor(rawValue: raw) ?? .gray
    }
}

nonisolated struct TagInfo: Decodable, Equatable, Hashable, Identifiable, Sendable {
    let id: String
    let name: String
    let color: TagColor
    /// nil: shared with all timelines. Otherwise the one timeline the tag belongs to.
    let timelineID: String?
    /// Live messages carrying the tag, in every timeline.
    let count: Int64

    var shared: Bool { timelineID == nil }
    func available(in timeline: String) -> Bool { timelineID == nil || timelineID == timeline }

    init(id: String, name: String, color: TagColor, timelineID: String?, count: Int64 = 0) {
        self.id = id; self.name = name; self.color = color; self.timelineID = timelineID; self.count = count
    }

    private enum CodingKeys: String, CodingKey { case id, name, color, scope, timelineID = "timeline_id", count }
    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        name = try keys.decode(String.self, forKey: .name)
        color = try keys.decode(TagColor.self, forKey: .color)
        let scope = try keys.decode(String.self, forKey: .scope)
        let owner = try keys.decodeIfPresent(String.self, forKey: .timelineID)
        count = try keys.decodeIfPresent(Int64.self, forKey: .count) ?? 0
        // `timeline_id` is present exactly when the tag belongs to one timeline.
        let consistent: Bool
        switch scope {
        case "all": consistent = owner == nil
        case "timeline": consistent = owner.map(ServerEndpoint.validTimelineID) ?? false
        default: consistent = false
        }
        guard TimelineJSON.hex(id), !name.isEmpty, count >= 0, consistent else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid tag")
        }
        timelineID = owner
    }
}

/// The server-wide catalog, sorted by name, and its revision.
nonisolated struct TagCatalog: Decodable, Equatable, Sendable {
    let revision: String
    let tags: [TagInfo]

    init(revision: String, tags: [TagInfo]) { self.revision = revision; self.tags = tags }

    private enum CodingKeys: String, CodingKey { case revision, tags }
    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        revision = try keys.decode(String.self, forKey: .revision)
        tags = try keys.decode([TagInfo].self, forKey: .tags)
        guard TimelineJSON.hex(revision), tags.count <= TagJSON.maxTags, Set(tags.map(\.id)).count == tags.count else {
            throw DecodingError.dataCorruptedError(forKey: .tags, in: keys, debugDescription: "Invalid tag catalog")
        }
    }

    func tag(_ id: String) -> TagInfo? { tags.first { $0.id == id } }

    /// Shared tags and the timeline's own, in catalog (name) order.
    func available(in timeline: String) -> [TagInfo] { tags.filter { $0.available(in: timeline) } }
}

/// A new tag. `timelineID` nil shares it with all timelines; otherwise it belongs to that timeline.
nonisolated struct TagDraft: Equatable, Sendable {
    let name: String
    let color: TagColor
    let timelineID: String?
}

nonisolated enum TagScopeChange: Equatable, Sendable {
    /// Share a local tag with all timelines. Nothing is removed.
    case shareAll
    /// Make a shared tag belong only to this timeline. Its assignments elsewhere are removed.
    case keepOnly(String)
}

/// Only the fields that change are sent.
nonisolated struct TagUpdate: Equatable, Sendable {
    var name: String?
    var color: TagColor?
    var scope: TagScopeChange?
    var isEmpty: Bool { name == nil && color == nil && scope == nil }
}

nonisolated struct TagSaved: Decodable, Sendable {
    let tag: TagInfo
    let removed: Int64
}

nonisolated struct TagRemoved: Decodable, Sendable { let removed: Int64 }
nonisolated struct TagAssignmentReply: Decodable, Sendable { let changes: [TagChange] }

/// Live messages carrying a tag, in total and per timeline (timelines without any are omitted).
nonisolated struct TagUsage: Decodable, Equatable, Sendable {
    let total: Int64
    let timelines: [String: Int64]
    func outside(_ timeline: String) -> Int64 { max(0, total - (timelines[timeline] ?? 0)) }
}

/// One message's complete current tag set and its change sequence.
nonisolated struct TagChange: Decodable, Equatable, Sendable {
    let id: String
    let tags: [String]
    /// Zero only in an assignment reply for a message that was never tagged.
    let sequence: Int64

    init(id: String, tags: [String], sequence: Int64) { self.id = id; self.tags = tags; self.sequence = sequence }

    private enum CodingKeys: String, CodingKey { case id, tags, sequence }
    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        tags = try keys.decode([String].self, forKey: .tags)
        sequence = try keys.decode(Int64.self, forKey: .sequence)
        guard TimelineJSON.hex(id), TagJSON.validList(tags), sequence >= 0 else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid tag change")
        }
    }
}

nonisolated struct TagCopyResult: Decodable, Sendable {
    nonisolated struct Skipped: Decodable, Sendable { let id: String; let name: String }
    let created: [TagInfo]
    let skipped: [Skipped]
}

nonisolated enum TagJSON {
    static let maxTags = 64
    static let maxNameCharacters = 32
    static let maxMessages = 200
    /// An assignment reply lists up to 200 messages with up to 64 tag IDs each.
    static let assignmentLimit = 1 << 20

    /// Sorted, unique tag IDs, as every message row and tag change carries them.
    static func validList(_ ids: [String]) -> Bool {
        ids.count <= maxTags && ids.allSatisfy(TimelineJSON.hex) && zip(ids, ids.dropFirst()).allSatisfy { pair in pair.0 < pair.1 }
    }

    /// The last state per message, in ascending change order, within the page's limit and cursor.
    static func validStream(_ changes: [TagChange], next: Int64) -> Bool {
        guard next >= 0, changes.count <= MessagesPage.limit, Set(changes.map(\.id)).count == changes.count else { return false }
        var last: Int64 = 0
        for change in changes {
            guard change.sequence > last else { return false }
            last = change.sequence
        }
        return last <= next
    }

    static func trimmed(_ name: String) -> String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    /// The server's rules: 1–32 characters after trimming, no control characters, nothing token-shaped.
    static func nameProblem(_ name: String) -> String? {
        let value = trimmed(name)
        if value.isEmpty { return "Enter a tag name." }
        if value.unicodeScalars.count > maxNameCharacters { return "Use at most \(maxNameCharacters) characters for the name." }
        if value.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) {
            return "Remove control characters from the name."
        }
        if value.firstMatch(of: /ferry_int_[A-Za-z0-9_-]{43}/) != nil { return "A tag name can’t look like an integration token." }
        return nil
    }

    static func messages(_ count: Int64) -> String { count == 1 ? "1 message" : "\(count) messages" }
    static func tagCount(_ count: Int) -> String { count == 1 ? "1 tag" : "\(count) tags" }

    static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        do { return try JSONDecoder().decode(type, from: data) } catch { throw FerryClient.ClientError.invalidResponse }
    }

    static func createBody(_ draft: TagDraft) throws -> Data {
        if let problem = nameProblem(draft.name) { throw TransferIssue(problem) }
        var body: [String: Any] = ["name": trimmed(draft.name), "color": draft.color.rawValue, "scope": draft.timelineID == nil ? "all" : "timeline"]
        if let owner = draft.timelineID {
            guard ServerEndpoint.validTimelineID(owner) else { throw FerryClient.ClientError.invalidResponse }
            body["timeline_id"] = owner
        }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func updateBody(_ update: TagUpdate, expectedRevision: String) throws -> Data {
        guard TimelineJSON.hex(expectedRevision), !update.isEmpty else { throw FerryClient.ClientError.invalidResponse }
        var body: [String: Any] = ["expected_revision": expectedRevision]
        if let name = update.name {
            if let problem = nameProblem(name) { throw TransferIssue(problem) }
            body["name"] = trimmed(name)
        }
        if let color = update.color { body["color"] = color.rawValue }
        switch update.scope {
        case .shareAll?: body["scope"] = "all"
        case .keepOnly(let owner)?:
            guard ServerEndpoint.validTimelineID(owner) else { throw FerryClient.ClientError.invalidResponse }
            body["scope"] = "timeline"; body["timeline_id"] = owner
        case nil: break
        }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func revisionBody(_ expectedRevision: String) throws -> Data {
        guard TimelineJSON.hex(expectedRevision) else { throw FerryClient.ClientError.invalidResponse }
        return try JSONSerialization.data(withJSONObject: ["expected_revision": expectedRevision])
    }

    /// One atomic change: disjoint add and remove lists, at least one of them non-empty.
    static func assignmentBody(ids: [String], add: [String], remove: [String]) throws -> Data {
        let tags = add + remove
        guard (1...maxMessages).contains(ids.count), Set(ids).count == ids.count, ids.allSatisfy(TimelineJSON.hex),
              !tags.isEmpty, tags.count <= maxTags, Set(tags).count == tags.count, tags.allSatisfy(TimelineJSON.hex) else {
            throw TransferIssue("Choose 1–\(maxMessages) messages and a tag.")
        }
        return try JSONSerialization.data(withJSONObject: ["message_ids": ids, "add": add, "remove": remove])
    }

    static func copyBody(expectedRevision: String, from: String, to: String, ids: [String]) throws -> Data {
        guard TimelineJSON.hex(expectedRevision), ServerEndpoint.validTimelineID(from), ServerEndpoint.validTimelineID(to), from != to,
              (1...maxTags).contains(ids.count), Set(ids).count == ids.count, ids.allSatisfy(TimelineJSON.hex) else {
            throw TransferIssue("Choose another timeline and at least one tag.")
        }
        return try JSONSerialization.data(withJSONObject: ["expected_revision": expectedRevision, "from_timeline": from,
                                                           "to_timeline": to, "tag_ids": ids])
    }
}

// Catalog routes are server-wide; assignment follows the endpoint's timeline.
extension FerryClient {
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags"), method: "GET", token: token)
        return try TagJSON.decode(TagCatalog.self, from: try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft) async throws -> TagInfo {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags"), method: "POST", token: token, body: try TagJSON.createBody(draft))
        let tag = try TagJSON.decode(TagInfo.self, from: try await SmallJSON.exchange(request, session: session, expecting: 201))
        guard tag.timelineID == draft.timelineID, tag.color == draft.color else { throw ClientError.invalidResponse }
        return tag
    }

    func updateTag(endpoint: ServerEndpoint, token: String, id: String, update: TagUpdate, expectedRevision: String) async throws -> TagSaved {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags/\(id)"), method: "PATCH", token: token,
                                        body: try TagJSON.updateBody(update, expectedRevision: expectedRevision))
        let saved = try TagJSON.decode(TagSaved.self, from: try await SmallJSON.exchange(request, session: session, expecting: 200))
        guard saved.tag.id == id, saved.removed >= 0 else { throw ClientError.invalidResponse }
        return saved
    }

    func deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String) async throws -> Int64 {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags/\(id)"), method: "DELETE", token: token,
                                        body: try TagJSON.revisionBody(expectedRevision))
        let receipt = try TagJSON.decode(TagRemoved.self, from: try await SmallJSON.exchange(request, session: session, expecting: 200))
        guard receipt.removed >= 0 else { throw ClientError.invalidResponse }
        return receipt.removed
    }

    func tagUsage(endpoint: ServerEndpoint, token: String, id: String) async throws -> TagUsage {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags/\(id)/usage"), method: "GET", token: token)
        let usage = try TagJSON.decode(TagUsage.self, from: try await SmallJSON.exchange(request, session: session, expecting: 200))
        guard usage.total >= 0, usage.timelines.allSatisfy({ ServerEndpoint.validTimelineID($0.key) && $0.value > 0 }) else {
            throw ClientError.invalidResponse
        }
        return usage
    }

    /// One atomic assignment in the endpoint's timeline. The reply holds each message's complete new set.
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange] {
        let request = SmallJSON.request(endpoint.content(path: "/api/v1/messages/tags"), method: "POST", token: token,
                                        body: try TagJSON.assignmentBody(ids: ids, add: add, remove: remove))
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200, limit: TagJSON.assignmentLimit)
        let changes = try TagJSON.decode(TagAssignmentReply.self, from: data).changes
        let asked = Set(ids)
        guard Set(changes.map(\.id)).count == changes.count, changes.allSatisfy({ asked.contains($0.id) }) else {
            throw ClientError.invalidResponse
        }
        return changes
    }

    func copyTags(endpoint: ServerEndpoint, token: String, expectedRevision: String, from: String, to: String, ids: [String]) async throws -> TagCopyResult {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/tags/copy"), method: "POST", token: token,
                                        body: try TagJSON.copyBody(expectedRevision: expectedRevision, from: from, to: to, ids: ids))
        let result = try TagJSON.decode(TagCopyResult.self, from: try await SmallJSON.exchange(request, session: session, expecting: 200))
        guard result.created.allSatisfy({ $0.timelineID == to }), result.created.count + result.skipped.count <= ids.count else {
            throw ClientError.invalidResponse
        }
        return result
    }
}

// ---- Client state ------------------------------------------------------------------------------------

/// One message's tags and the tag-change sequence they are known as of. Zero: read without a mark.
nonisolated struct TagState: Equatable, Sendable {
    let ids: [String]
    let sequence: Int64
}

/// A tag on a set of messages: on all of them, on some, or on none.
nonisolated enum TagMark: Equatable, Sendable { case all, partial, absent }

/// Add or Edit. An edit is bound to the catalog revision it was opened on.
nonisolated struct TagEditor: Identifiable, Equatable, Sendable {
    let id = UUID()
    /// nil: Add tag.
    let target: TagInfo?
    let revision: String
    var name: String
    var color: TagColor
    var shared: Bool
    var error: String?
}

/// A destructive step waiting for consent, with the exact count the server reported.
nonisolated struct TagConfirm: Identifiable, Equatable, Sendable {
    nonisolated enum Kind: Equatable, Sendable { case keepOnlyHere(TagUpdate), delete }
    let id = UUID()
    let kind: Kind
    let tag: TagInfo
    let timeline: TimelineInfo
    let count: Int64
    let revision: String

    var isDelete: Bool { if case .delete = kind { return true }; return false }

    var title: String {
        isDelete ? "Delete tag “\(tag.name)”?" : "“\(tag.name)” will belong only to “\(timeline.name)”."
    }

    var message: String {
        if isDelete {
            return "It will be removed from \(TagJSON.messages(count))\(tag.shared ? ", in all timelines" : ""). The messages stay."
        }
        return count == 0 ? "No messages in other timelines use it."
            : "It will be removed from \(TagJSON.messages(count)) in other timelines. The messages stay."
    }
}

/// `Copy tags…`: this timeline's own tags into another timeline, bound to the reviewed revision.
nonisolated struct TagCopy: Identifiable, Equatable, Sendable {
    let id = UUID()
    let revision: String
    var target: String?
    var selected: Set<String>
    var error: String?
}

/// The open Tags screen. It belongs to the timeline it was opened in.
nonisolated struct TagsPanel: Identifiable, Equatable, Sendable {
    let id = UUID()
    let timeline: TimelineInfo
    var editor: TagEditor?
    var confirm: TagConfirm?
    var copy: TagCopy?
    var busy = false
    var notice: String?
    var error: String?
}

/// The single owner of tag state for the open timeline: the catalog, each message's tag set with its
/// sequence, the tag stream cursor and the Tags screen. Rows only carry what they were read with;
/// shown tags always come from here. A reset (timeline switch, new session, disconnect) drops
/// everything, and every reply is gated on the epoch and session it started in.
@MainActor @Observable final class TagStore {
    /// nil until read. A server without tags never has one.
    private(set) var catalog: TagCatalog?
    /// nil: not known yet. false: this server has no tags.
    private(set) var supported: Bool?
    private(set) var loading = false
    private(set) var error: String?
    private(set) var states: [String: TagState] = [:]
    /// The tag stream's exclusive cursor, from the chat's first snapshot. nil: the feed is not asked for tags.
    private(set) var cursor: Int64?
    /// Messages with an assignment in flight.
    private(set) var pending = Set<String>()
    /// The last unconfirmed assignment, by message ID or group key.
    private(set) var failures: [String: String] = [:]
    private(set) var panel: TagsPanel?

    @ObservationIgnored private var epoch = UUID()
    @ObservationIgnored private var catalogJob: Task<Void, Never>?
    /// The feed revision a catalog read was last started for. It is not read again on its own after a failure.
    @ObservationIgnored private var attempted: String?
    /// The catalog revision in which an unknown tag ID already caused one read.
    @ObservationIgnored private var unknownChecked: String?
    @ObservationIgnored private var writes: [UUID: Task<Void, Never>] = [:]
    @ObservationIgnored private var panelJob: Task<Void, Never>?

    static let changedElsewhere = "The tags changed on another device. Review them and try again."

    /// A Ferry-coded 4xx (other than 408) proves the server refused. Anything else may have been applied.
    static func failed(_ error: Error, refused: String, unknown: String) -> String {
        if let api = error as? FerryAPIError, !api.code.isEmpty, (400..<500).contains(api.status), api.status != 408 {
            return "\(refused): \(api.localizedDescription)"
        }
        return "\(unknown): \(AppModel.readable(error))"
    }

    func reset() {
        epoch = UUID()
        catalogJob?.cancel(); catalogJob = nil
        writes.values.forEach { $0.cancel() }; writes = [:]
        panelJob?.cancel(); panelJob = nil
        catalog = nil; supported = nil; loading = false; error = nil
        states = [:]; cursor = nil; pending = []; failures = [:]; panel = nil
        attempted = nil; unknownChecked = nil
    }

    // ---- Reading -----------------------------------------------------------------------------------

    func available(in timeline: String) -> [TagInfo] { catalog?.available(in: timeline) ?? [] }

    func ids(of message: MessagePayload) -> [String] { states[message.id]?.ids ?? message.tags }

    /// A row's pills: only tags available in the open timeline, in catalog order.
    func shown(_ message: MessagePayload, in timeline: String) -> [TagInfo] {
        let ids = Set(self.ids(of: message))
        return ids.isEmpty ? [] : available(in: timeline).filter { ids.contains($0.id) }
    }

    /// A group header: every tag any listed member carries.
    func union(_ members: [MessagePayload], in timeline: String) -> [TagInfo] {
        let ids = Set(members.flatMap { self.ids(of: $0) })
        return ids.isEmpty ? [] : available(in: timeline).filter { ids.contains($0.id) }
    }

    func mark(_ tag: String, members: [MessagePayload]) -> TagMark {
        let have = members.filter { ids(of: $0).contains(tag) }.count
        return have == 0 ? .absent : have == members.count ? .all : .partial
    }

    // ---- Sync --------------------------------------------------------------------------------------

    /// A history page. `initial` is the chat's first snapshot, which starts the tag stream at its mark.
    func noteSnapshot(_ snapshot: HistorySnapshot, initial: Bool, model: AppModel) {
        guard let mark = snapshot.next_tag_cursor, let revision = snapshot.tags_revision else {
            if initial { supported = false; cursor = nil }
            return
        }
        markSupported()
        if initial { advance(to: mark) }
        noteRevision(revision, model: model)
        absorb(snapshot.results.messages, mark: mark, model: model)
    }

    /// A forward page asked with `after_tag`. Its rows were read with its tag stream, so they are at least as new.
    func notePage(_ page: MessagesPage, model: AppModel) {
        guard page.hasTagStream, let revision = page.tagsRevision else { return }
        markSupported()
        noteRevision(revision, model: model)
        apply(page.tagChanges, model: model)
        absorb(page.messages + page.edits, mark: page.nextTagCursor, model: model)
        advance(to: page.nextTagCursor)
    }

    /// A server without paged history has no tags either: no catalog read, no Tags menu.
    func noteUnavailable() {
        if supported != false { supported = false }
        cursor = nil
    }

    // Unchanged polls must not invalidate every row that reads the store.
    private func markSupported() { if supported != true { supported = true } }
    private func advance(to mark: Int64) { if mark > (cursor ?? -1) { cursor = mark } }

    /// Rows as read. `mark` is the tag sequence they are at least as new as; zero when unknown,
    /// which never overrides a sequenced state.
    func absorb(_ rows: [MessagePayload], mark: Int64, model: AppModel) {
        guard !rows.isEmpty else { return }
        for row in rows where !model.isRecalled(row.id) { put(TagState(ids: row.tags, sequence: mark), for: row.id) }
        checkUnknown(rows.flatMap(\.tags), model: model)
    }

    func apply(_ changes: [TagChange], model: AppModel) {
        guard !changes.isEmpty else { return }
        for change in changes where !model.isRecalled(change.id) {
            put(TagState(ids: change.tags, sequence: change.sequence), for: change.id)
        }
        checkUnknown(changes.flatMap(\.tags), model: model)
    }

    /// Recalled messages leave with their tags.
    func forget(_ ids: Set<String>) {
        for id in ids {
            if states[id] != nil { states.removeValue(forKey: id) }
            if pending.contains(id) { pending.remove(id) }
            if failures[id] != nil { failures.removeValue(forKey: id) }
        }
    }

    private func put(_ state: TagState, for id: String) {
        if let known = states[id], known.sequence > state.sequence || known == state { return }
        states[id] = state
    }

    /// An ID missing from the cached catalog: read the catalog once for that revision.
    private func checkUnknown(_ ids: [String], model: AppModel) {
        guard let catalog, catalogJob == nil, unknownChecked != catalog.revision, !ids.isEmpty else { return }
        let known = Set(catalog.tags.map(\.id))
        guard ids.contains(where: { !known.contains($0) }) else { return }
        unknownChecked = catalog.revision
        loadCatalog(model: model)
    }

    /// The feed's catalog revision. A different one reads the catalog once.
    func noteRevision(_ revision: String, model: AppModel) {
        guard catalog?.revision != revision, attempted != revision, catalogJob == nil else { return }
        loadCatalog(model: model, for: revision)
    }

    /// One catalog read at a time. A failure is shown and not repeated on its own: a newer revision,
    /// opening the Tags screen or Retry reads again. An interrupted read may run again.
    func loadCatalog(model: AppModel, for revision: String? = nil) {
        guard catalogJob == nil, model.isActive, !model.localLock.locked, model.currentDevice != nil else { return }
        if let revision { attempted = revision }
        let started = epoch, session = model.sessionID
        loading = true
        catalogJob = Task {
            defer { if epoch == started { catalogJob = nil; loading = false } }
            do {
                let list = try await model.settingsRequest { try await $0.tags(endpoint: $1, token: $2) }
                guard epoch == started, model.sessionID == session else { return }
                if catalog != list { catalog = list }
                markSupported()
                if error != nil { error = nil }
            } catch {
                guard epoch == started else { return }
                if AppModel.cancelled(error) || model.sessionID != session { attempted = nil; return }
                if (error as? FerryAPIError)?.status == 404 { supported = false; catalog = nil; self.error = nil }
                else { self.error = "Could not load tags: \(AppModel.readable(error))" }
            }
        }
    }

    // ---- Applying ----------------------------------------------------------------------------------

    /// One atomic request per tap. A tag every member has comes off all of them; otherwise it goes on
    /// the members that lack it. Only tags available in the open timeline can be applied.
    func toggle(_ tag: TagInfo, members: [MessagePayload], key: String, model: AppModel,
                isCurrent: @escaping @MainActor () -> Bool = { true }) {
        guard isCurrent(), let catalog, catalog.available(in: model.timeline.id).contains(where: { $0.id == tag.id }),
              !members.isEmpty, members.count <= TagJSON.maxMessages, model.featureEnabled("ferry.display.tags"), model.isActive, !model.localLock.locked, model.currentDevice != nil,
              !members.contains(where: { pending.contains($0.id) || model.isRecalled($0.id) || model.retracting.contains($0.id) }) else { return }
        let removing = mark(tag.id, members: members) == .all
        let ids = members.filter { removing || !self.ids(of: $0).contains(tag.id) }.map(\.id)
        let add = removing ? [] : [tag.id], remove = removing ? [tag.id] : []
        let started = epoch, session = model.sessionID, write = UUID()
        pending.formUnion(ids)
        if failures[key] != nil { failures.removeValue(forKey: key) }
        writes[write] = Task {
            defer { if epoch == started { pending.subtract(ids); writes.removeValue(forKey: write) } }
            do {
                guard !Task.isCancelled, isCurrent(), model.featureEnabled("ferry.display.tags") else { return }
                let changes = try await model.settingsRequest {
                    guard isCurrent(), model.featureEnabled("ferry.display.tags") else { throw CancellationError() }
                    return try await $0.setMessageTags(endpoint: $1, token: $2, ids: ids, add: add, remove: remove)
                }
                guard epoch == started, model.sessionID == session else { return }
                apply(changes, model: model)
            } catch {
                guard epoch == started, model.sessionID == session else { return }
                // A lost reply may follow a committed change: the tag stream reports what holds.
                failures[key] = Self.failed(error, refused: "Could not change tags", unknown: "Tags not confirmed")
                if (error as? FerryAPIError)?.code == "tag_not_allowed" { refresh(model: model) }
            }
        }
    }

    // ---- Tags screen -------------------------------------------------------------------------------

    func open(model: AppModel) {
        guard model.featureEnabled("ferry.display.tags"), model.isActive, !model.localLock.locked, model.currentDevice != nil, panel == nil else { return }
        panel = TagsPanel(timeline: model.timeline)
        refresh(model: model)
        model.loadTimelines()
    }

    /// On open, on return to the screen, after a write and on Retry: the catalog, whatever revision the chat last saw.
    func refresh(model: AppModel) {
        attempted = nil
        loadCatalog(model: model)
    }

    /// A write in flight reports its outcome first.
    func closePanel() {
        guard panel?.busy != true else { return }
        panelJob?.cancel(); panelJob = nil
        panel = nil
    }

    /// A lock or a new session: nothing from the Tags screen survives; a late reply is dropped.
    func dropPanel() {
        panelJob?.cancel(); panelJob = nil
        panel = nil
    }

    /// A confirmation never survives leaving the app.
    func leaveConfirmation() { if panel?.busy != true, panel?.confirm != nil { panel?.confirm = nil } }

    func openEditor(_ target: TagInfo?) {
        guard let panel, !panel.busy, let catalog else { return }
        if let target, !catalog.available(in: panel.timeline.id).contains(where: { $0.id == target.id }) { return }
        self.panel?.notice = nil; self.panel?.error = nil
        self.panel?.editor = TagEditor(target: target, revision: catalog.revision, name: target?.name ?? "",
                                       color: target?.color ?? .gray, shared: target?.shared ?? true)
    }

    func updateEditor(_ change: (inout TagEditor) -> Void) {
        guard panel?.busy != true, var editor = panel?.editor else { return }
        change(&editor)
        editor.error = nil
        panel?.editor = editor
    }

    func closeEditor() {
        guard panel?.busy != true, panel?.editor != nil else { return }
        panel?.editor = nil; panel?.confirm = nil
    }

    /// Add posts at once. An edit that stops sharing first counts the messages outside this timeline
    /// and waits for `Keep only here`; any other edit is sent directly against the reviewed revision.
    func saveEditor(model: AppModel) {
        guard let panel, !panel.busy, let editor = panel.editor, model.timeline.id == panel.timeline.id else { return }
        if let problem = TagJSON.nameProblem(editor.name) { self.panel?.editor?.error = problem; return }
        let here = panel.timeline, name = TagJSON.trimmed(editor.name)
        guard let target = editor.target else {
            let draft = TagDraft(name: name, color: editor.color, timelineID: editor.shared ? nil : here.id)
            runPanel(model: model, failure: { Self.failed($0, refused: "Could not add “\(name)”", unknown: "Adding “\(name)” not confirmed") }) { [self] live in
                let tag = try await model.settingsRequest {
                    guard model.featureEnabled("ferry.display.tags") else { throw CancellationError() }
                    return try await $0.createTag(endpoint: $1, token: $2, draft: draft)
                }
                guard live() else { return }
                self.panel?.editor = nil
                self.panel?.notice = "Added “\(tag.name)”."
                refresh(model: model)
            }
            return
        }
        var update = TagUpdate()
        if name != target.name { update.name = name }
        if editor.color != target.color { update.color = editor.color }
        if target.shared && !editor.shared { update.scope = .keepOnly(here.id) }
        else if !target.shared && editor.shared { update.scope = .shareAll }
        guard !update.isEmpty else { self.panel?.editor = nil; return }
        guard update.scope == .keepOnly(here.id) else {
            patch(target, update: update, revision: editor.revision, model: model)
            return
        }
        runPanel(model: model, failure: { "Could not count the messages with “\(target.name)”: \(AppModel.readable($0))" }) { [self] live in
            let usage = try await model.settingsRequest { try await $0.tagUsage(endpoint: $1, token: $2, id: target.id) }
            guard live() else { return }
            self.panel?.confirm = TagConfirm(kind: .keepOnlyHere(update), tag: target, timeline: here,
                                             count: usage.outside(here.id), revision: editor.revision)
        }
    }

    private func patch(_ target: TagInfo, update: TagUpdate, revision: String, model: AppModel) {
        runPanel(model: model, failure: { Self.failed($0, refused: "Could not save “\(target.name)”", unknown: "Saving “\(target.name)” not confirmed") }) { [self] live in
            let saved = try await model.settingsRequest {
                guard model.featureEnabled("ferry.display.tags") else { throw CancellationError() }
                    return try await $0.updateTag(endpoint: $1, token: $2, id: target.id, update: update, expectedRevision: revision)
            }
            guard live() else { return }
            self.panel?.editor = nil; self.panel?.confirm = nil
            self.panel?.notice = "Saved “\(saved.tag.name)”."
                + (saved.removed > 0 ? " Removed it from \(TagJSON.messages(saved.removed)) in other timelines." : "")
            refresh(model: model)
        }
    }

    /// Count first; the confirmation names that exact number.
    func requestDelete(_ tag: TagInfo, model: AppModel) {
        guard let panel, !panel.busy, let catalog, catalog.available(in: panel.timeline.id).contains(where: { $0.id == tag.id }) else { return }
        let revision = catalog.revision, here = panel.timeline
        self.panel?.notice = nil; self.panel?.error = nil
        runPanel(model: model, failure: { "Could not count the messages with “\(tag.name)”: \(AppModel.readable($0))" }) { [self] live in
            let usage = try await model.settingsRequest { try await $0.tagUsage(endpoint: $1, token: $2, id: tag.id) }
            guard live() else { return }
            self.panel?.confirm = TagConfirm(kind: .delete, tag: tag, timeline: here, count: usage.total, revision: revision)
        }
    }

    func cancelConfirm() { if panel?.busy != true { panel?.confirm = nil } }

    func confirm(model: AppModel) {
        guard let panel, !panel.busy, let confirm = panel.confirm, model.timeline.id == confirm.timeline.id else { return }
        self.panel?.confirm = nil
        switch confirm.kind {
        case .keepOnlyHere(let update): patch(confirm.tag, update: update, revision: confirm.revision, model: model)
        case .delete:
            let tag = confirm.tag
            runPanel(model: model, failure: { Self.failed($0, refused: "Could not delete “\(tag.name)”", unknown: "Deleting “\(tag.name)” not confirmed") }) { [self] live in
                let removed = try await model.settingsRequest {
                    guard model.featureEnabled("ferry.display.tags") else { throw CancellationError() }
                    return try await $0.deleteTag(endpoint: $1, token: $2, id: tag.id, expectedRevision: confirm.revision)
                }
                guard live() else { return }
                self.panel?.notice = "Deleted “\(tag.name)”." + (removed > 0 ? " Removed it from \(TagJSON.messages(removed))." : "")
                refresh(model: model)
            }
        }
    }

    func openCopy(model: AppModel) {
        guard let panel, !panel.busy, let catalog else { return }
        let own = catalog.tags.filter { $0.timelineID == panel.timeline.id }
        guard !own.isEmpty else { return }
        self.panel?.notice = nil; self.panel?.error = nil
        self.panel?.copy = TagCopy(revision: catalog.revision, target: model.timelines.first(where: { $0.id != panel.timeline.id })?.id,
                                   selected: Set(own.map(\.id)))
    }

    func chooseCopyTarget(_ id: String?) {
        guard panel?.busy != true, panel?.copy != nil else { return }
        panel?.copy?.target = id; panel?.copy?.error = nil
    }

    func toggleCopy(_ id: String) {
        guard panel?.busy != true, var copy = panel?.copy else { return }
        if copy.selected.contains(id) { copy.selected.remove(id) } else { copy.selected.insert(id) }
        copy.error = nil
        panel?.copy = copy
    }

    func closeCopy() {
        guard panel?.busy != true, panel?.copy != nil else { return }
        panel?.copy = nil
    }

    func confirmCopy(model: AppModel) {
        guard let panel, !panel.busy, let copy = panel.copy, let catalog, let target = copy.target,
              let destination = model.timelines.first(where: { $0.id == target }), target != panel.timeline.id,
              model.timeline.id == panel.timeline.id else { return }
        let from = panel.timeline.id
        let ids = catalog.tags.filter { $0.timelineID == from && copy.selected.contains($0.id) }.map(\.id)
        guard !ids.isEmpty else { return }
        runPanel(model: model, failure: { Self.failed($0, refused: "Could not copy the tags", unknown: "Copy not confirmed") }) { [self] live in
            let result = try await model.settingsRequest {
                guard model.featureEnabled("ferry.display.tags") else { throw CancellationError() }
                    return try await $0.copyTags(endpoint: $1, token: $2, expectedRevision: copy.revision, from: from, to: target, ids: ids)
            }
            guard live() else { return }
            self.panel?.copy = nil
            self.panel?.notice = "Copied \(TagJSON.tagCount(result.created.count)) to “\(destination.name)”."
                + (result.skipped.isEmpty ? "" : " Skipped \(result.skipped.count) already there.")
            refresh(model: model)
        }
    }

    /// One screen request at a time. A reply for a closed screen, another timeline or an ended session is dropped.
    /// A stale revision closes the form: the user reviews the current catalog before trying again.
    private func runPanel(model: AppModel, failure: @escaping @MainActor (Error) -> String,
                          work: @escaping @MainActor (_ live: @escaping @MainActor () -> Bool) async throws -> Void) {
        guard model.featureEnabled("ferry.display.tags"), let panel, !panel.busy else { return }
        let started = epoch, session = model.sessionID, screen = panel.id
        self.panel?.busy = true
        panelJob = Task {
            let live: @MainActor () -> Bool = { [self] in epoch == started && model.sessionID == session && self.panel?.id == screen && model.featureEnabled("ferry.display.tags") }
            do {
                guard !Task.isCancelled, live() else { return }
                try await work(live)
            } catch {
                if live() {
                    if (error as? FerryAPIError)?.code == "tags_changed" {
                        self.panel?.editor = nil; self.panel?.copy = nil; self.panel?.confirm = nil
                        self.panel?.error = Self.changedElsewhere
                    } else if self.panel?.copy != nil {
                        self.panel?.copy?.error = failure(error)
                    } else if self.panel?.editor != nil {
                        self.panel?.editor?.error = failure(error)
                    } else {
                        self.panel?.error = failure(error)
                    }
                    refresh(model: model)
                }
            }
            guard epoch == started, self.panel?.id == screen else { return }
            self.panel?.busy = false
            panelJob = nil
        }
    }
}
