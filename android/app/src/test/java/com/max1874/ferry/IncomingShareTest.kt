package com.max1874.ferry

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36])
class IncomingShareTest {
    private val receipt = Uri.parse("content://bank/receipt.pdf")
    private val picture = Uri.parse("content://gallery/photo.jpg")
    private fun one(uri: Uri) = Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
    }
    private fun many(uris: List<Uri>) = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "*/*"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    }

    @Test fun receiptUsesOnlyTheGrantedStreamAndIgnoresCaptionAndDestinationHints() {
        val intent = one(receipt).apply {
            clipData = ClipData.newRawUri("file", receipt)
            putExtra(Intent.EXTRA_TEXT, "Do not send this caption")
            putExtra("timeline", "default")
        }
        assertEquals(IncomingShare(listOf(receipt.toString())), incomingShare(intent) { it == receipt })
        assertTrue(incomingShare(intent) { false } is RejectedShare)
    }

    @Test fun multipleAndClipOnlyPreserveOrder() {
        val uris = listOf(picture, receipt)
        val expected = IncomingShare(uris.map { it.toString() })
        assertEquals(expected, incomingShare(many(uris)) { true })
        val clip = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            clipData = ClipData.newRawUri("photo", picture).apply { addItem(ClipData.Item(receipt)) }
        }
        assertEquals(expected, incomingShare(clip) { true })
    }

    @Test fun explicitStreamDoesNotNeedToMirrorClipData() {
        val intent = one(receipt).apply {
            clipData = ClipData.newPlainText("caption", "not a file").apply {
                addItem(ClipData.Item(picture))
                addItem(ClipData.Item(receipt))
            }
        }
        assertEquals(IncomingShare(listOf(receipt.toString())), incomingShare(intent) { it == receipt })
        assertTrue(incomingShare(intent) { it == picture } is RejectedShare)
    }

    @Test fun streamShapeDoesNotHaveToMatchTheSendAction() {
        val files = listOf(receipt, picture)
        val expected = IncomingShare(files.map { it.toString() })
        assertEquals(expected, incomingShare(many(files).setAction(Intent.ACTION_SEND)) { true })
        assertEquals(expected, incomingShare(one(receipt).putExtra(Intent.EXTRA_STREAM, files.toTypedArray())) { true })
        assertEquals(IncomingShare(listOf(receipt.toString())), incomingShare(one(receipt).setAction(Intent.ACTION_SEND_MULTIPLE)) { true })
        assertEquals(IncomingShare(listOf(receipt.toString())), incomingShare(one(receipt).putExtra(Intent.EXTRA_STREAM, receipt.toString())) { true })
    }

    @Test fun clipAndDataAreUsedWhenStreamIsAbsentOrEmpty() {
        val clips = many(emptyList()).apply {
            clipData = ClipData.newPlainText("caption", "caption").apply { addItem(ClipData.Item(picture)) }
        }
        assertEquals(IncomingShare(listOf(picture.toString())), incomingShare(clips) { true })
        val data = Intent(Intent.ACTION_SEND, receipt)
        assertEquals(IncomingShare(listOf(receipt.toString())), incomingShare(data) { true })
        assertTrue(incomingShare(data) { false } is RejectedShare)
    }

    @Test fun rejectsUnsafeOrMissingStreamsAsAUnit() {
        for (uri in listOf("file:///private", "https://example.org", "content:///no-provider")) {
            assertTrue(incomingShare(many(listOf(picture, Uri.parse(uri)))) { true } is RejectedShare)
        }
        val large = many(List(TimelineJson.MAX_GROUP_FILES) { Uri.parse("content://gallery/$it") })
        assertEquals(200, (incomingShare(large) { true } as IncomingShare).files.size)
        val larger = many(List(TimelineJson.MAX_GROUP_FILES + 1) { receipt })
        assertEquals(201, (incomingShare(larger) { true } as IncomingShare).files.size)
        for (error in listOf(SecurityException(), IllegalArgumentException())) {
            val denied = incomingShare(one(receipt)) { throw error } as RejectedShare
            assertTrue(denied.reason.contains("access"))
        }
        assertTrue(incomingShare(many(emptyList())) { true } is RejectedShare)
        assertTrue(incomingShare(many(listOf(picture, receipt))) { it == picture } is RejectedShare)
        assertTrue(incomingShare(one(receipt).setAction(Intent.ACTION_VIEW)) { true } is RejectedShare)
        assertTrue(incomingShare(one(picture).putExtra(Intent.EXTRA_STREAM, "bad")) { true } is RejectedShare)
    }

    @Test fun linksAndRichTextAreLiteralMessages() {
        val link = "https://example.org/doc?x=1"
        val preview = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, link)
            clipData = ClipData.newRawUri("preview", picture)
        }
        assertEquals(IncomingShare(text = link), incomingShare(preview) { false })
        preview.removeExtra(Intent.EXTRA_TEXT)
        preview.clipData = ClipData("link", arrayOf("text/plain"), ClipData.Item(link, null, null, picture))
        assertEquals(IncomingShare(text = link), incomingShare(preview) { false })
        assertEquals(IncomingShare(text = link), incomingShare(Intent(Intent.ACTION_SEND, Uri.parse(link))) { false })
        val titled = Intent(Intent.ACTION_SEND, Uri.parse(link)).putExtra(Intent.EXTRA_TEXT, "Paid")
        assertEquals(IncomingShare(text = "Paid\n$link"), incomingShare(titled) { false })
        assertEquals(IncomingShare(text = "Paid $link"), incomingShare(titled.putExtra(Intent.EXTRA_TEXT, "Paid $link")) { false })
        val typed = Intent(Intent.ACTION_SEND).setDataAndType(Uri.parse(link), "text/plain").putExtra(Intent.EXTRA_TEXT, "Paid")
        assertEquals(IncomingShare(text = "Paid\n$link"), incomingShare(typed) { false })
        val rich = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_HTML_TEXT, "<b>Bold</b> text")
        assertEquals(IncomingShare(text = "Bold text"), incomingShare(rich) { false })
        val texts = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            clipData = ClipData.newPlainText("one", "a").apply { addItem(ClipData.Item("b")) }
        }
        assertEquals(IncomingShare(text = "a\nb"), incomingShare(texts) { false })
    }

    @Test fun textKeepsWhitespaceAndLongMessagesForFileConversion() {
        fun text(value: String) = incomingShare(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, value)) { false }
        assertEquals(IncomingShare(text = " https://example.org/ "), text(" https://example.org/ "))
        assertTrue(text("  ") is RejectedShare)
        val long = "é".repeat(32_769)
        assertEquals(IncomingShare(text = long), text(long))
    }
}
