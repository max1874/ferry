package ferry

import (
	"context"
	"database/sql"
)

// The four watermarks and the displayed originals belong to one read snapshot.
// A view may hand off to independent change feeds without replaying old pages.
type snapshotMessagePage struct {
	messagePage
	NextCursor           int64 `json:"next_cursor"`
	NextRetractionCursor int64 `json:"next_retraction_cursor"`
	NextEditCursor       int64 `json:"next_edit_cursor"`
	NextFavoriteCursor   int64 `json:"next_favorite_cursor"`
}

func (s *Store) snapshotMessagePage(ctx context.Context, before int64, limit int, favoritesOnly bool, filter string, filterArgs ...any) (snapshotMessagePage, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return snapshotMessagePage{}, err
	}
	defer tx.Rollback()
	var p snapshotMessagePage
	// AUTOINCREMENT marks survive cascade deletion of the last visible record.
	err = tx.QueryRowContext(ctx, `SELECT
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='messages'),0),
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='message_edits'),0),
 COALESCE((SELECT seq FROM sqlite_sequence WHERE name='message_favorites'),0),
 COALESCE((SELECT MAX(sequence) FROM retractions),0)`).Scan(&p.NextCursor, &p.NextEditCursor, &p.NextFavoriteCursor, &p.NextRetractionCursor)
	if err != nil {
		return snapshotMessagePage{}, err
	}
	p.messagePage, err = readMessagePage(ctx, tx, before, limit, favoritesOnly, filter, filterArgs...)
	if err != nil {
		return snapshotMessagePage{}, err
	}
	return p, tx.Commit()
}
