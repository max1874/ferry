package ferry

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/url"
)

type messagePage struct {
	Messages        []Message        `json:"messages"`
	HasMore         bool             `json:"has_more"`
	NextBefore      int64            `json:"next_before"`
	FavoriteChanges []favoriteChange `json:"favorite_changes"`
}

type historyCursors struct {
	NextCursor           int64 `json:"next_cursor"`
	NextRetractionCursor int64 `json:"next_retraction_cursor"`
	NextEditCursor       int64 `json:"next_edit_cursor"`
	NextFavoriteCursor   int64 `json:"next_favorite_cursor"`
}

// Tag marks are separate from the four content cursors: tags_revision names
// the server-wide catalog, not this timeline.
type historyTagMarks struct {
	NextTagCursor int64  `json:"next_tag_cursor"`
	TagsRevision  string `json:"tags_revision"`
}

type historyPage struct {
	messagePage
	historyCursors
	historyTagMarks
}

type pageReader interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

// Read the current message, last edit and explicit star state in one statement.
// History seeks directly into the requested view, including when stars are very
// sparse. Search adds its existing content predicates in creation order.
func readMessagePage(ctx context.Context, db pageReader, before int64, limit int, favoritesOnly bool, filter string, filterArgs ...any) (messagePage, error) {
	index, visible := "history_live_sequence", "m.history_starred IS NOT NULL"
	if favoritesOnly {
		index, visible = "history_star_sequence", "m.history_starred=1"
	}
	query := `SELECT ` + messageColumns + `, COALESCE(f.favorite,0), COALESCE(f.sequence,0)
		FROM messages m INDEXED BY ` + index + ` JOIN timelines t ON t.id=m.timeline_id
		LEFT JOIN message_edits e ON e.message_id=m.id LEFT JOIN message_favorites f ON f.message_id=m.id
		WHERE m.timeline_id=? AND ` + visible
	args := []any{timelineID(ctx)}
	if before != 0 {
		query += ` AND m.sequence < ?`
		args = append(args, before)
	}
	args = append(args, filterArgs...)
	rows, err := db.QueryContext(ctx, query+filter+` ORDER BY m.sequence DESC LIMIT ?`, append(args, limit+1)...)
	if err != nil {
		return messagePage{}, err
	}
	defer rows.Close()
	page := messagePage{Messages: []Message{}, FavoriteChanges: []favoriteChange{}}
	for rows.Next() {
		if len(page.Messages) == limit {
			page.HasMore = true
			page.NextBefore = page.Messages[limit-1].Sequence
			break // lookahead is not part of this page's messages or star state
		}
		var star favoriteChange
		m, _, err := scanMessage(rows, &star.Favorite, &star.Sequence)
		if err != nil {
			return messagePage{}, err
		}
		// Reply controls belong to the active conversation, never a search
		// result or favorite. Keep the plain text and assistant attribution.
		if favoritesOnly || filter != "" {
			m.ReplyMarkup = nil
		}
		page.Messages = append(page.Messages, m)
		if star.Sequence != 0 {
			star.ID = m.ID
			page.FavoriteChanges = append(page.FavoriteChanges, star)
		}
	}
	return page, rows.Err()
}

type historyQuery struct {
	favoritesOnly bool
	before        int64
	limit         int
}

func parseHistoryQuery(q url.Values) (historyQuery, error) {
	for key, values := range q {
		if (key != "history" && key != "before" && key != "limit") || len(values) != 1 || values[0] == "" {
			return historyQuery{}, errors.New("expected only history, before and limit, each with one non-empty value")
		}
	}
	mode := q.Get("history")
	if mode != "timeline" && mode != "favorites" {
		return historyQuery{}, errors.New("history must be timeline or favorites")
	}
	before, err := parseNonNegativeInt64(q.Get("before"), 0)
	if err != nil || q.Has("before") && before == 0 {
		return historyQuery{}, errors.New("before must be a positive creation sequence")
	}
	limit, err := parseBoundedInt(q.Get("limit"), 50, 1, 100)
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

func (s *server) listHistory(w http.ResponseWriter, r *http.Request, values url.Values) {
	q, err := parseHistoryQuery(values)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
		return
	}
	page, err := s.store.history(r.Context(), q)
	if err != nil {
		s.domainError(w, err)
		return
	}
	markCurrentSender(page.Messages, currentDevice(r).ID)
	writeJSON(w, http.StatusOK, page)
}
