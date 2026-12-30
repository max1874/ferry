package ferry

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestARepeatedSendStoresItsMessageOnce(t *testing.T) {
	a := newLifecycleApp(t)
	send := func(id string, want int) {
		t.Helper()
		r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/text", strings.NewReader(`{"text":"shared"}`))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer "+a.dev.Token)
		r.Header.Set("X-Ferry-Send-ID", id)
		w := httptest.NewRecorder()
		a.h.ServeHTTP(w, r)
		if w.Code != want || want == http.StatusConflict && !strings.Contains(w.Body.String(), `"already_sent"`) {
			t.Fatalf("send %q: status %d, want %d: %s", id, w.Code, want, w.Body)
		}
	}
	first, second := strings.Repeat("a", 32), strings.Repeat("b", 32)
	send("short", http.StatusBadRequest)
	send(first, http.StatusCreated)
	send(first, http.StatusConflict)
	send(second, http.StatusCreated)
	a.count(2, `SELECT COUNT(*) FROM messages`)
}
