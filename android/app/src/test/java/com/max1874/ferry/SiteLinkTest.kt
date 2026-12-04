package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class SiteLinkTest {
    private val id = "aB_c-123456"
    private val video = YouTubeVideo(id)

    @Test fun ordinaryAddressesRetainLiteralRangesAndEligibility() {
        val text = "🚢 See (https://example.org/), HTTPS://GITHUB.COM:443/Harbor/notes/?s=1#here http://lan:42817/map?q=private#here."
        val links = messageLinks(text)
        val urls = links.map { text.substring(it.start, it.end) }
        assertEquals(listOf("https://example.org/", "HTTPS://GITHUB.COM:443/Harbor/notes/?s=1#here", "http://lan:42817/map?q=private#here"), urls)
        assertEquals(urls, links.map { it.url })
        assertTrue(links.all { it.video == null })
        assertEquals(listOf(true, true, false), links.map { it.enabled(DisplayOptions(linkCards = true, automaticYouTubeThumbnails = false)) })
        assertTrue(messageLinks("https://user@github.com/a/b javascript:alert(1) file:///path https://foo\\\\bar/a https://bad.test/\u202eevil").isEmpty())
    }

    @Test fun previewsFollowTheServerSwitchNeverAStoredOne() {
        assertFalse(DisplayOptions().linkCards)
        assertFalse(DisplayOptions.decode("{}").linkCards)
        assertFalse(messageLinks("https://example.org/").single().enabled(DisplayOptions()))
        assertFalse(DisplayOptions.decode(DisplayOptions(linkCards = true).encode()).linkCards)
        assertFalse(DisplayOptions.decode("""{"linkCards":true}""").linkCards) // An earlier per-device choice is ignored.
        assertTrue(FerryJson.sessionLinkPreviews("""{"link_previews":true}""".toByteArray()))
        assertFalse(FerryJson.sessionLinkPreviews("{}".toByteArray()))
    }

    @Test fun boundsSpanCountAndTokenLength() {
        assertEquals(64, messageLinks((0..80).joinToString(" ") { "https://example.org/$it" }).size)
        assertTrue(messageLinks("https://example.org/" + "a".repeat(4096)).isEmpty())
    }

    @Test fun recognizesOnlyValidatedVideoTokensAndRespectsBothSettings() {
        for (url in listOf("https://youtu.be/$id?si=secret", "https://M.YOUTUBE.COM:443/shorts/$id#tracking",
            "https://www.youtube.com/watch?t=5&v=$id&tracking=yes", "https://youtube.com/watch?other=%2Fgo&v=$id")) {
            val link = messageLinks("see\t$url\u00a0later").single()
            assertEquals(url, link.url); assertEquals(video, link.video); assertTrue(link.enabled(DisplayOptions(linkCards = true, automaticYouTubeThumbnails = true)))
            assertFalse(link.enabled(DisplayOptions(linkCards = false))); assertFalse(link.enabled(DisplayOptions(linkCards = true, automaticYouTubeThumbnails = false)))
        }
        assertEquals("https://i.ytimg.com/vi/$id/hqdefault.jpg", video.thumbnailUrl)
    }

    @Test fun rejectsAmbiguousVideoAuthoritiesPathsQueriesAndUnsafeIdentifiers() {
        for (url in listOf("http://youtu.be/$id", "https://a@youtu.be/$id", "https://@youtu.be/$id", "https://youtu.be:444/$id",
            "https://youtu.be.evil.test/$id", "https://other.test/https://youtu.be/$id", "https://youtu.be/$id/", "https://youtu.be/${id}0",
            "https://youtu.be/aB_c%2d123456", "https://youtube.com/watch?%76=$id", "https://youtube.com/watch?v=%61B_c-123456", "https://youtube.com/watch?v=$id&%76=$id", "https://youtube.com/whatever?v=$id", "https://youtube.com/shorts/../$id")) {
            assertNull(url, messageLinks(url).singleOrNull()?.video)
        }
        assertThrows(IllegalArgumentException::class.java) { YouTubeVideo("../not-an-id") }
    }
}
