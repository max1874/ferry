package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class SiteLinkTest {
    private val id = "aB_c-123456"
    private val video = SiteLink.YouTube(id)

    @Test fun recognizesOnlyTheFirstSupportedTokenAndBuildsCanonicalDestinations() {
        val repo = SiteLink.GitHub("owner-1", ".Example_repo")
        assertEquals(repo, firstSiteLink("nothttps://youtu.be/$id https://example.org/other\nHTTPS://GITHUB.COM:443/owner-1/.Example_repo/?q=secret#token https://youtu.be/$id"))
        assertEquals("https://github.com/owner-1/.Example_repo", repo.openUrl)
        for (url in listOf("https://youtu.be/$id?si=secret", "https://M.YOUTUBE.COM:443/shorts/$id#tracking",
            "https://www.youtube.com/watch?t=5&v=$id&tracking=yes", "https://youtube.com/watch?%76=%61B_c-123456")) {
            assertEquals(video, firstSiteLink("see\t$url\u00a0later"))
        }
        assertEquals("https://www.youtube.com/watch?v=$id", video.openUrl)
        assertEquals("https://i.ytimg.com/vi/$id/hqdefault.jpg", video.thumbnailUrl)
    }

    @Test fun rejectsAmbiguousAuthoritiesPathsQueriesAndUnsafeIdentifiers() {
        for (url in listOf("http://youtu.be/$id", "https://a@youtu.be/$id", "https://@youtu.be/$id", "https://github.com:444/a/r",
            "https://github.com.evil.test/a/r", "https://github.com./a/r", "https://other.test/https://youtu.be/$id",
            "(https://youtu.be/$id)", "https://youtu.be/$id/", "https://youtu.be/${id}0", "https://youtu.be/aB_c%2d123456",
            "https://youtube.com/watch?v=$id&%76=$id", "https://youtube.com/whatever?v=$id", "https://youtube.com/shorts/../$id",
            "https://github.com/-owner/repo", "https://github.com/a--b/repo", "https://github.com/a/..", "https://github.com/a/%2e",
            "https://github.com/a/b/c", "https://github.com/a%2fb/c", "https://github.com/a/b\\x", "https://github.com//a/b",
            "https://github.com/${"a".repeat(40)}/r", "https://github.com/a/${"r".repeat(101)}")) {
            assertNull(url, firstSiteLink(url))
        }
        assertThrows(IllegalArgumentException::class.java) { SiteLink.YouTube("../not-an-id") }
    }
}
