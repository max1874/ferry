package com.max1874.ferry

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
