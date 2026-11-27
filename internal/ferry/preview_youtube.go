package ferry

import (
	"bytes"
	"encoding/json"
	"net/url"
	"regexp"
	"strings"
	"unicode/utf8"
)

var youtubeID = regexp.MustCompile(`^[A-Za-z0-9_-]{11}$`)

// page has passed previewURL, including literal authority and default port
// checks. Don't clean its path, decode an identifier or treat a query alias
// as authorization for a different video.
func youtubeVideoID(page *url.URL) string {
	if page.Scheme != "https" {
		return ""
	}
	path := page.EscapedPath()
	var id string
	switch page.Host {
	case "youtu.be":
		id = strings.TrimPrefix(path, "/")
	case "www.youtube.com", "youtube.com", "m.youtube.com":
		switch {
		case strings.HasPrefix(path, "/shorts/"):
			id = strings.TrimPrefix(path, "/shorts/")
		case path == "/watch":
			for part := range strings.SplitSeq(page.RawQuery, "&") {
				key, value, hasValue := strings.Cut(part, "=")
				if decoded, _ := url.QueryUnescape(key); decoded != "v" {
					continue
				}
				if key != "v" || !hasValue || value == "" || id != "" {
					return "" // encoded, empty or duplicate v (even alongside a literal one)
				}
				id = value
			}
		}
	}
	if !youtubeID.MatchString(id) {
		return ""
	}
	return id
}

func youtubeOEmbedURL(id string) *url.URL {
	query := url.Values{"format": {"json"}, "url": {"https://www.youtube.com/watch?v=" + id}}
	return &url.URL{Scheme: "https", Host: "www.youtube.com", Path: "/oembed", RawQuery: query.Encode()}
}

// YouTube publishes other fields including HTML, author links and thumbnail
// URLs. Ignore them all. Read a single, exactly named Unicode string from a
// complete JSON object; neither malformed nor ambiguous titles are content.
func youtubeTitle(data []byte, id string) string {
	if len(data) > previewJSONLimit || !utf8.Valid(data) || !json.Valid(data) {
		return ""
	}
	d := json.NewDecoder(bytes.NewReader(data))
	if start, _ := d.Token(); start != json.Delim('{') {
		return ""
	}
	var title strictString
	seen := false
	for d.More() {
		key, _ := d.Token()
		if key == "title" {
			if seen || d.Decode(&title) != nil {
				return ""
			}
			seen = true
		} else {
			var ignored json.RawMessage
			if d.Decode(&ignored) != nil {
				return ""
			}
		}
	}
	text := plainPreviewText(string(title))
	if strings.EqualFold(text, "YouTube") || strings.EqualFold(text, id) || addressOnly(text) ||
		strings.EqualFold(text, "Watch "+id) || strings.EqualFold(text, "Watch "+id+" on YouTube") {
		return ""
	}
	return boundedPreviewText(text, 200)
}
