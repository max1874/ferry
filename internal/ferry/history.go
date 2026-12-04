package ferry

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/url"
)

type historyCursors struct {
	NextCursor           int64 `json:"next_cursor"`
	NextRetractionCursor int64 `json:"next_retraction_cursor"`
	NextEditCursor       int64 `json:"next_edit_cursor"`
	NextFavoriteCursor   int64 `json:"next_favorite_cursor"`
}

// Tag marks are independent from the four content cursors; tags_revision is server-wide.
type historyTagMarks struct {
	NextTagCursor int64  `json:"next_tag_cursor"`
	TagsRevision  string `json:"tags_revision"`
}
type historyPage struct {
	messagePage
	historyCursors
	historyTagMarks
}
type historyQuery struct {
	favoritesOnly bool
	before        int64
	limit         int
}

func parseHistoryQuery(v url.Values) (historyQuery, error) {
	for key, values := range v {
		if (key != "history" && key != "before" && key != "limit") || len(values) != 1 || values[0] == "" {
			return historyQuery{}, errors.New("expected only history, before and limit, each with one non-empty value")
		}
	}
	mode := v.Get("history")
	if mode != "timeline" && mode != "favorites" {
		return historyQuery{}, errors.New("history must be timeline or favorites")
	}
	before, err := parseNonNegativeInt64(v.Get("before"), 0)
	if err != nil || v.Has("before") && before == 0 {
		return historyQuery{}, errors.New("before must be a positive creation sequence")
	}
	limit, err := parseBoundedInt(v.Get("limit"), 50, 1, 100)
	if err != nil {
		return historyQuery{}, errors.New("limit must be an integer from 1 to 100")
	}
	return historyQuery{favoritesOnly: mode == "favorites", before: before, limit: limit}, nil
}

func (s *Store) history(ctx context.Context, q historyQuery) (historyPage, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return historyPage{}, err
	}
	defer tx.Rollback()
	var page historyPage
	// The first read pins the snapshot, including writes by a second SQLite
	// connection. These are whole-timeline marks, not maxima of this page.
	err = tx.QueryRowContext(ctx, `SELECT message_cursor, edit_cursor, favorite_cursor,
		(SELECT COALESCE(MAX(sequence),0) FROM retractions WHERE timeline_id=t.id),
		tag_cursor, (SELECT revision FROM tag_catalog WHERE singleton=1)
		FROM timelines t WHERE id=?`, timelineID(ctx)).Scan(&page.NextCursor, &page.NextEditCursor, &page.NextFavoriteCursor, &page.NextRetractionCursor,
		&page.NextTagCursor, &page.TagsRevision)
	if errors.Is(err, sql.ErrNoRows) {
		return historyPage{}, ErrTimelineNotFound
	}
	if err != nil {
		return historyPage{}, err
	}
	page.messagePage, err = readMessagePage(ctx, tx, q.before, q.limit, q.favoritesOnly, "")
	if err != nil {
		return historyPage{}, err
	}
	return page, tx.Commit()
}

func (s *server) listHistory(w http.ResponseWriter, r *http.Request, v url.Values) {
	q, err := parseHistoryQuery(v)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	p, err := s.store.history(r.Context(), q)
	if err != nil {
		s.internalError(w, err)
		return
	}
	markCurrentSender(p.Messages, currentDevice(r).ID)
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, p)
}
