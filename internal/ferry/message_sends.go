package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/http"
	"time"
)

// A phone's system uploads a share after the share sheet closes, and repeats the request by itself when the
// connection drops before the answer. X-Ferry-Send-ID names the send, so a repeat stores nothing twice.
const messageSendsSchema = `
CREATE TABLE IF NOT EXISTS message_sends (
    device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    send_id TEXT NOT NULL CHECK(length(send_id) = 32),
    created_at INTEGER NOT NULL,
    PRIMARY KEY (device_id, send_id)
) WITHOUT ROWID;`

// Longer than any client keeps a share it could repeat.
const messageSendRetention = 90 * 24 * time.Hour

var errAlreadySent = errors.New("this message was already sent")

type sendContextKey struct{}

func withSendID(r *http.Request) (context.Context, error) {
	values := r.Header.Values("X-Ferry-Send-ID")
	if len(values) == 0 {
		return r.Context(), nil
	}
	if len(values) != 1 || !validID(values[0]) {
		return nil, fmt.Errorf("%w: X-Ferry-Send-ID must be one 32-character lowercase hexadecimal value", ErrInvalid)
	}
	return context.WithValue(r.Context(), sendContextKey{}, values[0]), nil
}

// recordSend belongs to the transaction that inserts the message: both are stored or neither.
func recordSend(ctx context.Context, tx *sql.Tx, deviceID string) error {
	id, named := ctx.Value(sendContextKey{}).(string)
	if !named || deviceID == "" {
		return nil
	}
	now := time.Now()
	if _, err := tx.ExecContext(ctx, `DELETE FROM message_sends WHERE created_at < ?`, now.Add(-messageSendRetention).Unix()); err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO message_sends(device_id, send_id, created_at) VALUES(?, ?, ?) ON CONFLICT DO NOTHING`, deviceID, id, now.Unix())
	if err != nil {
		return err
	}
	if added, err := result.RowsAffected(); err != nil {
		return err
	} else if added == 0 {
		return errAlreadySent
	}
	return nil
}
