package ferry

import (
	"context"
	"database/sql"
)

func (s *Store) beginCatalogWrite(ctx context.Context) (*sql.Tx, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE devices SET name=name WHERE 0`); err != nil {
		tx.Rollback()
		return nil, err
	}
	return tx, nil
}
func requireCatalogWriter(ctx context.Context, tx *sql.Tx, deviceID string) error {
	var live bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id=?)`, deviceID).Scan(&live); err != nil {
		return err
	}
	if !live {
		return ErrUnauthorized
	}
	return nil
}

// Content requests may spend a long time reading their body after the Bearer
// middleware admits them. Recheck the exact credential under the writer lock:
// revocation or regeneration must win before a later mutation can commit.
func (s *Store) beginContentWrite(ctx context.Context) (*sql.Tx, error) {
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return nil, err
	}
	credential, delegated := ctx.Value(integrationContextKey{}).(integrationCredential)
	if !delegated {
		return tx, nil
	}
	owner, hasOwner := ctx.Value(deviceContextKey{}).(Device)
	if !hasOwner || credential.scope != "read_write" {
		tx.Rollback()
		return nil, ErrUnauthorized
	}
	var live bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM integration_tokens i JOIN devices d ON d.id=i.device_id
		WHERE i.id=? AND i.token_hash=? AND i.scope='read_write' AND i.device_id=?)`,
		credential.id, credential.digest[:], owner.ID).Scan(&live)
	if err == nil && !live {
		err = ErrUnauthorized
	}
	if err != nil {
		tx.Rollback()
		return nil, err
	}
	return tx, nil
}
