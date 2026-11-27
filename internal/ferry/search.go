package ferry

import (
	"context"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"modernc.org/sqlite"
)

func init() {
	// VolatileArgs provides length-delimited TEXT, including embedded NULs.
	// Neither predicate retains its arguments or returns a view of them.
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

type searchQuery struct {
	text   string
	kind   string
	before int64
	limit  int
}

var searchKinds = map[string]string{
	"all":   "",
	"text":  ` AND m.kind = 'text'`,
	"link":  ` AND m.kind = 'text' AND ferry_has_http_url(m.text_body)`,
	"image": ` AND m.kind = 'file' AND m.media_type GLOB 'image/*'`,
	"file":  ` AND m.kind = 'file' AND m.media_type NOT GLOB 'image/*'`,
}

func parseSearchQuery(rawQuery string) (searchQuery, error) {
	q, err := url.ParseQuery(rawQuery)
	if err != nil {
		return searchQuery{}, errors.New("invalid search query encoding")
	}
	for key, values := range q {
		if (key != "q" && key != "kind" && key != "before" && key != "limit") || len(values) != 1 || (key != "q" && values[0] == "") {
			return searchQuery{}, errors.New("expected only q, kind, before and limit, each at most once")
		}
	}
	query := searchQuery{text: strings.TrimSpace(q.Get("q")), kind: q.Get("kind")}
	if !q.Has("kind") {
		query.kind = "all"
	}
	if _, ok := searchKinds[query.kind]; !ok {
		return searchQuery{}, errors.New("kind must be all, text, link, image or file")
	}
	if !utf8.ValidString(query.text) || len(query.text) > 256 {
		return searchQuery{}, errors.New("q must be valid UTF-8 and at most 256 bytes after trimming")
	}
	if query.text == "" && query.kind == "all" {
		return searchQuery{}, errors.New("a non-empty q or a kind filter is required")
	}
	if query.before, err = parseNonNegativeInt64(q.Get("before"), 0); err != nil {
		return searchQuery{}, errors.New("before must be a non-negative integer")
	}
	if query.limit, err = parseBoundedInt(q.Get("limit"), 50, 1, 100); err != nil {
		return searchQuery{}, errors.New("limit must be an integer from 1 to 100")
	}
	return query, nil
}

type searchPage struct {
	Messages   []Message `json:"messages"`
	HasMore    bool      `json:"has_more"`
	NextBefore int64     `json:"next_before"`
}

func (s *Store) search(ctx context.Context, q searchQuery) (searchPage, error) {
	query := selectMessage + `WHERE m.timeline_id = ? AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)` + searchKinds[q.kind]
	args := []any{timelineID(ctx)}
	if q.before != 0 {
		query += ` AND m.sequence < ?`
		args = append(args, q.before)
	}
	if q.text != "" {
		query += ` AND ferry_contains_folded(COALESCE(m.text_body, m.file_name), ?)`
		args = append(args, searchFold(q.text))
	}
	messages, err := s.queryMessages(ctx, query+` ORDER BY m.sequence DESC LIMIT ?`, append(args, q.limit+1)...)
	if err != nil {
		return searchPage{}, err
	}
	if len(messages) > q.limit {
		return searchPage{Messages: messages[:q.limit], HasMore: true, NextBefore: messages[q.limit-1].Sequence}, nil
	}
	return searchPage{Messages: messages}, nil
}

func (s *server) searchMessages(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := parseSearchQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
		return
	}
	page, err := s.store.search(r.Context(), q)
	if err != nil {
		s.internalError(w, err)
		return
	}
	markCurrentSender(page.Messages, currentDevice(r).ID)
	writeJSON(w, http.StatusOK, page)
}
