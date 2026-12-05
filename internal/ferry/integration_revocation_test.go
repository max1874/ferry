package ferry

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestIntegrationRevocationStopsPendingUpload(t *testing.T) {
	for _, action := range []string{"revoke", "regenerate"} {
		t.Run(action, func(t *testing.T) {
			h, store := newRawTestApp(t, false)
			owner := joinTestDevice(t, h, "Owner")
			issued, err := store.createIntegration(t.Context(), owner.Device.ID, "Uploader", "read_write")
			if err != nil {
				t.Fatal(err)
			}
			started, release := make(chan struct{}), make(chan struct{})
			body := &gatedReader{started: started, release: release, data: []byte(uploadHeader + "pending bytes\r\n--test--\r\n")}
			r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", body)
			r.Header.Set("Authorization", "Bearer "+issued.Token)
			r.Header.Set("Content-Type", "multipart/form-data; boundary=test")
			w := httptest.NewRecorder()
			done := make(chan struct{})
			go func() { h.ServeHTTP(w, r); close(done) }()
			select {
			case <-started: // Authentication succeeded; the body has not arrived yet.
			case <-done:
				t.Fatalf("request completed before reading its body: %d", w.Code)
			}
			var replacement issuedIntegration
			if action == "revoke" {
				err = store.revokeIntegration(t.Context(), issued.ID)
			} else {
				replacement, err = store.regenerateIntegration(t.Context(), owner.Device.ID, issued.ID)
			}
			close(release)
			<-done
			if err != nil {
				t.Fatal(err)
			}
			assertStatus(t, w, http.StatusUnauthorized)
			assertNoUpload(t, store)
			if replacement.Token != "" {
				assertStatus(t, authenticatedRequest(t, h, http.MethodPost, "/api/v1/messages/text",
					`{"text":"current credential still works"}`, replacement.Token), http.StatusCreated)
			}
		})
	}
}

// Each content operation has its own transaction: an authorization admitted
// earlier must not let a retired credential commit through any of them.
func TestRetiredIntegrationCannotCommitContentChanges(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Owner")
	message, err := store.CreateTextForDevice(t.Context(), owner.Device, "keep me")
	if err != nil {
		t.Fatal(err)
	}
	var tag tagEntry
	response := authenticatedRequest(t, h, http.MethodPost, tagsPath, `{"name":"Security","color":"blue","scope":"all"}`, owner.Token)
	assertStatus(t, response, http.StatusCreated)
	decodeResponse(t, response, &tag)
	issued, err := store.createIntegration(t.Context(), owner.Device.ID, "Writer", "read_write")
	if err != nil {
		t.Fatal(err)
	}
	device, credential, err := store.integrationLogin(t.Context(), issued.Token)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.WithValue(t.Context(), deviceContextKey{}, device)
	ctx = context.WithValue(ctx, integrationContextKey{}, credential)
	if err := store.revokeIntegration(t.Context(), issued.ID); err != nil {
		t.Fatal(err)
	}
	for _, op := range []struct {
		name  string
		write func() error
	}{
		{"text", func() error { _, err := store.CreateTextForDevice(ctx, device, "not published"); return err }},
		{"edit", func() error { _, err := store.EditText(ctx, device.ID, message.ID, "not edited", 0); return err }},
		{"favorite", func() error { _, err := store.setFavorite(ctx, device.ID, message.ID, true); return err }},
		{"tags", func() error {
			_, err := store.assignTags(ctx, device.ID, []string{message.ID}, []string{tag.ID}, nil)
			return err
		}},
		{"delete", func() error { return store.RetractMessage(ctx, device.ID, message.ID) }},
	} {
		t.Run(op.name, func(t *testing.T) {
			if err := op.write(); !errors.Is(err, ErrUnauthorized) {
				t.Fatalf("retired credential write = %v, want unauthorized", err)
			}
		})
	}
	rows, _, err := store.ListMessages(t.Context(), 0, 10)
	if err != nil || len(rows) != 1 || rows[0].Text == nil || *rows[0].Text != "keep me" || rows[0].EditSequence != 0 || len(rows[0].Tags) != 0 {
		t.Fatalf("retired credential changed content: %+v, %v", rows, err)
	}
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM message_favorites`)
	assertStatus(t, authenticatedRequest(t, h, http.MethodPost, "/api/v1/messages/text",
		`{"text":"device still works"}`, owner.Token), http.StatusCreated)
}
