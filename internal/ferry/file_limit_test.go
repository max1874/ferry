package ferry

import (
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
)

const fileLimitPath = "/api/v1/settings/file-limit"

func joinTestDevice(t *testing.T, h http.Handler, name string) claimResponse {
	t.Helper()
	w := requestJSON(t, h, http.MethodPost, "/api/v1/access/join", fmt.Sprintf(`{"device_name":%q,"password":""}`, name))
	assertStatus(t, w, http.StatusCreated)
	return decodeClaim(t, w)
}

func TestFileLimitSettingsConflictValidationAndPersistence(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := joinTestDevice(t, h, "Owner"), joinTestDevice(t, h, "Peer")
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, fileLimitPath, "", ""), http.StatusUnauthorized)
	get := authenticatedRequest(t, h, http.MethodGet, fileLimitPath, "", owner.Token)
	assertStatus(t, get, http.StatusOK)
	var setting fileLimitSetting
	decodeResponse(t, get, &setting)
	if setting.MaxFileBytes != DefaultMaxFileBytes {
		t.Fatalf("default = %d", setting.MaxFileBytes)
	}
	put := func(token string, value, expected int64) {
		t.Helper()
		w := authenticatedRequest(t, h, http.MethodPut, fileLimitPath, fmt.Sprintf(`{"max_file_bytes":%d,"expected_max_file_bytes":%d}`, value, expected), token)
		assertStatus(t, w, http.StatusOK)
	}
	put(owner.Token, MaxFileBytes, DefaultMaxFileBytes)
	conflict := authenticatedRequest(t, h, http.MethodPut, fileLimitPath, fmt.Sprintf(`{"max_file_bytes":1,"expected_max_file_bytes":%d}`, DefaultMaxFileBytes), peer.Token)
	assertStatus(t, conflict, http.StatusConflict)
	if errorCode(t, conflict) != "file_limit_changed" {
		t.Fatalf("conflict = %s", conflict.Body)
	}
	for _, value := range []string{"0", "-1", "null", "1.5", fmt.Sprint(MaxFileBytes + 1)} {
		w := authenticatedRequest(t, h, http.MethodPut, fileLimitPath, fmt.Sprintf(`{"max_file_bytes":%s,"expected_max_file_bytes":%d}`, value, MaxFileBytes), owner.Token)
		assertStatus(t, w, http.StatusBadRequest)
	}
	put(peer.Token, 1, MaxFileBytes)
	session := authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", owner.Token)
	assertStatus(t, session, http.StatusOK)
	decodeResponse(t, session, &setting)
	if setting.MaxFileBytes != 1 {
		t.Fatalf("session limit = %d", setting.MaxFileBytes)
	}
	if err := store.DeleteDevice(t.Context(), owner.Device.ID, peer.Device.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.setMaxFileBytes(t.Context(), peer.Device.ID, 2, 1); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked write = %v", err)
	}
	dir := filepath.Dir(store.blobsDir)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if value, err := reopened.maxFileBytes(t.Context()); err != nil || value != 1 {
		t.Fatalf("persisted limit = %d, %v", value, err)
	}
}

func TestUploadKeepsTheLimitCapturedBeforeStreaming(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Uploader").Device
	if _, err := store.setMaxFileBytes(t.Context(), device.ID, 8, DefaultMaxFileBytes); err != nil {
		t.Fatal(err)
	}
	started, release := make(chan struct{}), make(chan struct{})
	result := make(chan error, 1)
	go func() {
		_, err := store.CreateFileForDevice(t.Context(), device, "in-flight.bin", "application/octet-stream", &gatedReader{started: started, release: release, data: []byte("12345678")})
		result <- err
	}()
	<-started
	_, err := store.setMaxFileBytes(t.Context(), device.ID, 2, 8)
	close(release)
	if err != nil {
		t.Fatal(err)
	}
	if err := <-result; err != nil {
		t.Fatalf("in-flight upload = %v", err)
	}
	if _, err := store.CreateFileForDevice(t.Context(), device, "next.bin", "application/octet-stream", strings.NewReader("123")); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("next upload = %v", err)
	}
	messages, _, err := store.ListMessages(t.Context(), 0, 10)
	if err != nil || len(messages) != 1 || messages[0].File.Size != 8 {
		t.Fatalf("messages = %#v, %v", messages, err)
	}
}
