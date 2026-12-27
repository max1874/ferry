package com.max1874.ferry

import android.content.Intent
import android.net.Uri
import android.text.Html

internal sealed interface ShareInput
internal data class IncomingShare(val files: List<String> = emptyList(), val text: String? = null) : ShareInput
internal data class RejectedShare(val reason: String) : ShareInput

// Android senders use the same key for a Uri, a list, or an array, regardless of the action.
// Inspect the actual value. A bad optional extra should not hide a valid ClipData item.
@Suppress("DEPRECATION")
private fun Intent.values(key: String): List<*> {
    val value = try { extras?.get(key) } catch (_: RuntimeException) { null }
    return when (value) {
        null -> emptyList<Any>()
        is List<*> -> value
        is Array<*> -> value.asList()
        else -> listOf(value)
    }
}

private fun Intent.sharedText(key: String) = values(key).filterIsInstance<CharSequence>()
    .filterNot { it.isBlank() }.joinToString("\n").takeUnless { it.isBlank() }

private fun Uri.isWebLink() = (scheme.equals("https", true) || scheme.equals("http", true)) && !host.isNullOrEmpty()

/** The sender describes the content only. Never accept a server, timeline or nested intent. */
internal fun incomingShare(intent: Intent, canRead: (Uri) -> Boolean): ShareInput {
    val unsupported = RejectedShare("No readable file, text or link was shared. Try sharing from the source app again.")
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return unsupported
    try {
        val raw = intent.values(Intent.EXTRA_STREAM)
        val streams = raw.mapNotNull {
            when (it) {
                is Uri -> it
                is String -> Uri.parse(it).takeIf { uri -> uri.scheme != null }
                else -> null
            }
        }
        if (streams.isNotEmpty() && streams.size != raw.size) return unsupported
        val clip = intent.clipData
        val items = if (clip == null) emptyList() else List(clip.itemCount) { clip.getItemAt(it) }
        val clipText by lazy {
            items.mapNotNull { it.text?.toString()?.takeUnless(String::isBlank) }
                .joinToString("\n").takeUnless(String::isBlank)
        }
        val text = intent.sharedText(Intent.EXTRA_TEXT)
            ?: intent.sharedText(Intent.EXTRA_HTML_TEXT)?.let {
                Html.fromHtml(it, Html.FROM_HTML_MODE_COMPACT).toString().takeUnless(String::isBlank)
            }
        val uris = streams.ifEmpty { items.mapNotNull { it.uri } }.ifEmpty { listOfNotNull(intent.data) }
        fun withLinks(text: String?): IncomingShare {
            val links = uris.filter { it.isWebLink() }.map(Uri::toString).filterNot { text.orEmpty().contains(it) }
            return IncomingShare(text = (listOfNotNull(text) + links).joinToString("\n"))
        }
        // ClipData can carry permission grants, captions or a link preview. It is not a
        // second attachment list to append to, or an exact copy of EXTRA_STREAM.
        if (streams.isEmpty() && intent.type?.startsWith("text/", ignoreCase = true) == true) {
            (text ?: clipText)?.let { return withLinks(it) }
        }
        if (uris.isNotEmpty()) {
            if (uris.all { it.isWebLink() }) return withLinks(text)
            val readable = try {
                uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() && canRead(it) }
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
            if (!readable) {
                return RejectedShare("FerryDrop can’t access a shared file. Try sharing it from Files or the source app.")
            }
            return IncomingShare(files = uris.map(Uri::toString))
        }
        val message = text ?: clipText ?: intent.sharedText(Intent.EXTRA_SUBJECT)
            ?: return unsupported
        return IncomingShare(text = message)
    } catch (_: RuntimeException) {
        // The activity is exported. Malformed parcelables must never crash it.
        return unsupported
    }
}
