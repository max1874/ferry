package ferry

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func openIntegrationStore(t *testing.T, dir string) *Store {
	t.Helper()
	s, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func assertIntegrationNotFound(t *testing.T, s *Store, raw string) {
	t.Helper()
	d, scope, err := s.authenticateIntegration(t.Context(), raw)
	if !errors.Is(err, ErrNotFound) || d != (Device{}) || scope != "" {
		t.Fatal("expected an unknown credential with no owner or scope")
	}
}

func TestIntegrationTokenDigestRestartRotationAndCascade(t *testing.T) {
	ctx, dir := t.Context(), t.TempDir()
	s := openIntegrationStore(t, dir)
	owner := integrationTestDevice(t, s)
	peer, err := s.CreateDevice(ctx, "Peer", [32]byte{1})
	if err != nil {
		t.Fatal(err)
	}
	issued, err := s.createIntegration(ctx, owner.ID, "Reader", "read")
	if err != nil {
		t.Fatal(err)
	}
	suffix, ok := strings.CutPrefix(issued.Token, "ferry_int_")
	bits, err := base64.RawURLEncoding.DecodeString(suffix)
	if !ok || err != nil || len(bits) != 32 || base64.RawURLEncoding.EncodeToString(bits) != suffix ||
		issued.Last4 != suffix[len(suffix)-4:] {
		t.Fatal("issued token or last4 is not canonical")
	}
	var stored []byte
	err = s.db.QueryRowContext(ctx, `SELECT token_hash FROM integration_tokens WHERE id=? AND device_id=?`, issued.ID, owner.ID).Scan(&stored)
	digest := sha256.Sum256([]byte(issued.Token))
	if err != nil || !bytes.Equal(stored, digest[:]) {
		t.Fatal("stored digest does not match SHA-256 of the complete bearer")
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	disk, err := os.ReadFile(filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(disk, []byte(suffix)) || bytes.Contains(disk, bits) {
		t.Fatal("secret persisted in database")
	}
	s = openIntegrationStore(t, dir)
	got, scope, err := s.authenticateIntegration(ctx, issued.Token)
	if err != nil || got != owner || scope != "read" {
		t.Fatal("restart lost the integration owner or scope")
	}
	entries, err := s.listIntegrations(ctx)
	if err != nil || len(entries) != 1 || entries[0].integrationMetadata != issued.integrationMetadata || entries[0].DeviceID != owner.ID {
		t.Fatal("restart lost integration metadata")
	}
	for _, raw := range []string{"", suffix, issued.Token + "=", issued.Token[:len(issued.Token)-1], "ferry_int_" + strings.Repeat("A", 43)} {
		assertIntegrationNotFound(t, s, raw)
	}
	rotated, err := s.regenerateIntegration(ctx, owner.ID, issued.ID)
	if err != nil || rotated.Token == issued.Token || rotated.ID != issued.ID || rotated.Name != "Reader" ||
		rotated.Scope != "read" || len(rotated.Last4) != 4 || !strings.HasSuffix(rotated.Token, rotated.Last4) {
		t.Fatal("rotation failed to replace the credential in place")
	}
	assertIntegrationNotFound(t, s, issued.Token)
	got, scope, err = s.authenticateIntegration(ctx, rotated.Token)
	if err != nil || got != owner || scope != "read" {
		t.Fatal("rotated token did not authenticate")
	}
	other, err := s.createIntegration(ctx, peer.ID, "Sender", "read_write")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.DeleteDevice(ctx, peer.ID, owner.ID); err != nil {
		t.Fatal(err)
	}
	assertIntegrationNotFound(t, s, rotated.Token)
	var remaining int
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM integration_tokens WHERE device_id=?`, owner.ID).Scan(&remaining); err != nil || remaining != 0 {
		t.Fatal("deleting owner did not delete its integration row")
	}
	if _, err := s.createIntegration(ctx, owner.ID, "New", "read"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("stale owner create error = %v", err)
	}
	got, scope, err = s.authenticateIntegration(ctx, other.Token)
	if err != nil || got != peer || scope != "read_write" {
		t.Fatal("deleting owner disturbed another device's integration")
	}
}

func TestIntegrationTokenConcurrentPerDeviceCap(t *testing.T) {
	ctx, dir := t.Context(), t.TempDir()
	// Two connections exercise SQLite's write admission, not just db.SetMaxOpenConns(1).
	stores := []*Store{openIntegrationStore(t, dir), openIntegrationStore(t, dir)}
	s := stores[0]
	owner := integrationTestDevice(t, s)
	peer, err := s.CreateDevice(ctx, "Peer", [32]byte{1})
	if err != nil {
		t.Fatal(err)
	}
	const attempts = 40
	start, results := make(chan struct{}), make(chan error, attempts)
	for i := range attempts {
		go func() {
			<-start
			_, err := stores[i%2].createIntegration(ctx, owner.ID, "Reader", "read")
			results <- err
		}()
	}
	close(start)
	var accepted int
	for range attempts {
		err := <-results
		switch {
		case err == nil:
			accepted++
		case errors.Is(err, errIntegrationLimit):
		default:
			t.Fatalf("unexpected concurrent create error: %v", err)
		}
	}
	entries, err := s.listIntegrations(ctx)
	if accepted != 32 || err != nil || len(entries) != accepted {
		t.Fatalf("created %d tokens; listed %d, err = %v", accepted, len(entries), err)
	}
	if _, err := s.createIntegration(ctx, peer.ID, "Reader", "read"); err != nil {
		t.Fatalf("another device shared the cap: %v", err)
	}
	if err := s.revokeIntegration(ctx, entries[0].ID); err != nil {
		t.Fatal(err)
	}
	if _, err := s.createIntegration(ctx, owner.ID, "Reader", "read"); err != nil {
		t.Fatalf("revocation did not free a slot: %v", err)
	}
}

func integrationTestDevice(t *testing.T, s *Store) Device {
	t.Helper()
	d, err := s.CreateDevice(t.Context(), "Test Mac", [32]byte{})
	if err != nil {
		t.Fatal(err)
	}
	return d
}
