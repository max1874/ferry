package ferry

import (
	"bufio"
	"bytes"
	"encoding/json"
	"html"
	"io"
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

// Only the recognized literal ID crosses the network, never the user's URL.
func youtubeWatchURL(id string) *url.URL {
	return &url.URL{Scheme: "https", Host: "www.youtube.com", Path: "/watch", RawQuery: "v=" + id}
}

func youtubeOEmbedURL(watch *url.URL) *url.URL {
	query := url.Values{"format": {"json"}, "url": {watch.String()}}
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
	return text // compare with the description before truncating for display
}

// The byte limit applies even without a closing head. Close the socket rather
// than wait for a watch body after an apparent head boundary. This early stop
// can only omit metadata; scanPreviewHead still validates every returned tag.
var watchHeadBoundary = regexp.MustCompile(`(?i)^(?:</head[\t\n\f\r ]*>|<body[\t\n\f\r />])`)

func readWatchHeadPrefix(body io.Reader) []byte {
	r := bufio.NewReader(io.LimitReader(body, previewByteLimit))
	var prefix bytes.Buffer
	start := 0
	for {
		part, err := r.ReadSlice('>')
		prefix.Write(part)
		switch err {
		case nil:
			if watchHeadBoundary.Match(bytes.TrimSpace(prefix.Bytes()[start:])) {
				return prefix.Bytes()[:start]
			}
			start = prefix.Len()
		case bufio.ErrBufferFull:
			// Continue the same fragment, bounded by the limited reader.
		case io.EOF:
			return prefix.Bytes()
		default:
			return nil
		}
	}
}

func youtubeDescription(head []byte, title, id string) string {
	var og, plain string
	displayTitle := boundedPreviewText(title, 200)
	scanPreviewHead(head, func(tag string, attrs map[string]string, _ string) {
		if tag != "meta" || og != "" {
			return
		}
		switch {
		case strings.EqualFold(attrs["property"], "og:description"):
			og = videoDescriptionText(attrs["content"], title, displayTitle, id)
		case strings.EqualFold(attrs["name"], "description") && plain == "":
			plain = videoDescriptionText(attrs["content"], title, displayTitle, id)
		}
	})
	if og != "" {
		return og
	}
	return plain
}

func videoDescriptionText(content, title, displayTitle, id string) string {
	if !utf8.ValidString(content) {
		return ""
	}
	var lines []string
	for _, raw := range strings.FieldsFunc(html.UnescapeString(content), func(r rune) bool {
		return r == '\n' || r == '\r' || r == '\u2028' || r == '\u2029'
	}) {
		line := plainPreviewText(raw)
		if line == "" || strings.EqualFold(line, title) || strings.EqualFold(line, displayTitle) || strings.EqualFold(line, id) || videoBoilerplate(line, title, id) {
			continue
		}
		// One or more standalone addresses are not descriptive prose.
		for word := range strings.FieldsSeq(line) {
			if !addressOnly(strings.Trim(word, `()<>"'.,;`)) {
				lines = append(lines, line)
				break
			}
		}
	}
	text := strings.Join(lines, " ")
	if strings.EqualFold(text, title) || strings.EqualFold(text, displayTitle) || videoBoilerplate(text, title, id) {
		return ""
	}
	return boundedPreviewText(text, 400)
}

func videoBoilerplate(text, title, id string) bool {
	s := strings.ToLower(strings.TrimRight(text, ".!…"))
	switch s {
	case "youtube", "youtube video", "watch on youtube", "watch this video on youtube", "before you continue to youtube":
		return true
	}
	// Common publisher defaults vary in punctuation and regional spelling.
	generic := strings.ReplaceAll(strings.TrimSuffix(s, " on youtube"), ",", "")
	switch generic {
	case "share your videos with friends family and the world",
		"enjoy the videos and music you love upload original content and share it all with friends family and the world",
		"enjoy the videos and music that you love upload original content and share it all with friends family and the world":
		return true
	}
	if subject, ok := strings.CutPrefix(s, "watch "); ok {
		subject = strings.TrimSuffix(subject, " on youtube")
		return strings.EqualFold(subject, id) || strings.EqualFold(subject, title)
	}
	name, ok := strings.CutSuffix(s, " - youtube")
	return ok && strings.EqualFold(name, title)
}
