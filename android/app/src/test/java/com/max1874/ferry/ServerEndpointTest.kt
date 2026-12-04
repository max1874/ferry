package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerEndpointTest {
    @Test fun normalizesOriginAndDefaultPorts() {
        assertEquals("http://example.com", ServerEndpoint.parse(" HTTP://Example.COM:80/ ").origin)
        assertEquals("https://example.com", ServerEndpoint.parse("https://Example.COM:443").origin)
        assertEquals("http://10.0.0.2:42817", ServerEndpoint.parse("http://10.0.0.2:42817").origin)
    }

    @Test fun rejectsAnythingBeyondAnOrigin() {
        listOf(
            "ftp://example.com", "http://user@example.com", "http://example.com/path",
            "http://example.com?x=1", "http://example.com#fragment", "http://example.com:0",
        ).forEach { value ->
            assertThrows(value, IllegalArgumentException::class.java) { ServerEndpoint.parse(value) }
        }
    }

    @Test fun buildsOnlyAbsoluteApiPaths() {
        val endpoint = ServerEndpoint.parse("http://10.0.0.2:42817")
        assertEquals("http://10.0.0.2:42817/api/v1/messages?after=2", endpoint.url("/api/v1/messages", "after=2"))
        assertThrows(IllegalArgumentException::class.java) { endpoint.url("//attacker.test") }
    }

    @Test fun contentRoutesUseOnlyTheChosenTimelineScope() {
        val origin = ServerEndpoint.parse("http://10.0.0.2:42817")
        assertEquals("http://10.0.0.2:42817/api/v1/messages?history=timeline", origin.content("/api/v1/messages", "history=timeline"))
        val work = origin.scoped("0123456789abcdef0123456789abcdef")
        assertEquals(origin.origin, work.origin)
        assertEquals("http://10.0.0.2:42817/api/v1/timelines/0123456789abcdef0123456789abcdef/files/abc/link", work.content("/api/v1/files/abc/link"))
        assertEquals("http://10.0.0.2:42817/api/v1/timelines/0123456789abcdef0123456789abcdef/search?q=x", work.content("/api/v1/search", "q=x"))
        assertEquals("http://10.0.0.2:42817/api/v1/session", work.url("/api/v1/session"))
        assertEquals("http://10.0.0.2:42817/api/v1/messages", work.scoped("default").content("/api/v1/messages"))
        assertThrows(IllegalArgumentException::class.java) { origin.scoped("Work") }
        assertThrows(IllegalArgumentException::class.java) { work.content("/api/v1/timelines/x/messages") }
    }

    @Test fun automaticContentRoutingNeverScopesCredentialsOrIssuedTickets() {
        val work = ServerEndpoint.parse("https://example.com").scoped("0123456789abcdef0123456789abcdef")
        val scope = work.origin + "/api/v1/timelines/" + work.timeline
        listOf("/api/v1/messages", "/api/v1/messages/text", "/api/v1/files/abc", "/api/v1/files/abc/preview", "/api/v1/search", "/api/v1/export", "/api/v1/export/zip-link").forEach {
            assertEquals(scope + it.removePrefix("/api/v1"), work.route(it))
        }
        listOf("/api/v1/session", "/api/v1/devices", "/api/v1/settings/integrations", "/api/v1/timelines",
            "/api/v1/downloads/ticket", "/api/v1/export/downloads/ticket").forEach {
            assertEquals(work.origin + it, work.route(it))
        }
    }
}
