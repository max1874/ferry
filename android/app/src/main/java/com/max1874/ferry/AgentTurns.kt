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
                      val uploadUnknown: Boolean = false)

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
    /** Live connector progress as last read; a display only. */
    val progress: AgentProgress = AgentProgress(),
)

internal object AgentCommands {
    private val sessions = Regex("^(?:active|archived|(?:page )?[1-9][0-9]{0,2}|[a-zA-Z0-9-]{8,80})$")
    private val name = Regex("^[^\\p{IsWhite_Space}\\p{Cc}]+(?: +[^\\p{IsWhite_Space}\\p{Cc}]+)*$")
    private val model = Regex("^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$")
    private val thinking = Regex("^(?:off|minimal|low|medium|high|xhigh|max)$")
    private val stem = Regex("^/[a-z0-9_]*$")

    /** The public catalogue. Ticket verbs belong only to registered reply buttons. */
    fun catalogue(status: LocalAiStatus?): List<AiCommand> = status?.commands.orEmpty().filter { it.command != "/pick" && it.command != "/view" }

    /** Completion is not a second composer: never replace a sentence or multiline draft. */
    fun matches(status: LocalAiStatus?, draft: String): List<AiCommand> =
        if (draft.isEmpty() || stem.matches(draft)) catalogue(status).filter { it.command.startsWith(draft) } else emptyList()

    /** Only the public single-line wire forms. Never rewrite a draft or resolve an argument locally. */
    fun isCommand(status: LocalAiStatus?, text: String): Boolean {
        if (!text.startsWith("/")) return false
        val entries = catalogue(status)
        val space = text.indexOf(' ')
        val head = if (space < 0) text else text.substring(0, space)
        if (entries.none { it.command == head }) return false
        if (space < 0) return true
        val arg = text.substring(space + 1)
        return when (head) {
            "/sessions" -> sessions.matches(arg)
            "/name" -> arg.length <= 80 && name.matches(arg) && arg.toByteArray().size <= 80
            "/model" -> model.matches(arg)
            "/thinking" -> thinking.matches(arg)
            "/queue" -> arg == "clear" && entries.any { it.command == "/next" }
            else -> false
        }
    }
}

enum class TimelineEdit { Add, Rename, Remove }

data class TimelineEditor(val mode: TimelineEdit, val busy: Boolean = false, val error: String? = null,
                          val detail: TimelineDetail? = null, val message: String? = null)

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
