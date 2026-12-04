import Foundation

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
