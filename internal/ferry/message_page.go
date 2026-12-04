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

type pageReader interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

// One statement reads message content, the current edit and its explicit star.
// The lookahead determines completion without losing a boundary row.
func readMessagePage(ctx context.Context, db pageReader, before int64, limit int, favoritesOnly bool, filter string, filterArgs ...any) (messagePage, error) {
	query := `SELECT ` + modernMessageColumns + `, COALESCE(f.favorite,0), COALESCE(f.sequence,0)
 FROM messages m JOIN timelines t ON t.id=m.timeline_id LEFT JOIN message_edits e ON e.message_id=m.id
 LEFT JOIN message_favorites f ON f.message_id=m.id
 WHERE m.timeline_id=? AND NOT EXISTS (SELECT 1 FROM retractions r WHERE r.message_id=m.id)`
	args := []any{timelineID(ctx)}
	if favoritesOnly {
		query += ` AND f.favorite=1`
	}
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
			break
		}
		var star favoriteChange
		m, _, err := scanModernMessage(rows, &star.Favorite, &star.Sequence)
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

func pageQuery(values url.Values) (int64, int, error) {
	for key, v := range values {
		if (key != "before" && key != "limit") || len(v) != 1 || v[0] == "" {
			return 0, 0, errors.New("expected only before and limit, each with one non-empty value")
		}
	}
	before, err := parseNonNegativeInt64(values.Get("before"), 0)
	if err != nil {
		return 0, 0, errors.New("before must be a non-negative integer")
	}
	limit, err := parseBoundedInt(values.Get("limit"), 50, 1, 100)
	if err != nil {
		return 0, 0, errors.New("limit must be an integer from 1 to 100")
	}
	return before, limit, nil
}

func (s *server) listFavorites(w http.ResponseWriter, r *http.Request) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid favorites query")
		return
	}
	before, limit, err := pageQuery(values)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	page, err := s.store.snapshotMessagePage(r.Context(), before, limit, true, "")
	if err != nil {
		s.internalError(w, err)
		return
	}
	markCurrentSender(page.Messages, currentDevice(r).ID)
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, page)
}

func markCurrentSender(messages []Message, deviceID string) {
	for i := range messages {
		messages[i].IsCurrentDevice = messages[i].SenderDeviceID == deviceID
	}
}
