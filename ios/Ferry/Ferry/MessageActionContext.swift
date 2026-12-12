import Foundation

/// A browsing surface owns its loaded originals. An old menu or selection must never fall back to
/// the chat's copy of an ID after a query change, or add unseen siblings from a file group.
nonisolated struct MessageActionContext {
    let id: UUID
    let session: UUID
    let current: @MainActor () -> Bool
    let shown: @MainActor () -> [MessagePayload]

    @MainActor func isCurrent(in model: AppModel) -> Bool {
        session == model.sessionID && current()
    }

    @MainActor func rows(in model: AppModel) -> [MessagePayload] {
        guard isCurrent(in: model) else { return [] }
        return shown().compactMap { model.currentHistoryRow($0) }
    }

    @MainActor func contains(_ message: MessagePayload, in model: AppModel) -> Bool {
        rows(in: model).contains { MessageForwardCopy.matchesSource($0, original: message) }
    }
}

/// Delete confirms a set of original IDs and the selection that presented it, never a later selection.
nonisolated struct MessageRecallReview: Equatable {
    let selection: UUID
    let ids: Set<String>
}
