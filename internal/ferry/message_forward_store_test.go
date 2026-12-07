package ferry

import (
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
)

type forwardStoreFixture struct {
	store    *Store
	handler  http.Handler
	device   Device
	token    string
	target   timelineEntry
	source   forwardMessageSource
	original Message
}

func newForwardStoreFixture(t *testing.T, text bool) forwardStoreFixture {
	t.Helper()
	handler, store := newRawTestApp(t, false)
	claim := joinTestDevice(t, handler, "Forwarding device")
	target := catalogCreate(t, handler, claim.Token, "Destination")
	var original Message
	var err error
	if text {
		original, err = store.CreateTextForDevice(t.Context(), claim.Device, "reviewed text")
	} else {
		original, err = store.CreateFileForDevice(t.Context(), claim.Device, "notes.txt", "text/plain", strings.NewReader("source bytes"))
	}
	if err != nil {
		t.Fatal(err)
	}
	return forwardStoreFixture{store, handler, claim.Device, claim.Token, target,
		forwardMessageSource{defaultTimelineID, original.ID, 0}, original}
}

func (fixture forwardStoreFixture) context(ctx context.Context) context.Context {
	return context.WithValue(withTimeline(ctx, fixture.target.ID), forwardMessageContextKey{},
		forwardMessageGuard{fixture.source, fixture.original})
}

func assertForwardDestinationEmpty(t *testing.T, fixture forwardStoreFixture) {
	t.Helper()
	messages, _, err := fixture.store.ListMessages(withTimeline(t.Context(), fixture.target.ID), 0, 100)
	if err != nil || len(messages) != 0 {
		t.Fatalf("unexpected destination messages: %v, %v", messages, err)
	}
}

type forwardReadAction struct {
	source io.Reader
	action func()
	done   bool
}

func (reader *forwardReadAction) Read(buffer []byte) (int, error) {
	n, err := reader.source.Read(buffer)
	if !reader.done {
		reader.done = true
		reader.action()
	}
	return n, err
}

func TestForwardMessageStoreRecallDuringCopyRollsBackBlob(t *testing.T) {
	fixture := newForwardStoreFixture(t, false)
	input := &forwardReadAction{source: strings.NewReader("source bytes"), action: func() {
		if err := fixture.store.RetractMessage(t.Context(), fixture.device.ID, fixture.original.ID); err != nil {
			t.Fatal(err)
		}
	}}
	reader := &forwardFileReader{ctx: t.Context(), source: input, expected: fixture.original.File.Size}
	_, err := fixture.store.createFileForDevice(fixture.context(t.Context()), fixture.device,
		fixture.original.File.Name, fixture.original.File.MediaType, DefaultMaxFileBytes, reader)
	if !errors.Is(err, errForwardSourceChanged) {
		t.Fatalf("copy after source recall: %v", err)
	}
	assertForwardDestinationEmpty(t, fixture)
	blobs, err := os.ReadDir(fixture.store.blobsDir)
	if err != nil || len(blobs) != 0 {
		t.Fatalf("unfinished copy or recalled original survived: %v, %v", blobs, err)
	}
}

func TestForwardMessageStoreEditBetweenReadAndInsertIsRejected(t *testing.T) {
	fixture := newForwardStoreFixture(t, true)
	if _, err := fixture.store.EditText(t.Context(), fixture.device.ID, fixture.original.ID, "new text", 0); err != nil {
		t.Fatal(err)
	}
	_, err := fixture.store.createTextForDevice(fixture.context(t.Context()), fixture.device, *fixture.original.Text, 0)
	if !errors.Is(err, errForwardSourceChanged) {
		t.Fatalf("stale text copy: %v", err)
	}
	assertForwardDestinationEmpty(t, fixture)
}

func TestForwardMessageStoreDestinationDeletionDuringCopyCleansBlob(t *testing.T) {
	fixture := newForwardStoreFixture(t, false)
	detail := catalogGet(t, fixture.handler, fixture.token, fixture.target.ID)
	input := &forwardReadAction{source: strings.NewReader("source bytes"), action: func() {
		response := authenticatedRequest(t, fixture.handler, http.MethodDelete, catalogPath+"/"+fixture.target.ID,
			catalogPhrase("Delete timeline", detail.Revision), fixture.token)
		assertStatus(t, response, http.StatusOK)
	}}
	reader := &forwardFileReader{ctx: t.Context(), source: input, expected: fixture.original.File.Size}
	_, err := fixture.store.createFileForDevice(fixture.context(t.Context()), fixture.device,
		fixture.original.File.Name, fixture.original.File.MediaType, DefaultMaxFileBytes, reader)
	if !errors.Is(err, ErrTimelineNotFound) {
		t.Fatalf("copy into removed timeline: %v", err)
	}
	blobs, err := os.ReadDir(fixture.store.blobsDir)
	if err != nil || len(blobs) != 1 || blobs[0].Name() != fixture.original.ID+".blob" {
		t.Fatalf("unfinished copy survived: %v, %v", blobs, err)
	}
	messages, _, err := fixture.store.ListMessages(t.Context(), 0, 100)
	if err != nil || len(messages) != 1 || messages[0].ID != fixture.original.ID {
		t.Fatalf("copy fell back into Default: %v, %v", messages, err)
	}
}

func TestForwardMessageStoreShortLongAndCancelledStreamsNeverPublish(t *testing.T) {
	for _, test := range []struct {
		name, bytes string
		cancel      bool
	}{
		{"short", "source", false},
		{"long", "source bytes extra", false},
		{"cancelled", "source bytes", true},
	} {
		t.Run(test.name, func(t *testing.T) {
			fixture := newForwardStoreFixture(t, false)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			var input io.Reader = strings.NewReader(test.bytes)
			if test.cancel {
				input = &forwardReadAction{source: input, action: cancel}
			}
			reader := &forwardFileReader{ctx: ctx, source: input, expected: fixture.original.File.Size}
			_, err := fixture.store.createFileForDevice(fixture.context(ctx), fixture.device,
				fixture.original.File.Name, fixture.original.File.MediaType, DefaultMaxFileBytes, reader)
			expected := errForwardSourceChanged
			if test.cancel {
				expected = context.Canceled
			}
			if !errors.Is(err, expected) {
				t.Fatalf("copy returned %v, want %v", err, expected)
			}
			assertForwardDestinationEmpty(t, fixture)
			blobs, err := os.ReadDir(fixture.store.blobsDir)
			if err != nil || len(blobs) != 1 || blobs[0].Name() != fixture.original.ID+".blob" {
				t.Fatalf("unfinished copy survived: %v, %v", blobs, err)
			}
		})
	}
}
