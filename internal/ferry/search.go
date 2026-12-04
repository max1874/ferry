package ferry

import (
	"context"
	"database/sql/driver"
	"errors"
	"modernc.org/sqlite"
	"net/http"
	"net/url"
	"strings"
	"unicode"
	"unicode/utf8"
)

func init() {
	sqlite.MustRegisterFunction("ferry_contains_folded", &sqlite.FunctionImpl{
		NArgs: 2, Deterministic: true, VolatileArgs: true,
		Scalar: func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
			text, ok := args[0].(string)
			needle, okNeedle := args[1].(string)
			return ok && okNeedle && strings.Contains(searchFold(text), needle), nil
		},
	})
}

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

type searchQuery struct {
	text   string
	before int64
	limit  int
}

func parseSearchQuery(rawQuery string) (searchQuery, error) {
	values, err := url.ParseQuery(rawQuery)
	if err != nil {
		return searchQuery{}, errors.New("invalid search query encoding")
	}
	for key, v := range values {
		if (key != "q" && key != "before" && key != "limit" && key != "kind") || len(v) != 1 || (key != "q" && v[0] == "") {
			return searchQuery{}, errors.New("expected only q, before, limit and kind=all")
		}
	}
	if values.Has("kind") && values.Get("kind") != "all" {
		return searchQuery{}, errors.New("kind must be all")
	}
	q := searchQuery{text: strings.TrimSpace(values.Get("q"))}
	if q.text == "" || !utf8.ValidString(q.text) || len(q.text) > 256 {
		return searchQuery{}, errors.New("q must contain 1 to 256 UTF-8 bytes after trimming")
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
	return s.snapshotMessagePage(ctx, q.before, q.limit, false, ` AND ferry_contains_folded(COALESCE(m.text_body,m.file_name),?)`, searchFold(q.text))
}

func (s *server) searchMessages(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := parseSearchQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	page, err := s.store.search(r.Context(), q)
	if err != nil {
		s.internalError(w, err)
		return
	}
	markCurrentSender(page.Messages, currentDevice(r).ID)
	writeJSON(w, 200, page)
}
