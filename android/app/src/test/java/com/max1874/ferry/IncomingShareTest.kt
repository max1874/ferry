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
        assertNull(incomingShare(intent) { false })
    }

    @Test fun linkWithAPreviewThumbnailSharesTheLinkNotTheThumbnail() {
        val link = "https://example.org/read"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, link)
            clipData = ClipData.newRawUri("", picture)
        }
        assertEquals(IncomingShare(text = link), incomingShare(intent) { true })
        assertEquals(IncomingShare(text = link), incomingShare(intent.putExtra(Intent.EXTRA_STREAM, null as Uri?)) { false })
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

    @Test fun rejectsUnsafeMissingOrExcessStreamsAsAUnit() {
        for (uri in listOf("file:///private", "https://example.org", "content:///no-provider")) {
            assertNull(incomingShare(many(listOf(picture, Uri.parse(uri)))) { true })
        }
        assertNull(incomingShare(many(List(MAX_QUEUED_FILES + 1) { receipt })) { true })
        assertNull(incomingShare(many(emptyList())) { true })
        assertNull(incomingShare(many(listOf(picture, receipt))) { it == picture })
        assertNull(incomingShare(one(receipt).apply { clipData = ClipData.newRawUri("wrong", picture) }) { true })
        assertNull(incomingShare(one(receipt).setAction(Intent.ACTION_VIEW)) { true })
        assertNull(incomingShare(one(picture).putExtra(Intent.EXTRA_STREAM, "bad")) { true })
    }

    @Test fun textKeepsTheLiteralSourceAndChecksTheUtf8Limit() {
        fun text(value: String) = incomingShare(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, value)) { false }
        assertEquals(" https://example.org/ ", text(" https://example.org/ ")?.text)
        assertNull(text("  "))
        assertNull(text("é".repeat(32_769)))
    }
}
