package com.max1874.ferry

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale

internal sealed interface SiteLink {
    val openUrl: String

    data class YouTube(val id: String) : SiteLink {
        init { require(videoId.matches(id)) }
        override val openUrl get() = "https://www.youtube.com/watch?v=$id"
        val thumbnailUrl get() = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    }

    data class GitHub(val owner: String, val repo: String) : SiteLink {
        init { require(validRepo(owner, repo)) }
        override val openUrl get() = "https://github.com/$owner/$repo"
    }
}

internal data class MessageLink(val start: Int, val end: Int, val url: String, val card: SiteLink?, val canRequestPreview: Boolean)
private val token = Regex("[^\\s\\p{Z}\\uFEFF]+")
private val wrappers = mapOf('(' to ')', '[' to ']', '{' to '}', '<' to '>', '"' to '"', '\'' to '\'', '“' to '”', '‘' to '’')
private val videoId = Regex("[A-Za-z0-9_-]{11}")
private val ownerName = Regex("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}")
private val repoName = Regex("[A-Za-z0-9_.-]{1,100}")
private fun validRepo(owner: String, repo: String) = ownerName.matches(owner) && repoName.matches(repo) && repo != "." && repo != ".."

private fun decodedParam(raw: String): String? = try { URLDecoder.decode(raw, "UTF-8") } catch (_: IllegalArgumentException) { null }

private fun watchId(query: String): String? {
    val param = query.splitToSequence('&').filter { decodedParam(it.substringBefore('=')) == "v" }.singleOrNull() ?: return null
    return decodedParam(param.substringAfter('=', ""))
}

/** Inspect the literal authority and path, not a normalized path that could hide dot segments. */
private fun providerCard(uri: URI): SiteLink? {
    if (!uri.scheme.equals("https", true)) return null
    val path = uri.rawPath
    val host = uri.rawAuthority.lowercase(Locale.ROOT).removeSuffix(":443")
    return when (host) {
        "github.com" -> {
            val parts = path.removePrefix("/").removeSuffix("/").split('/')
            if (parts.size == 2 && validRepo(parts[0], parts[1])) SiteLink.GitHub(parts[0], parts[1]) else null
        }
        "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be" -> {
            val id = when {
                host == "youtu.be" -> path.removePrefix("/")
                path == "/watch" -> watchId(uri.rawQuery.orEmpty())
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                else -> null
            }
            if (id != null && videoId.matches(id)) SiteLink.YouTube(id) else null
        }
        else -> null
    }
}

// UI eligibility only; the server validates the actual destination. Never resolve a name here.
private val localSuffixes = setOf("localhost", "local", "localdomain", "localnet", "lan", "internal", "intranet", "corp", "home", "private", "arpa", "test", "example", "invalid", "alt", "onion")
private fun URI.ordinaryPublicPage(): Boolean {
    val suffix = host.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return suffix.isNotEmpty() && suffix[0] in 'a'..'z' && suffix !in localSuffixes &&
        (port == -1 || port == if (scheme.equals("https", true)) 443 else 80)
}

/** UTF-16 offsets point into the unchanged message. Parsing cannot resolve a host or fetch metadata. */
internal fun messageLinks(text: String): List<MessageLink> {
    if (text.length > FerryJson.MAX_TEXT_BYTES) return emptyList()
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
            val provider = providerCard(uri)
            add(MessageLink(match.range.first + start, match.range.first + end, url, provider, provider == null && uri.ordinaryPublicPage()))
            if (size == 64) break
        }
    }
}

internal fun List<MessageLink>.localCards() = asSequence().mapNotNull { it.card }.distinctBy { it.openUrl }.take(3).toList()
