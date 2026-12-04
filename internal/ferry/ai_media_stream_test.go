package ferry

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http/httptest"
	"sync"
	"testing"
	"time"
)

// Block the network write, not the store open. Recall cannot retrieve an
// already-authorized descriptor but must not wait on this connector to drain it.
type pausedAIRead struct {
	*httptest.ResponseRecorder
	started, release chan struct{}
}

func (w *pausedAIRead) Write(b []byte) (int, error) {
	select {
	case <-w.started:
	default:
		close(w.started)
	}
	<-w.release
	return w.ResponseRecorder.Write(b)
}

func TestAIMediaRecallDuringRead(t *testing.T) {
	f := newJobsFixture(t)
	f.mediaStart()
	file := f.mediaFile(f.root, f.owner.Token, "", "bytes already in flight")
	first := f.mediaFile(f.root, f.owner.Token, "", "first file")
	f.req("POST", f.root+"/interactions", f.owner.Token, f.mediaInput("", first.ID, file.ID), 201)
	job := f.mediaClaim()
	f.req("POST", aiReadAttachmentPath, f.token, f.fileRequest(job, first.ID), 200)
	check := f.leaseRequest(job)
	f.req("POST", aiCheckAttachmentPath, f.token, check, 200)
	p := f.fileRequest(job, file.ID)
	raw, err := json.Marshal(p)
	if err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "http://127.0.0.1"+aiReadAttachmentPath, bytes.NewReader(raw))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Authorization", "Bearer "+f.token)
	w := &pausedAIRead{httptest.NewRecorder(), make(chan struct{}), make(chan struct{})}
	done := make(chan struct{})
	go func() { defer close(done); f.h.ServeHTTP(w, r) }()
	finish := sync.OnceFunc(func() {
		close(w.release)
		<-done
		if w.Code != 200 || w.Body.String() != "bytes already in flight" {
			t.Errorf("in-flight response: status %d, body %q", w.Code, w.Body.String())
		}
	})
	defer finish()
	select {
	case <-w.started:
	case <-done:
		t.Fatalf("read did not stream: %d", w.Code)
	case <-time.After(3 * time.Second):
		t.Fatal("waiting for stream")
	}
	// Insert the same durable intent as an HTTP recall (cleanup of an open
	// file is platform-specific). This must commit while Write is blocked.
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	if _, err := f.store.db.ExecContext(ctx, `INSERT INTO retractions(message_id,timeline_id) VALUES(?,?)`, file.ID, f.settings.TimelineID); err != nil {
		t.Fatal("blocked recall intent", err)
	}
	f.req("POST", aiReadAttachmentPath, f.token, p, 409)
	f.req("POST", aiCheckAttachmentPath, f.token, check, 409)
	finish() // Even successful delivery of the last bytes is not processing admission.
	f.req("POST", aiCheckAttachmentPath, f.token, check, 409)
	f.publish(f.resultBody(job, "late"), 409)
}
