package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class SiteLinkTest {
    private val id = "aB_c-123456"
    private val video = SiteLink.YouTube(id)

    @Test fun ordinaryAddressesRetainLiteralRangesWithoutRedundantCards() {
        val text = "🚢 See (https://xalalau.com/), https://www.youtube.com/ + http://lan:42817/map?q=private#here."
        val links = messageLinks(text)
        val urls = links.map { text.substring(it.start, it.end) }
        assertEquals(listOf("https://xalalau.com/", "https://www.youtube.com/", "http://lan:42817/map?q=private#here"), urls)
        assertEquals(urls, links.map { it.url })
        assertTrue(links.localCards().isEmpty())
        assertEquals(listOf(true, true, false), links.map { it.canRequestPreview })
        assertTrue(messageLinks("https://user@github.com/a/b javascript:alert(1) file:///path https://foo\\\\bar/a https://bad.test/\u202eevil").isEmpty())
    }

    @Test fun boundsSpansAndDistinctCardsSeparately() {
        val links = messageLinks((0..80).joinToString(" ") { "https://example.org/$it" })
        assertEquals(64, links.size); assertTrue(links.localCards().isEmpty())
        val mixed = "https://example.org/ https://youtu.be/$id https://youtube.com/watch?v=$id " +
            "https://github.com/a/r https://github.com/b/r https://github.com/c/r"
        assertEquals(listOf(video, SiteLink.GitHub("a", "r"), SiteLink.GitHub("b", "r")), messageLinks(mixed).localCards())
        assertTrue(messageLinks("https://example.org/" + "a".repeat(4096)).isEmpty())
    }

    @Test fun recognizesValidatedProviderLinksAmongOrdinaryAddresses() {
        val repo = SiteLink.GitHub("owner-1", ".Example_repo")
        val mixed = messageLinks("nothttps://youtu.be/$id https://example.org/other\nHTTPS://GITHUB.COM:443/owner-1/.Example_repo/?q=secret#token https://youtu.be/$id")
        assertEquals(listOf(repo, video), mixed.drop(1).map { it.card })
        assertEquals("https://github.com/owner-1/.Example_repo", repo.openUrl)
        for (url in listOf("https://youtu.be/$id?si=secret", "https://M.YOUTUBE.COM:443/shorts/$id#tracking",
            "https://www.youtube.com/watch?t=5&v=$id&tracking=yes", "https://youtube.com/watch?%76=%61B_c-123456")) {
            assertEquals(video, messageLinks("see\t$url\u00a0later").single().card)
        }
        assertEquals("https://www.youtube.com/watch?v=$id", video.openUrl)
        assertEquals("https://i.ytimg.com/vi/$id/hqdefault.jpg", video.thumbnailUrl)
    }

    @Test fun rejectsAmbiguousAuthoritiesPathsQueriesAndUnsafeIdentifiers() {
        for (url in listOf("http://youtu.be/$id", "https://a@youtu.be/$id", "https://@youtu.be/$id", "https://github.com:444/a/r",
            "https://github.com.evil.test/a/r", "https://github.com./a/r", "https://other.test/https://youtu.be/$id",
            "https://youtu.be/$id/", "https://youtu.be/${id}0", "https://youtu.be/aB_c%2d123456",
            "https://youtube.com/watch?v=$id&%76=$id", "https://youtube.com/whatever?v=$id", "https://youtube.com/shorts/../$id",
            "https://github.com/-owner/repo", "https://github.com/a--b/repo", "https://github.com/a/..", "https://github.com/a/%2e",
            "https://github.com/a/b/c", "https://github.com/a%2fb/c", "https://github.com/a/b\\x", "https://github.com//a/b",
            "https://github.com/${"a".repeat(40)}/r", "https://github.com/a/${"r".repeat(101)}")) {
            assertTrue(url, messageLinks(url).localCards().isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { SiteLink.YouTube("../not-an-id") }
    }
}
