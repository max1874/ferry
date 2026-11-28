package com.max1874.ferry

internal enum class PlaybackKind { Audio, Video }

// A suffix may disambiguate a generic binary upload, never override an explicit MIME type.
internal val FerryFile.playbackKind: PlaybackKind? get() {
    if (size !in 1..FerryJson.MAX_FILE_BYTES) return null
    return when (mediaType.substringBefore(';').trim().lowercase()) {
        "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mpeg", "audio/mp3", "audio/x-mp3", "audio/aac", "audio/x-aac",
        "audio/wav", "audio/wave", "audio/x-wav", "audio/vnd.wave", "audio/ogg", "audio/opus", "audio/flac", "audio/x-flac", "audio/webm" -> PlaybackKind.Audio
        "video/mp4", "video/x-m4v", "video/webm", "video/ogg", "video/quicktime", "video/matroska", "video/x-matroska" -> PlaybackKind.Video
        "application/octet-stream" -> when (name.substringAfterLast('.', "").lowercase()) {
            "mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "weba" -> PlaybackKind.Audio
            "mp4", "m4v", "webm", "ogv", "mov", "qt", "mkv" -> PlaybackKind.Video
            else -> null
        }
        else -> null
    }
}
