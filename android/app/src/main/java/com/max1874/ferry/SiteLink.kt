package com.max1874.ferry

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

private val token = Regex("[^\\s\\p{Z}\\uFEFF]+")
private val httpsUrl = Regex("[Hh][Tt][Tt][Pp][Ss]://([^/?#]+)(/[^?#]*)(?:\\?([^#]*))?(?:#.*)?")
private val videoId = Regex("[A-Za-z0-9_-]{11}")
private val ownerName = Regex("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}")
private val repoName = Regex("[A-Za-z0-9_.-]{1,100}")
private fun validRepo(owner: String, repo: String) = ownerName.matches(owner) && repoName.matches(repo) && repo != "." && repo != ".."

private fun decodedParam(raw: String): String? = try { URLDecoder.decode(raw, "UTF-8") } catch (_: IllegalArgumentException) { null }

private fun watchId(query: String): String? {
    val param = query.splitToSequence('&').filter { decodedParam(it.substringBefore('=')) == "v" }.singleOrNull() ?: return null
    return decodedParam(param.substringAfter('=', ""))
}

/** Check the literal authority and path before any URL normalization. Only validated IDs leave this parser. */
internal fun firstSiteLink(text: String): SiteLink? = token.findAll(text).firstNotNullOfOrNull { match ->
    val value = match.value
    if (!value.startsWith("https://", ignoreCase = true)) return@firstNotNullOfOrNull null
    if (value.any { it == '\\' || it.code < 32 || it.code == 127 }) return@firstNotNullOfOrNull null
    val url = httpsUrl.matchEntire(value) ?: return@firstNotNullOfOrNull null
    val host = url.groupValues[1].lowercase(Locale.ROOT).removeSuffix(":443")
    val path = url.groupValues[2]
    when (host) {
        "github.com" -> {
            val parts = path.removePrefix("/").removeSuffix("/").split('/')
            if (parts.size == 2 && validRepo(parts[0], parts[1])) SiteLink.GitHub(parts[0], parts[1]) else null
        }
        "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be" -> {
            val id = when {
                host == "youtu.be" -> path.removePrefix("/")
                path == "/watch" -> watchId(url.groupValues[3])
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                else -> null
            }
            if (id != null && videoId.matches(id)) SiteLink.YouTube(id) else null
        }
        else -> null
    }
}
