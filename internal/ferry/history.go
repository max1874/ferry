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
type historyPage struct {
	messagePage
	historyCursors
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
	var p historyPage
	// The first read pins the same snapshot as the page. AUTOINCREMENT marks
	// survive a latest message/edit/favorite being cascade-deleted.
	err = tx.QueryRowContext(ctx, `SELECT
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='messages'),0),
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='message_edits'),0),
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='message_favorites'),0),
 COALESCE((SELECT MAX(sequence) FROM retractions),0)`).Scan(&p.NextCursor, &p.NextEditCursor, &p.NextFavoriteCursor, &p.NextRetractionCursor)
	if err != nil {
		return historyPage{}, err
	}
	p.messagePage, err = readMessagePage(ctx, tx, q.before, q.limit, q.favoritesOnly, "")
	if err != nil {
		return historyPage{}, err
	}
	return p, tx.Commit()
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
