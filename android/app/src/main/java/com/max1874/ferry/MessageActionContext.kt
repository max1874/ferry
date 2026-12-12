package com.max1874.ferry

/** A list opening, not a cache: results from another query or timeline cannot authorize an action. */
data class MessageActionContext(
    val origin: String,
    val device: String?,
    val timeline: String,
    val surface: PreviewSurface,
    val query: SearchQuery?,
    val revision: Long,
)

internal val FerryUiState.messageActionContext: MessageActionContext
    get() = MessageActionContext(serverAddress, currentDevice?.id, timelineId,
        when { viewingFavorites -> PreviewSurface.Favorites; search != null -> PreviewSurface.Search; else -> PreviewSurface.Timeline },
        search?.query.takeUnless { viewingFavorites }, messageActionRevision)

/** Only originals represented by this list, including its already loaded pages, are eligible. */
internal val FerryUiState.visibleActionMessages: List<FerryMessage>
    get() = when {
        viewingFavorites -> favoriteRows
        search != null -> search.hits
        else -> messages
    }

internal fun FerryUiState.admitsMessageAction(message: FerryMessage, context: MessageActionContext): Boolean =
    context == messageActionContext && visibleActionMessages.any { it.id == message.id && forwardSourceMatches(message, it) }

internal val FerryUiState.canStartMessageSelection: Boolean
    get() = !locked && currentDevice != null && visibleActionMessages.isNotEmpty() && recalling.isEmpty() &&
        bulkRecall == null && edit == null && forward == null && group?.busy != true && serverChange == null &&
        access == null && devices == null && tagsPanel == null && !isSending && !preparingFile && search?.locating == null

/** Keep the mode and acknowledged progress even when the last selected result leaves the list. */
internal fun FerryUiState.reconcileMessageSelection(): FerryUiState {
    val batch = bulkRecall ?: return this
    if (batch.context != messageActionContext) return copy(bulkRecall = null)
    val visible = visibleActionMessages.mapTo(HashSet()) { it.id }
    val removed = batch.selectedIds - visible
    if (removed.isEmpty()) return this
    return copy(bulkRecall = batch.withoutPendingActionTargets(removed).copy(selectedIds = batch.selectedIds - removed,
        failures = batch.failures - removed,
        skippedIds = if (batch.attemptSize > 0) batch.skippedIds + removed else batch.skippedIds,
        phase = if (batch.phase == BulkRecallPhase.CONFIRMING) BulkRecallPhase.SELECTING else batch.phase,
        notice = if (batch.phase == BulkRecallPhase.CONFIRMING) "Results changed. Review the selection before deleting." else batch.notice))
}

/** A disappearing target cannot remain a retry; a later real ACK may still confirm its submitted write. */
internal fun BulkRecall.withoutPendingActionTargets(removed: Set<String>): BulkRecall = copy(
    favoriteAttempt = favoriteAttempt?.let { attempt -> attempt.copy(
        remaining = attempt.remaining - removed, failures = attempt.failures - removed,
        skipped = attempt.skipped + (attempt.remaining intersect removed)) },
    tagAttempt = tagAttempt?.let { attempt -> attempt.copy(
        remaining = attempt.remaining - removed, failures = attempt.failures - removed,
        skipped = attempt.skipped + (attempt.remaining intersect removed)) },
)

/** A submitted write may finish, but an old menu/confirmation cannot authorize the next write. */
internal fun FerryUiState.retireMessageActions(): FerryUiState = copy(
    messageActionRevision = messageActionRevision + 1,
    bulkRecall = null,
    group = null,
    selectText = null,
    downloadAsk = null,
    forward = forward?.takeIf { it.busy || it.unknown || it.complete }?.let {
        if (it.busy) it.copy(stopping = true) else it
    },
)
