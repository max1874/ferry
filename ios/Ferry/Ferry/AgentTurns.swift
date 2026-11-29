import Foundation

/// One explicit submission. Pending or unknown work owns its feedback until settled or abandoned.
struct AgentSubmission {
    /// The request ID. Empty while a file turn is still sharing its originals.
    let id: String
    var busy = true
    /// The outcome may already have run. Check the receipt; never resend.
    var unknown = false
    /// The draft this turn came from. Admission clears it only if unchanged since Send.
    var draft: String?
    var draftRevision: UInt64 = 0
    /// The reply message whose one-shot menu this choice consumed.
    var menu: String?
    var media = false
    /// The original this prompt replies to; admission clears the pending reply only if it still names it.
    var reply: String?
}

/// A file turn: every original is shared on Ferry first, then one prompt names their acknowledged IDs in order.
struct AgentMedia {
    var ids: [String] = []
    /// Bytes of the acknowledged originals. The whole set stays within the media v1 limits.
    var bytes: Int64 = 0
    var total: Int
    let batch: String?
    /// The binding revision the set started under. A change blocks the set.
    let revision: String
    /// The draft revision at the latest Send, so a discard clears only an unchanged caption.
    var captionRevision: UInt64
    var uploadUnknown = false
    /// The original whose upload acknowledgement is still awaited.
    var inFlight: String?
}

struct AgentReceiptView {
    let id: String
    let number: Int
    var state: String
    var unavailable = false
    var remaining = 12
    var checking = false

    var running: Bool { state == "queued" || state == "claimed" }
    /// A failed read never changes the reported outcome; it only marks the receipt unavailable.
    var problem: Bool { unavailable || ["failed", "cancelled", "unknown"].contains(state) }
    var label: String {
        if unavailable { return "Receipt unavailable · last reported: " + Self.stateLabel(state) }
        return Self.stateLabel(state) + (running && remaining == 0 && !checking ? " · auto-check paused" : "")
    }

    static func stateLabel(_ state: String) -> String {
        switch state {
        case "queued": "Queued"
        case "claimed": "Working"
        case "completed": "Completed"
        case "failed": "Failed"
        case "cancelled": "Cancelled"
        default: "Outcome unknown · do not resend"
        }
    }
}

/// A reply menu as first shown: hidden once the binding revision changes or a new version arrives.
struct ShownMenu {
    let version: Int64
    let revision: String
}

struct AgentPanel {
    /// The binding as last read in the managed timeline. Readiness comes only from here.
    var status: LocalAIStatus?
    var statusError: String?
    var pending: AgentSubmission?
    var media: AgentMedia?
    var feedback: String?
    /// Newest first, at most four.
    var receipts: [AgentReceiptView] = []
    var selected: String?
    /// Reply messages whose menu one choice already fenced.
    var used: Set<String> = []
    var menus: [String: ShownMenu] = [:]
    /// Turns the connector is still working on, in server order: a display, never a message or receipt.
    var progress: [AgentProgressTurn] = []
    /// Reply message ID -> the work that led to it, oldest first, at most `AgentActivity.keep`.
    var activity: [String: AgentActivitySummary] = [:]
    var activityOrder: [String] = []
}

nonisolated enum AgentCommands {
    /// The public catalogue. Ticket verbs belong only to registered reply buttons.
    static func catalogue(_ status: LocalAIStatus?) -> [AICommand] {
        (status?.commands ?? []).filter { $0.command != "/pick" && $0.command != "/view" }
    }

    /// Completion is not a second composer: never replace a sentence or a multiline draft.
    static func matches(_ status: LocalAIStatus?, draft: String) -> [AICommand] {
        guard draft.isEmpty || draft.wholeMatch(of: /\/[a-z0-9_]*/) != nil else { return [] }
        return catalogue(status).filter { $0.command.hasPrefix(draft) }
    }

    /// Only the public single-line wire forms. Never rewrite a draft or resolve an argument locally.
    static func isCommand(_ status: LocalAIStatus?, _ text: String) -> Bool {
        guard text.hasPrefix("/") else { return false }
        let entries = catalogue(status)
        let space = text.firstIndex(of: " ")
        let head = String(text[..<(space ?? text.endIndex)])
        guard entries.contains(where: { $0.command == head }) else { return false }
        guard let space else { return true }
        let arg = String(text[text.index(after: space)...])
        switch head {
        case "/sessions":
            return arg.wholeMatch(of: #/active|archived|(?:page )?[1-9][0-9]{0,2}|[a-zA-Z0-9-]{8,80}/#) != nil
        case "/name":
            // Code points, as on the server: a combining mark is not part of the space before it.
            let words = #/[^\p{White_Space}\p{Cc}]+(?: +[^\p{White_Space}\p{Cc}]+)*/#
            return arg.utf8.count <= 80 && arg.wholeMatch(of: words.matchingSemantics(.unicodeScalar)) != nil
        case "/model":
            return arg.wholeMatch(of: #/[A-Za-z0-9][A-Za-z0-9._:\/-]{0,127}/#) != nil
        case "/thinking":
            return arg.wholeMatch(of: /off|minimal|low|medium|high|xhigh|max/) != nil
        case "/queue":
            // Only the expanded catalogue has /next. Legacy /queue takes no argument.
            return arg == "clear" && entries.contains { $0.command == "/next" }
        default:
            return false // /settings and other bare commands use server menus.
        }
    }
}

/// Derived from the agent panel and the composer; the single source of state stays in `AppModel`.
extension AppModel {
    static let noFileTurns = "This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry."

    /// The binding for the open managed timeline, never another timeline's.
    var agentStatus: LocalAIStatus? {
        guard timeline.protected, let status = agent.status, status.timelineID == timeline.id else { return nil }
        return status
    }

    var agentReady: Bool {
        guard let status = agentStatus else { return false }
        return status.enabled && status.canOperate && status.online && phase == .connected && timelineBefore != nil
            && !voice.busy && !camera.busy
    }

    /// A reply choice needs a ready connector, nothing pending and an empty composer.
    var agentChoiceReady: Bool {
        agentReady && agent.pending == nil && agent.media == nil && draft.isEmpty && files.isEmpty && !isSending
    }

    var agentFiles: Bool { agentStatus?.mediaVersion == 1 }

    /// Why the managed timeline refuses new files now; nil when they may be queued (and everywhere else).
    var agentFileRefusal: String? {
        guard timeline.protected else { return nil }
        if !agentFiles { return Self.noFileTurns }
        if agent.pending != nil || agent.media?.uploadUnknown == true { return "Wait for the current turn to settle. No files added." }
        return nil
    }

    var agentFilesAllowed: Bool { agentFileRefusal == nil }

    var agentCanSend: Bool {
        guard agentReady, agent.pending == nil, agent.media?.uploadUnknown != true else { return false }
        if files.isEmpty && agent.media == nil { return !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        return agentFiles
    }

    /// A slash draft that is not an advertised command goes to the connector as literal text.
    var agentLiteralSend: Bool {
        timeline.protected && files.isEmpty && agent.media == nil && draft.hasPrefix("/") && !AgentCommands.isCommand(agentStatus, draft)
    }

    /// In the managed timeline the field is the prompt, or the optional caption of a file turn.
    var agentHint: String {
        guard timeline.protected else { return "Send to other devices" }
        return !files.isEmpty || agent.media != nil ? "Optional caption" : "Message the AI connector"
    }

    /// The composer's status line in the managed timeline, from the binding alone.
    var agentStatusLine: String? {
        guard timeline.protected else { return nil }
        if let error = agent.statusError { return error }
        guard let status = agentStatus else { return "Checking AI compatibility…" }
        if !status.enabled { return "AI compatibility is off." }
        if (!files.isEmpty || agent.media != nil) && status.online && status.canOperate {
            return status.mediaVersion == 1
                ? "Send shares the selected files on Ferry and submits them together with the optional caption to the connector."
                : Self.noFileTurns
        }
        if status.online && status.canOperate { return nil }
        return "Connector \(status.online ? "online" : "offline")"
            + (!status.canOperate ? " · This device cannot submit turns." : !status.online ? " · Start your connector to send." : "")
    }

    /// Whether a reply menu may be offered now: same binding revision as when first shown, and the same version.
    func menuLive(_ message: MessagePayload) -> Bool {
        guard let status = agentStatus, let shown = agent.menus[message.id], message.agent, message.replyMarkup != nil else { return false }
        return status.canOperate && shown.version == message.editSequence && shown.revision == status.revision
    }

    /// The chat's reply buttons for a connector result, while its menu is live.
    func replyMenu(for message: MessagePayload) -> ReplyMenu? {
        guard let rows = message.replyMarkup, menuLive(message) else { return nil }
        return ReplyMenu(rows: rows, enabled: agentChoiceReady && !agent.used.contains(message.id)) { choice in
            _ = self.chooseReply(message, choice)
        }
    }
}
