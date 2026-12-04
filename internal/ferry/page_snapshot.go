package ferry

import (
	"context"
	"database/sql"
	"errors"
)

// The four watermarks and the displayed originals belong to one read snapshot.
// A view may hand off to independent change feeds without replaying old pages.
type snapshotMessagePage struct {
	messagePage
	historyCursors
	historyTagMarks
}

func (s *Store) snapshotMessagePage(ctx context.Context, before int64, limit int, favoritesOnly bool, filter string, filterArgs ...any) (snapshotMessagePage, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return snapshotMessagePage{}, err
	}
	defer tx.Rollback()
	var p snapshotMessagePage
	// Persisted timeline marks survive cascade deletion of their newest row.
	err = tx.QueryRowContext(ctx, `SELECT message_cursor, edit_cursor, favorite_cursor,
        (SELECT COALESCE(MAX(sequence),0) FROM retractions WHERE timeline_id=t.id),
        tag_cursor, (SELECT revision FROM tag_catalog WHERE singleton=1)
        FROM timelines t WHERE id=?`, timelineID(ctx)).Scan(&p.NextCursor, &p.NextEditCursor, &p.NextFavoriteCursor, &p.NextRetractionCursor,
		&p.NextTagCursor, &p.TagsRevision)
	if errors.Is(err, sql.ErrNoRows) {
		return snapshotMessagePage{}, ErrTimelineNotFound
	}
	if err != nil {
		return snapshotMessagePage{}, err
	}
	p.messagePage, err = readMessagePage(ctx, tx, before, limit, favoritesOnly, filter, filterArgs...)
	if err != nil {
		return snapshotMessagePage{}, err
	}
	return p, tx.Commit()
}
