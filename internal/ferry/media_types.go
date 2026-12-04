package ferry

func canonicalPlaybackType(mediaType string) string {
	switch mediaType {
	case "audio/mp4", "audio/mpeg", "audio/aac", "audio/wav", "audio/ogg", "audio/flac", "audio/webm",
		"video/mp4", "video/webm", "video/ogg", "video/quicktime", "video/x-matroska":
		return mediaType
	case "audio/m4a", "audio/x-m4a":
		return "audio/mp4"
	case "audio/mp3", "audio/x-mp3":
		return "audio/mpeg"
	case "audio/x-aac":
		return "audio/aac"
	case "audio/wave", "audio/x-wav", "audio/vnd.wave":
		return "audio/wav"
	case "audio/opus":
		return "audio/ogg"
	case "audio/x-flac":
		return "audio/flac"
	case "video/x-m4v":
		return "video/mp4"
	case "video/matroska":
		// Keep the existing player-facing MIME for both spellings; downloads keep the upload type.
		return "video/x-matroska"
	}
	return ""
}

func playbackTypeByExt(ext string) string {
	switch ext {
	case ".m4a":
		return "audio/mp4"
	case ".mp3":
		return "audio/mpeg"
	case ".aac":
		return "audio/aac"
	case ".wav":
		return "audio/wav"
	case ".ogg", ".oga", ".opus":
		return "audio/ogg"
	case ".flac":
		return "audio/flac"
	case ".weba":
		return "audio/webm"
	case ".mp4", ".m4v":
		return "video/mp4"
	case ".webm":
		return "video/webm"
	case ".ogv":
		return "video/ogg"
	case ".mov", ".qt":
		return "video/quicktime"
	case ".mkv":
		return "video/x-matroska"
	}
	return ""
}
