package com.max1874.ferry
import java.net.URI
import java.util.Locale
class ServerEndpoint private constructor(val origin: String, val timeline: String = DEFAULT_TIMELINE) {
    fun url(path: String, query: String = ""): String {
        require(path.startsWith("/") && !path.startsWith("//"))
        return origin + path + if (query.isEmpty()) "" else "?$query"
    }

    /** The same server, addressing content in one timeline. Server-wide routes ignore the scope. */
    fun scoped(id: String): ServerEndpoint {
        require(id == DEFAULT_TIMELINE || TIMELINE_ID.matches(id)) { "Invalid timeline ID" }
        return if (id == timeline) this else ServerEndpoint(origin, id)
    }

    /** Content routes (messages, files, search, export). Default keeps the unprefixed paths that older
     * servers already serve; a named timeline uses only the explicitly listed scoped paths, never a fallback. */
    fun content(path: String, query: String = ""): String {
        require(path.startsWith("/api/v1/") && !path.startsWith("/api/v1/timelines/"))
        return if (timeline == DEFAULT_TIMELINE) url(path, query)
        else url("/api/v1/timelines/$timeline/" + path.removePrefix("/api/v1/"), query)
    }

    /** Route only timeline content; issued tickets and server settings stay unscoped. */
    fun route(path: String, query: String = ""): String {
        val scoped = path == "/api/v1/search" || path == "/api/v1/export" ||
            path.startsWith("/api/v1/messages") || path.startsWith("/api/v1/files/") ||
            (path.startsWith("/api/v1/export/") && !path.startsWith("/api/v1/export/downloads/"))
        return if (scoped) content(path, query) else url(path, query)
    }

    companion object {
        const val DEFAULT_TIMELINE = "default"
        private val TIMELINE_ID = Regex("^[0-9a-f]{32}$")
        fun parse(input: String): ServerEndpoint {
            val trimmed = input.trim()
            val uri = try { URI(trimmed) } catch (_: Exception) { throw invalidEndpoint() }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)
            if (scheme !in setOf("http", "https") || host.isNullOrEmpty() || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || (uri.rawPath != "" && uri.rawPath != "/") ||
                uri.port !in -1..65535 || uri.port == 0
            ) throw invalidEndpoint()
            val port = when {
                scheme == "http" && uri.port == 80 -> -1
                scheme == "https" && uri.port == 443 -> -1
                else -> uri.port
            }
            val normalized = URI(scheme, null, host, port, null, null, null).toASCIIString()
            return ServerEndpoint(normalized)
        }
        private fun invalidEndpoint() = IllegalArgumentException(
            "Enter an HTTP or HTTPS Server origin, for example http://10.0.0.2:42817.",
        )
    }
}
