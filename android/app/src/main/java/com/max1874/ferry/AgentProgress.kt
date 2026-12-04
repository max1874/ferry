package com.max1874.ferry

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** One block of a connector's live snapshot. A display only, never a message, receipt or source of authority. */
sealed interface ProgressBlock {
    data class Thinking(val text: String) : ProgressBlock
    data class Prose(val text: String) : ProgressBlock
    data class Tool(val name: String, val input: String, val output: String?, val status: String) : ProgressBlock {
        /** The collapsed row's one-line input, bounded like the Web. */
        val line: String get() = input.replace(Regex("\\s+"), " ").trim().take(240)
    }
}

data class ProgressTurn(val source: String, val working: Boolean, val messageId: String?, val sequence: Long, val blocks: List<ProgressBlock>)
data class ProgressView(val epoch: String, val revision: Long, val turns: List<ProgressTurn>)

/** The settled work under a reply: everything but its final prose, which the reply already shows. */
data class AgentActivity(val blocks: List<ProgressBlock>, val label: String)

internal fun agentActivity(blocks: List<ProgressBlock>): AgentActivity? {
    val kept = if (blocks.lastOrNull() is ProgressBlock.Prose) blocks.dropLast(1) else blocks
    if (kept.isEmpty()) return null
    val tools = kept.count { it is ProgressBlock.Tool }
    val detail = if (tools > 0) "$tools ${if (tools == 1) "tool" else "tools"}" else if (kept.any { it is ProgressBlock.Thinking }) "Thinking" else "Notes"
    return AgentActivity(kept, "Activity · $detail")
}

/**
 * The Agent timeline's progress as last read: the working turns in server order, and the Activity of completed
 * turns by reply message ID (newest last, at most [KEEP]). Tab-local, as on the Web: reset with the timeline.
 * [waiting] holds, for an Activity whose reply the chat has not shown yet, the time it is dropped
 * ([PENDING_MS] after it was kept, the Web's AGENT_PROGRESS_PENDING_MS); once its reply is seen it stays.
 */
data class AgentProgress(val working: List<ProgressTurn> = emptyList(), val activity: Map<String, AgentActivity> = emptyMap(),
                         val waiting: Map<String, Long> = emptyMap()) {
    /** [shown]: whether the chat has this reply. [arrived]: a completed turn whose reply the chat lacks, so read it now. */
    data class Update(val progress: AgentProgress, val arrived: Boolean)

    fun apply(view: ProgressView, now: Long = 0L, shown: (String) -> Boolean = { true }): Update {
        var kept = activity
        var pending = waiting
        var arrived = false
        for (turn in view.turns) {
            val id = turn.messageId
            if (turn.working || id == null || kept.containsKey(id)) continue
            agentActivity(turn.blocks)?.let { kept = kept + (id to it); pending = pending + (id to now + PENDING_MS) }
            arrived = arrived || !shown(id)
        }
        return Update(AgentProgress(view.turns.filter { it.working }, kept, pending).settle(now, shown), arrived)
    }

    /** The Web's settle(): a reply now shown keeps its Activity; one still missing after its deadline drops it; then the cap. */
    fun settle(now: Long, shown: (String) -> Boolean): AgentProgress {
        var kept = activity
        val pending = waiting.filter { (id, deadline) ->
            when {
                shown(id) -> false
                now > deadline -> { kept = kept - id; false }
                else -> true
            }
        }.toMutableMap()
        if (kept.size > KEEP) kept = kept.entries.drop(kept.size - KEEP).associate { it.key to it.value }
        pending.keys.retainAll(kept.keys)
        return AgentProgress(working, kept, pending)
    }

    /** A failed or unknown read: never leave a stale "Working…" on screen. */
    fun unknown(): AgentProgress = copy(working = emptyList())

    companion object { const val KEEP = 32; const val PENDING_MS = 60_000L }
}

/** The Web's retry delay after a failed progress read: 2 s, doubling, at most 30 s. */
internal fun progressBackoff(previous: Long): Long = minOf(if (previous > 0) previous * 2 else 2_000L, 30_000L)

internal object AgentProgressJson {
    private val hex = Regex("^[a-f0-9]{32}$")

    /** Strict, as the Web's validAgentProgress: any malformed part rejects the whole answer. */
    fun view(bytes: ByteArray): ProgressView = try {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        val epoch = root.get("epoch") as? String ?: fail()
        val revision = integer(root.get("revision"))
        val turns = root.get("turns") as? JSONArray ?: fail()
        if (!hex.matches(epoch) || revision < 0 || turns.length() > 64) fail()
        ProgressView(epoch, revision, List(turns.length()) { turn(turns.get(it) as? JSONObject ?: fail()) })
    } catch (error: FerryProtocolException) { throw error } catch (error: Exception) { fail() }

    private fun turn(value: JSONObject): ProgressTurn {
        val source = value.get("source") as? String ?: fail()
        val sequence = integer(value.get("sequence"))
        val blocks = value.get("blocks") as? JSONArray ?: fail()
        if (!hex.matches(source) || blocks.length() > 64) fail()
        val messageId = if (value.has("message_id")) value.get("message_id") as? String ?: fail() else null
        val working = when (value.get("state")) {
            "working" -> { if (messageId != null) fail(); true }
            "completed" -> { if (messageId == null || !hex.matches(messageId)) fail(); false }
            else -> fail()
        }
        return ProgressTurn(source, working, messageId, sequence, List(blocks.length()) { block(blocks.get(it) as? JSONObject ?: fail()) })
    }

    private fun block(value: JSONObject): ProgressBlock {
        fun text(key: String) = value.get(key) as? String ?: fail()
        return when (value.get("type")) {
            "thinking" -> ProgressBlock.Thinking(text("text"))
            "text" -> ProgressBlock.Prose(text("text"))
            "tool" -> {
                val name = text("name").ifEmpty { fail() }
                val status = text("status").takeIf { it in setOf("running", "done", "error") } ?: fail()
                ProgressBlock.Tool(name, text("input"), if (value.has("output")) text("output") else null, status)
            }
            else -> fail()
        }
    }

    private fun integer(value: Any?): Long = when (value) { is Int -> value.toLong(); is Long -> value; else -> fail() }

    private fun fail(): Nothing = throw FerryProtocolException("Invalid progress response.")
}

/** A running turn under the Agent timeline's newest row: "Working…" and its live blocks. */
@Composable
internal fun WorkingBubble(turn: ProgressTurn, prose: @Composable (String) -> Unit) {
    Box(Modifier.fillMaxWidth().semantics { contentDescription = "Agent working" }, contentAlignment = Alignment.CenterStart) {
        MessageBubble(false) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Agent", style = MaterialTheme.typography.labelMedium)
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp)
                    Text("Working…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ProgressBlocks(turn.blocks, working = true, prose)
            }
        }
    }
}

/** A completed turn's collapsed Activity under its reply. */
@Composable
internal fun ActivityDisclosure(activity: AgentActivity) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(top = 4.dp)) {
        Text((if (open) "▾ " else "▸ ") + activity.label, Modifier.clickable(onClickLabel = if (open) "Hide activity" else "Show activity") { open = !open }
            .padding(vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (open) ProgressBlocks(activity.blocks, working = false)
    }
}

/** Keyed by position, as on the Web: blocks update in place and keep the user's open or closed choice. */
@Composable
private fun ProgressBlocks(blocks: List<ProgressBlock>, working: Boolean,
                           prose: @Composable (String) -> Unit = { Text(it, style = MaterialTheme.typography.bodyMedium) }) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEachIndexed { index, block ->
            androidx.compose.runtime.key(index, block::class) {
                when (block) {
                    is ProgressBlock.Prose -> prose(block.text)
                    is ProgressBlock.Thinking -> ThinkingBlock(block, live = working && index == blocks.lastIndex)
                    is ProgressBlock.Tool -> ToolBlock(block)
                }
            }
        }
    }
}

@Composable
private fun ThinkingBlock(block: ProgressBlock.Thinking, live: Boolean) {
    // Open while it is the live end of a working turn, unless the user chose.
    var manual by remember { mutableStateOf<Boolean?>(null) }
    val open = manual ?: live
    Column {
        Text((if (open) "▾ " else "▸ ") + "Thinking", Modifier.clickable { manual = !open }.padding(vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (open) Text(block.text, Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ToolBlock(block: ProgressBlock.Tool) {
    var open by remember { mutableStateOf(false) }
    val label = when (block.status) { "done" -> "Done"; "error" -> "Failed"; else -> "Running" }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha = .5f), MaterialTheme.shapes.small).padding(6.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Hide tool details" else "Show tool details") { open = !open },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(14.dp).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                when (block.status) {
                    "done" -> Text("✓", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    "error" -> Text("✗", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                    else -> CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
                }
            }
            Text(block.name, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            if (block.line.isNotEmpty()) Text(block.line, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) {
            ToolText("Input", block.input)
            block.output?.let { ToolText("Output", it) }
        }
    }
}

@Composable
private fun ToolText(label: String, value: String) {
    Text(label, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall)
    Text(value, Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
}
