package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
)

const maxDismissedPreviews = 128

const previewDismissalSchema = `
CREATE TABLE IF NOT EXISTS message_dismissed_previews (
	message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
	url TEXT NOT NULL,
	PRIMARY KEY (message_id, url)
);
`

const dismissedPreviewColumn = `, (SELECT json_group_array(url) FROM
	(SELECT url FROM message_dismissed_previews WHERE message_id=m.id ORDER BY url))`

func validateDismissedPreviews(urls []string) error {
	if len(urls) > maxDismissedPreviews {
		return fmt.Errorf("%w: at most %d dismissed previews are allowed", ErrTooLarge, maxDismissedPreviews)
	}
	for _, raw := range urls {
		if previewURL(raw) == nil {
			return fmt.Errorf("%w: dismissed previews must be eligible page URLs", ErrInvalid)
		}
	}
	return nil
}

func dismissMessagePreviews(ctx context.Context, tx *sql.Tx, id, text string, urls []string) error {
	if len(urls) == 0 {
		return nil
	}
	var previous string
	if err := tx.QueryRowContext(ctx, `SELECT text_body FROM messages WHERE timeline_id=? AND id=?`,
		timelineID(ctx), id).Scan(&previous); err != nil {
		return err
	}
	for _, raw := range urls {
		var already bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM message_dismissed_previews WHERE message_id=? AND url=?)`,
			id, raw).Scan(&already); err != nil {
			return err
		}
		if already {
			continue
		}
		if !messageHasPreviewLink(previous, raw) && !messageHasPreviewLink(text, raw) {
			return fmt.Errorf("%w: dismissed preview is not in this message", ErrInvalid)
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO message_dismissed_previews(message_id,url) VALUES (?,?)`, id, raw); err != nil {
			return err
		}
	}
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM message_dismissed_previews WHERE message_id=?`, id).Scan(&count); err != nil {
		return err
	}
	if count > maxDismissedPreviews {
		return fmt.Errorf("%w: at most %d dismissed previews are allowed", ErrTooLarge, maxDismissedPreviews)
	}
	return nil
}

func decodeDismissedPreviews(d *json.Decoder, urls *[]string) error {
	// [] is a valid no-op, but null and invalid Unicode must not masquerade as
	// an empty list or a different URL.
	var values []strictString
	if err := d.Decode(&values); err != nil {
		return err
	}
	if values == nil {
		return fmt.Errorf("dismissed_previews must be an array")
	}
	*urls = make([]string, len(values))
	for i, value := range values {
		(*urls)[i] = string(value)
	}
	return nil
}
