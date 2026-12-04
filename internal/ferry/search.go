package ferry

import (
	"context"
	"database/sql/driver"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"path"
	"regexp"
	"slices"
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
	q, err := url.ParseQuery(rawQuery)
	if err != nil {
		return searchQuery{}, errors.New("invalid search query encoding")
	}
	// kind and tag may repeat (OR within each, AND between them); a single value reads as before.
	for key, values := range q {
		repeatable := key == "kind" || key == "tag"
		if (key != "q" && !repeatable && key != "before" && key != "limit") || (!repeatable && len(values) != 1) || (key != "q" && slices.Contains(values, "")) {
			return searchQuery{}, errors.New("expected only q, kind, tag, before and limit; only kind and tag may repeat")
		}
		if len(values) != len(slices.Compact(slices.Sorted(slices.Values(values)))) {
			return searchQuery{}, errors.New("a repeated kind or tag must not repeat a value")
		}
	}
	query := searchQuery{text: strings.TrimSpace(q.Get("q")), tags: q["tag"]}
	for _, kind := range q["kind"] {
		if _, ok := searchKinds[kind]; !ok {
			return searchQuery{}, errors.New("kind must be all, text, link, image, file, media, document, music, voice or gif")
		}
		if kind == "all" && len(q["kind"]) > 1 {
			return searchQuery{}, errors.New("kind=all cannot be combined with other kinds")
		}
		if kind != "all" {
			query.kinds = append(query.kinds, kind)
		}
	}
	if !utf8.ValidString(query.text) || len(query.text) > 256 {
		return searchQuery{}, errors.New("q must be valid UTF-8 and at most 256 bytes after trimming")
	}
	if len(query.tags) > maxTags {
		return searchQuery{}, fmt.Errorf("at most %d tags", maxTags)
	}
	for _, tag := range query.tags {
		if !validID(tag) {
			return searchQuery{}, errors.New("tag must be a tag ID")
		}
	}
	if query.text == "" && len(query.kinds) == 0 && len(query.tags) == 0 {
		return searchQuery{}, errors.New("a non-empty q, a kind filter or a tag is required")
	}
	if query.before, err = parseNonNegativeInt64(q.Get("before"), 0); err != nil {
		return searchQuery{}, errors.New("before must be a non-negative integer")
	}
	if query.limit, err = parseBoundedInt(q.Get("limit"), 50, 1, 100); err != nil {
		return searchQuery{}, errors.New("limit must be an integer from 1 to 100")
	}
	return query, nil
}

func (s *Store) search(ctx context.Context, q searchQuery) (snapshotMessagePage, error) {
	var filter string
	if len(q.kinds) > 0 {
		alternatives := make([]string, len(q.kinds))
		for i, kind := range q.kinds {
			alternatives[i] = "(1=1" + searchKinds[kind] + ")"
		}
		filter = " AND (" + strings.Join(alternatives, " OR ") + ")"
	}
	var args []any
	if q.text != "" {
		filter += ` AND ferry_contains_folded(COALESCE(m.text_body, m.file_name), ?)`
		args = append(args, searchFold(q.text))
	}
	if len(q.tags) > 0 {
		// A tag deleted since the client last read the catalog drops out (it has no
		// assignments left to match); only a filter with no remaining tag is not found.
		found := false
		for _, tag := range q.tags {
			exists, err := s.tagExists(ctx, tag)
			if err != nil {
				return snapshotMessagePage{}, err
			}
			found = found || exists
			args = append(args, tag)
		}
		if !found {
			return snapshotMessagePage{}, errTagNotFound
		}
		filter += ` AND EXISTS (SELECT 1 FROM message_tags mt WHERE mt.message_id = m.id AND mt.tag_id IN (?` + strings.Repeat(",?", len(q.tags)-1) + `))`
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
