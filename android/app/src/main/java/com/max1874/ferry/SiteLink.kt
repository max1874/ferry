package com.max1874.ferry

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale

internal data class YouTubeVideo(val id: String) {
    init { require(videoId.matches(id)) }
    val thumbnailUrl get() = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
}

internal data class MessageLink(val start: Int, val end: Int, val url: String, val video: YouTubeVideo?, val canRequestPreview: Boolean) {
    fun enabled(display: DisplayOptions) = canRequestPreview && display.linkCards && (video == null || display.automaticYouTubeThumbnails)
}
/** Only recognized provider cards share an identity. Ordinary pages, issues and query-specific URLs stay exact. */
private fun previewIdentity(link: MessageLink): String {
    link.video?.let { return "youtube:${it.id}" }
    val uri = try { URI(link.url) } catch (_: URISyntaxException) { return link.url }
    if (uri.scheme.equals("https", true) && uri.rawAuthority.lowercase(Locale.ROOT).removeSuffix(":443") == "github.com") {
        val repo = githubRepository.matchEntire(uri.rawPath)
        if (repo != null && repo.groupValues[2] !in setOf(".", ".."))
            return "github:${repo.groupValues[1]}/${repo.groupValues[2]}".lowercase(Locale.ROOT)
    }
    return link.url
}
private val githubRepository = Regex("^/([a-z0-9](?:[a-z0-9-]{0,37}[a-z0-9])?)/([a-z0-9._-]{1,100})/?$", RegexOption.IGNORE_CASE)

/** Opening a suppressed provider variant still uses its own original address, including timestamp/query. */
internal fun previewIsDismissed(link: MessageLink, dismissed: Set<String>): Boolean {
    if (link.url in dismissed) return true
    val identity = previewIdentity(link)
    if (identity == link.url) return false
    return dismissed.any { raw -> messageLinks(raw).singleOrNull()?.let(::previewIdentity) == identity }
}

private val token = Regex("[^\\s\\p{Z}\\uFEFF]+")
private val wrappers = mapOf('(' to ')', '[' to ']', '{' to '}', '<' to '>', '"' to '"', '\'' to '\'', '“' to '”', '‘' to '’')
private val videoId = Regex("[A-Za-z0-9_-]{11}")

private fun decodedParam(raw: String): String? = try { URLDecoder.decode(raw, "UTF-8") } catch (_: IllegalArgumentException) { null }

private fun watchId(query: String): String? {
    val param = query.splitToSequence('&').filter { decodedParam(it.substringBefore('=')) == "v" }.singleOrNull() ?: return null
    // As on the server, an encoded key can make the query ambiguous but cannot identify a video.
    return param.takeIf { it.startsWith("v=") }?.substringAfter('=')
}

/** Inspect the literal authority and path, not a normalized path that could hide dot segments. */
private fun youtubeVideo(uri: URI): YouTubeVideo? {
    if (!uri.scheme.equals("https", true)) return null
    val path = uri.rawPath
    val host = uri.rawAuthority.lowercase(Locale.ROOT).removeSuffix(":443")
    return when (host) {
        "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be" -> {
            val id = when {
                host == "youtu.be" -> path.removePrefix("/")
                path == "/watch" -> watchId(uri.rawQuery.orEmpty())
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                else -> null
            }
            if (id != null && videoId.matches(id)) YouTubeVideo(id) else null
        }
        else -> null
    }
}

// UI eligibility only; the server validates the actual destination. Never resolve a name here.
private val localSuffixes = setOf("localhost", "local", "localdomain", "localdomain4", "localdomain6", "localnet", "lan", "internal", "intranet", "corp", "home", "private", "arpa", "test", "example", "invalid", "alt", "onion")
private fun URI.ordinaryPublicPage(): Boolean {
    val suffix = host.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return suffix.isNotEmpty() && suffix[0] in 'a'..'z' && suffix !in localSuffixes &&
        (port == -1 || port == if (scheme.equals("https", true)) 443 else 80)
}

/** UTF-16 offsets point into the unchanged message. Parsing cannot resolve a host or fetch metadata. */
internal fun messageLinks(text: String): List<MessageLink> {
    if (text.length > FerryJson.MAX_TEXT_BYTES) return emptyList()
    // Every link starts with http:// or https://, so it contains "://". Most messages have none: skip
    // tokenizing them, which allocates a match and a string per word.
    if (!text.contains("://")) return emptyList()
    return buildList {
        for (match in token.findAll(text)) {
            val word = match.value
            if (word.length > 4096) continue
            var start = 0; var end = word.length
            while (start < end && word[start] in wrappers) start++
            if (!word.startsWith("https://", start, true) && !word.startsWith("http://", start, true)) continue
            while (end > start && word[end - 1] in ".,;!?" && !(word[end - 1] == '.' && word[end - 2] in "/.")) end--
            for (i in start - 1 downTo 0) if (word[end - 1] == wrappers[word[i]]) end--
            val url = word.substring(start, end)
            if (url.any { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) continue
            val uri = try { URI(url) } catch (_: URISyntaxException) { continue }
            if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.port > 65535 || '%' in uri.rawAuthority) continue
            add(MessageLink(match.range.first + start, match.range.first + end, url, youtubeVideo(uri), uri.ordinaryPublicPage()))
            if (size == 64) break
        }
    }
}
