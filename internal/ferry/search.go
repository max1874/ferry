package ferry

import (
	"context"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/url"
	"path"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"modernc.org/sqlite"
)

func init() {
	// VolatileArgs provides length-delimited TEXT, including embedded NULs.
	// No function retains its arguments or returns a view of them.
	sqlite.MustRegisterFunction("ferry_contains_folded", &sqlite.FunctionImpl{
		NArgs: 2, Deterministic: true, VolatileArgs: true,
		Scalar: func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
			text, ok := args[0].(string)
			needle, okNeedle := args[1].(string) // folded once per search
			return ok && okNeedle && strings.Contains(searchFold(text), needle), nil
		},
	})
	sqlite.MustRegisterFunction("ferry_has_http_url", &sqlite.FunctionImpl{
		NArgs: 1, Deterministic: true, VolatileArgs: true,
		Scalar: func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
			text, ok := args[0].(string)
			return ok && hasHTTPURL(text), nil
		},
	})
	sqlite.MustRegisterFunction("ferry_attachment_kind", &sqlite.FunctionImpl{
		NArgs: 2, Deterministic: true, VolatileArgs: true,
		Scalar: func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
			name, nameOK := args[0].(string)
			mediaType, typeOK := args[1].(string)
			if !nameOK || !typeOK {
				return nil, nil
			}
			return searchAttachmentKind(name, mediaType), nil
		},
	})
}

// Use the smallest rune in each Unicode simple-fold cycle. Lowercasing alone
// misses equivalents such as Greek final sigma. No accent or token rewriting.
func searchFold(s string) string {
	return strings.Map(func(r rune) rune {
		if r < utf8.RuneSelf {
			if 'a' <= r && r <= 'z' {
				return r - ('a' - 'A')
			}
			return r
		}
		next := unicode.SimpleFold(r)
		for next > r {
			r = next
			next = unicode.SimpleFold(r)
		}
		return next
	}, s)
}

// Link classification is local; no resolution, network request or provider list.
var httpURLToken = regexp.MustCompile(`(?i)\bhttps?://[^\p{Z}\p{Cc}<>"']+`)

func hasHTTPURL(text string) bool {
	for {
		pos := httpURLToken.FindStringIndex(text)
		if pos == nil {
			return false
		}
		token := strings.TrimRight(text[pos[0]:pos[1]], ".,;!?)}")
		u, err := url.Parse(token)
		if err == nil && u.Hostname() != "" {
			return true
		}
		text = text[pos[1]:]
	}
}

// Match the uploaded basename, not a local temporary path or an arbitrary
// "voice" prefix. Web and Android use timestamps; iOS uses a UUID prefix.
// The Web capture-picker fallback keeps the picked filename.
var recorderName = regexp.MustCompile(`^(?:` +
	`Voice-\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}-\d{3}Z\.(?:m4a|ogg|weba)|` +
	`Voice \d{4}-\d{2}-\d{2} \d{2}-\d{2}-\d{2}\.m4a|` +
	`voice-[0-9a-f]{8}\.m4a)$`)

// The store has already normalized the basename and MIME type at upload.
// These are browsing categories, not file validation or a playback allowlist.
func searchAttachmentKind(name, mediaType string) string {
	if mediaType == "application/octet-stream" || mediaType == "binary/octet-stream" {
		ext := strings.ToLower(path.Ext(name))
		switch ext {
		case ".gif":
			return "gif"
		case ".jpg", ".jpeg", ".jfif", ".png", ".apng", ".webp", ".avif", ".heic", ".heif", ".tif", ".tiff", ".bmp", ".svg", ".ico",
			".avi", ".mpg", ".mpeg", ".wmv", ".3gp", ".3g2":
			return "media"
		case ".aif", ".aiff", ".amr", ".wma", ".mid", ".midi", ".m4b":
			return "music"
		}
		mediaType = playbackTypeByExt(ext)
	}
	switch {
	case mediaType == "image/gif":
		return "gif"
	case strings.HasPrefix(mediaType, "image/"), strings.HasPrefix(mediaType, "video/"):
		return "media"
	case strings.HasPrefix(mediaType, "audio/"):
		if recorderName.MatchString(name) && canonicalPlaybackType(mediaType) == playbackTypeByExt(path.Ext(name)) {
			return "voice"
		}
		return "music"
	default:
		return "document"
	}
}

const attachmentFilter = ` AND m.kind = 'file' AND ferry_attachment_kind(m.file_name, m.media_type) = `

var searchKinds = map[string]string{
	"all":      "",
	"text":     ` AND m.kind = 'text'`,
	"link":     ` AND m.kind = 'text' AND ferry_has_http_url(m.text_body)`,
	"image":    ` AND m.kind = 'file' AND m.media_type GLOB 'image/*'`,
	"file":     ` AND m.kind = 'file' AND m.media_type NOT GLOB 'image/*'`,
	"media":    attachmentFilter + `'media'`,
	"document": attachmentFilter + `'document'`,
	"music":    attachmentFilter + `'music'`,
	"voice":    attachmentFilter + `'voice'`,
	"gif":      attachmentFilter + `'gif'`,
}

type searchQuery struct {
	text   string
	kinds  []string
	tags   []string
	before int64
	limit  int
}

func parseSearchQuery(rawQuery string) (searchQuery, error) {
	values, err := url.ParseQuery(rawQuery)
	if err != nil {
		return searchQuery{}, errors.New("invalid search query encoding")
	}
	for key, v := range values {
		if (key != "q" && key != "before" && key != "limit" && key != "kind" && key != "tag") || len(v) != 1 || (key != "q" && v[0] == "") {
			return searchQuery{}, errors.New("expected only q, kind, tag, before and limit, each at most once")
		}
	}
	q := searchQuery{text: strings.TrimSpace(values.Get("q")), tags: values["tag"]}
	kind := values.Get("kind")
	if kind == "" {
		kind = "all"
	}
	if _, ok := searchKinds[kind]; !ok {
		return searchQuery{}, errors.New("kind must be all, text, link, image, file, media, document, music, voice or gif")
	}
	if kind != "all" {
		q.kinds = []string{kind}
	}
	if !utf8.ValidString(q.text) || len(q.text) > 256 {
		return searchQuery{}, errors.New("q must be valid UTF-8 and at most 256 bytes after trimming")
	}
	for _, tag := range q.tags {
		if !validID(tag) {
			return searchQuery{}, errors.New("tag must be a tag ID")
		}
	}
	if q.text == "" && len(q.kinds) == 0 && len(q.tags) == 0 {
		return searchQuery{}, errors.New("a non-empty q, a kind filter or a tag is required")
	}
	if q.before, err = parseNonNegativeInt64(values.Get("before"), 0); err != nil {
		return searchQuery{}, errors.New("before must be a non-negative integer")
	}
	if q.limit, err = parseBoundedInt(values.Get("limit"), 50, 1, 100); err != nil {
		return searchQuery{}, errors.New("limit must be an integer from 1 to 100")
	}
	return q, nil
}

func (s *Store) search(ctx context.Context, q searchQuery) (snapshotMessagePage, error) {
	var filter string
	var args []any
	if len(q.kinds) > 0 {
		filter = searchKinds[q.kinds[0]]
	}
	if q.text != "" {
		filter += ` AND ferry_contains_folded(COALESCE(m.text_body,m.file_name),?)`
		args = append(args, searchFold(q.text))
	}
	if len(q.tags) > 0 {
		exists, err := s.tagExists(ctx, q.tags[0])
		if err != nil {
			return snapshotMessagePage{}, err
		}
		if !exists {
			return snapshotMessagePage{}, errTagNotFound
		}
		filter += ` AND EXISTS (SELECT 1 FROM message_tags mt WHERE mt.message_id = m.id AND mt.tag_id = ?)`
		args = append(args, q.tags[0])
	}
	return s.snapshotMessagePage(ctx, q.before, q.limit, false, filter, args...)
}

func (s *server) searchMessages(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := parseSearchQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
		return
	}
	page, err := s.store.search(r.Context(), q)
	if errors.Is(err, errTagNotFound) {
		writeError(w, http.StatusNotFound, "not_found", err.Error())
		return
	}
	if err != nil {
		s.domainError(w, err)
		return
	}
	markCurrentSender(page.Messages, currentDevice(r).ID)
	writeJSON(w, http.StatusOK, page)
}
