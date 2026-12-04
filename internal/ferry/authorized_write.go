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
