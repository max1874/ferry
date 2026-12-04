package com.max1874.ferry

/** One explicit submission. Pending or unknown work owns its feedback until settled or abandoned. */
data class AgentSubmission(
    val id: String,
    val busy: Boolean = true,
    /** The outcome may already have run. Check the receipt; never resend. */
    val unknown: Boolean = false,
    val draft: String? = null,
    val draftRevision: Long = -1,
    /** The reply message whose one-shot menu this choice consumed. */
    val menu: String? = null,
    val media: Boolean = false,
    /** The reply this prompt quotes; cleared once the receipt confirms the turn. */
    val reply: PendingReply? = null,
)

/** A file turn: every original is shared on Ferry first, then one prompt names their acknowledged IDs in order. */
data class AgentMedia(val ids: List<String> = emptyList(), val total: Int, val batch: String?, val revision: String,
                      val uploadUnknown: Boolean = false, val bytes: Long = 0, val captionRevision: Long = -1, val inFlight: String? = null)

data class AgentReceiptView(val id: String, val number: Int, val state: String?, val unavailable: Boolean = false,
                            val remaining: Int = 12, val checking: Boolean = false) {
    val label: String get() = when {
        unavailable -> "Receipt unavailable" + (state?.let { " · last reported: ${stateLabel(it)}" } ?: "")
        state == null -> "Receipt unavailable"
        else -> stateLabel(state) + if ((state == "queued" || state == "claimed") && remaining == 0 && !checking) " · auto-check paused" else ""
    }
    companion object {
        fun stateLabel(state: String) = when (state) {
            "queued" -> "Queued"; "claimed" -> "Working"; "completed" -> "Completed"; "failed" -> "Failed"
            "cancelled" -> "Cancelled"; else -> "Outcome unknown · do not resend"
        }
    }
}

/** A reply menu as first shown: hidden once the binding revision changes or a new version arrives. */
data class ShownMenu(val version: Long, val revision: String)

data class AgentPanel(
    /** The binding as last read in the managed timeline. Readiness comes only from here. */
    val status: LocalAiStatus? = null,
    val statusError: String? = null,
    val pending: AgentSubmission? = null,
    val media: AgentMedia? = null,
    val feedback: String? = null,
    val receipts: List<AgentReceiptView> = emptyList(), // newest first, at most four
    val selected: String? = null,
    val used: Set<String> = emptySet(),
    val menus: Map<String, ShownMenu> = emptyMap(),
    val progress: AgentProgress = AgentProgress(),
)

/** Whether a reply menu may be offered now: same binding revision as when first shown, and the same version. */
internal fun FerryUiState.menuLive(message: FerryMessage): Boolean {
    val status = agentStatus ?: return false
    val shown = agent.menus[message.id] ?: return false
    return message.agent && message.replyMarkup != null && status.canOperate && shown.version == message.version && shown.revision == status.revision
}

/** The composer's status line in the managed timeline, from the binding alone. */
internal fun FerryUiState.agentStatusLine(): String? {
    if (!timelineProtected) return null
    agent.statusError?.let { return it }
    val status = agentStatus ?: return "Checking AI compatibility…"
    if (!status.enabled) return "AI compatibility is off."
    if ((files.isNotEmpty() || agent.media != null) && status.online && status.canOperate) return if (status.mediaVersion == 1)
        "Send shares the selected files on Ferry and submits them together with the optional caption to the connector."
        else "This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry."
    if (status.online && status.canOperate) return null
    return "Connector ${if (status.online) "online" else "offline"}" +
        (if (!status.canOperate) " · This device cannot submit turns." else if (!status.online) " · Start your connector to send." else "")
}
