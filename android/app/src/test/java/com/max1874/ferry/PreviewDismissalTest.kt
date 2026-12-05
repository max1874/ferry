package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewDismissalTest {
    private val id = "a".repeat(32)
    private val url = "https://github.com/max1874/ferry/issues/5"
    private fun message() = FerryMessage.Text(id, 1, "Browser", DeviceKind.BROWSER, "2026-12-05T12:00:00Z", url)

    @Test fun removingOnlyAPreviewIsAnEditAndStillRequiresTheReviewedVersion() {
        val original = message()
        val removed = MessageEdit(id, 0, original.text, dismissedPreviews = setOf(url))
        assertTrue(removed.canSave(original))
        assertFalse(removed.copy(saving = true).canSave(original))
        assertFalse(removed.canSave(original.copy(editSequence = 1)))
        assertFalse(removed.copy(base = 1).canSave(original.copy(editSequence = 1, dismissedPreviews = setOf(url))))
        val body = JSONObject(FerryJson.editBody(original.text, 0, setOf(url)).toString(Charsets.UTF_8))
        assertEquals(original.text, body.getString("text"))
        assertEquals(url, body.getJSONArray("dismissed_previews").getString(0))
        assertFalse(JSONObject(FerryJson.editBody("legacy", 0).toString(Charsets.UTF_8)).has("dismissed_previews"))
    }

    @Test fun dismissingAVideoAlsoHidesEquivalentTokensWithoutChangingTheirNavigation() {
        val shared = "https://youtu.be/dQw4w9WgXcQ?t=10"
        val watch = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=25"
        val other = "https://www.youtube.com/watch?v=abcdefghijk"
        val link = messageLinks(watch).single()
        assertTrue(previewIsDismissed(link, setOf(shared)))
        assertEquals(watch, link.url)
        assertFalse(previewIsDismissed(messageLinks(other).single(), setOf(shared)))
        assertFalse(previewIsDismissed(messageLinks("https://github.com/max1874/ferry/issues/6").single(), setOf(url)))
        val repo = "https://github.com/Max1874/Ferry/"
        assertTrue(previewIsDismissed(messageLinks("https://github.com/max1874/ferry").single(), setOf(repo)))
        assertFalse(previewIsDismissed(messageLinks(url).single(), setOf(repo)))
        assertFalse(previewIsDismissed(messageLinks("$url?view=all").single(), setOf(url)))
    }

}
