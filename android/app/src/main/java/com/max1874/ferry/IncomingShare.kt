package com.max1874.ferry

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** Only content handed to us by the sender. A share never supplies an origin or destination. */
internal data class IncomingShare(val files: List<String> = emptyList(), val text: String? = null)

internal fun incomingShare(intent: Intent, canRead: (Uri) -> Boolean): IncomingShare? {
    // Some providers supply the same URIs twice. Prefer EXTRA_STREAM, using ClipData only as a fallback.
    try {
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
        if (!multiple && intent.action != Intent.ACTION_SEND) return null
        val clip = intent.clipData
        // Without a stream, a URI beside the text is only the sender's preview thumbnail.
        val text = if (multiple) null else intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.ifBlank { null }
        @Suppress("DEPRECATION")
        val hasStream = intent.extras?.get(Intent.EXTRA_STREAM) != null
        val streams = when {
            hasStream -> if (multiple) {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return null
            } else listOf(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return null)
            text != null -> return textShare(text)
            clip != null && clip.itemCount in 1..MAX_QUEUED_FILES && clip.getItemAt(0).uri != null ->
                List(clip.itemCount) { clip.getItemAt(it).uri ?: return null }
            else -> {
                if (multiple || clip != null && clip.itemCount != 1) return null
                return textShare(clip?.getItemAt(0)?.text?.toString())
            }
        }
        if (streams.size !in 1..MAX_QUEUED_FILES || !multiple && streams.size != 1) return null
        if (clip != null && (clip.itemCount != streams.size ||
                streams.indices.any { clip.getItemAt(it).uri != streams[it] })) return null
        return IncomingShare(files = streams.map { uri ->
            if (uri.scheme != "content" || uri.authority.isNullOrBlank() || !canRead(uri)) return null
            uri.toString()
        })
    } catch (_: RuntimeException) {
        // An exported activity can receive malformed extras, including a list of the wrong type.
        return null
    }
}

private fun textShare(text: String?) =
    if (text.isNullOrBlank() || exceedsMessageLimit(text)) null else IncomingShare(text = text)
