package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"
)

var (
	errForwardSourceChanged   = errors.New("the source message changed or is no longer available")
	errForwardTargetProtected = errors.New("choose an ordinary timeline for a stored message copy")
)

type forwardMessageSource struct {
	TimelineID   string
	MessageID    string
	EditSequence int64
}

func (source forwardMessageSource) valid() bool {
	return (source.TimelineID == defaultTimelineID || validID(source.TimelineID)) &&
		validID(source.MessageID) && source.EditSequence >= 0
}

func decodeForwardMessage(source io.Reader) (forwardMessageSource, error) {
	var timeline, id strictString
	var edit *int64
	err := decodeStrictObject(source, map[string]func(*json.Decoder) error{
		"source_timeline_id":   func(d *json.Decoder) error { return d.Decode(&timeline) },
		"source_message_id":    func(d *json.Decoder) error { return d.Decode(&id) },
		"source_edit_sequence": func(d *json.Decoder) error { return d.Decode(&edit) },
	})
	if err != nil {
		return forwardMessageSource{}, err
	}
	if edit == nil {
		return forwardMessageSource{}, ErrInvalid
	}
	result := forwardMessageSource{string(timeline), string(id), *edit}
	if !result.valid() {
		return forwardMessageSource{}, ErrInvalid
	}
	return result, nil
}

func (s *server) forwardMessage(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	source, err := decodeForwardMessage(http.MaxBytesReader(w, r.Body, 2048))
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
			return
		}
		writeError(w, http.StatusBadRequest, "invalid_request", "expected source_timeline_id, source_message_id and a non-negative integer source_edit_sequence")
		return
	}
	limit, err := s.store.maxFileBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	// The JSON body is small, but its stored original may need a large disk copy.
	if err := setFileDeadlines(w, false, limit); err != nil {
		s.internalError(w, err)
		return
	}
	message, err := s.store.forwardMessage(r.Context(), currentDevice(r), source, limit)
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, errForwardSourceChanged):
		writeError(w, http.StatusConflict, "source_changed", errForwardSourceChanged.Error())
	case errors.Is(err, errForwardTargetProtected):
		writeError(w, http.StatusConflict, "forward_destination_unavailable", errForwardTargetProtected.Error())
	case err != nil:
		s.domainError(w, err)
	default:
		if err := s.withSenderProfile(r.Context(), &message); err != nil {
			s.internalError(w, err)
			return
		}
		message.IsCurrentDevice = true
		writeJSON(w, http.StatusCreated, message)
	}
}

type forwardMessageContextKey struct{}
type forwardMessageGuard struct {
	source   forwardMessageSource
	snapshot Message
}

// Read only a live source in its named timeline. IDs are server message IDs,
// never caller-supplied paths. The same read runs again under the final write lock.
func readForwardSource(ctx context.Context, db rowQuerier, source forwardMessageSource) (Message, error) {
	message, _, err := scanModernMessage(db.QueryRowContext(ctx, selectModernMessage+`
		WHERE m.timeline_id=? AND m.id=?
		AND NOT EXISTS(SELECT 1 FROM retractions WHERE message_id=m.id)
		AND (m.expires_at IS NULL OR m.expires_at>?)`,
		source.TimelineID, source.MessageID, time.Now().UTC().Format(time.RFC3339)))
	if errors.Is(err, sql.ErrNoRows) {
		return Message{}, errForwardSourceChanged
	}
	if err != nil {
		return Message{}, err
	}
	if message.Kind == KindText && message.EditSequence != source.EditSequence ||
		message.Kind == KindFile && source.EditSequence != 0 {
		return Message{}, errForwardSourceChanged
	}
	return message, nil
}

func sameForwardSource(a, b Message) bool {
	if a.ID != b.ID || a.Sequence != b.Sequence || a.Kind != b.Kind {
		return false
	}
	if a.Kind == KindText {
		return a.Text != nil && b.Text != nil && *a.Text == *b.Text && a.EditSequence == b.EditSequence
	}
	return a.File != nil && b.File != nil && *a.File == *b.File
}

func (s *Store) forwardMessage(ctx context.Context, device Device, source forwardMessageSource, limit int64) (Message, error) {
	if !source.valid() || source.TimelineID == timelineID(ctx) {
		return Message{}, fmt.Errorf("%w: choose a different source timeline and a valid message version", ErrInvalid)
	}
	target, err := s.catalogDetail(ctx, timelineID(ctx))
	if err != nil {
		return Message{}, err
	}
	if target.Protected {
		return Message{}, errForwardTargetProtected
	}
	message, err := readForwardSource(ctx, s.db, source)
	if err != nil {
		return Message{}, err
	}
	copyContext := context.WithValue(ctx, forwardMessageContextKey{}, forwardMessageGuard{source, message})
	if message.Kind == KindText {
		return s.createTextForDevice(copyContext, device, *message.Text, 0)
	}
	if message.File.Size > limit {
		return Message{}, fileTooLarge(limit)
	}
	opened, original, err := s.OpenFile(withTimeline(ctx, source.TimelineID), source.MessageID)
	if errors.Is(err, ErrNotFound) {
		return Message{}, errForwardSourceChanged
	}
	if err != nil {
		return Message{}, err
	}
	defer original.Close()
	if !sameForwardSource(message, opened) {
		return Message{}, errForwardSourceChanged
	}
	// createFileForDevice allocates a fresh ID/blob and removes an unfinished
	// copy on every failure. It never reuses the original blob's lifetime.
	reader := &forwardFileReader{ctx: ctx, source: original, expected: message.File.Size}
	return s.createFileForDevice(copyContext, device, message.File.Name, message.File.MediaType, limit, reader)
}

// insertMessage calls this inside its content-write reservation, after all file
// bytes have been copied but before publication. Source recall/edit, target
// retirement/protection and credential revocation must win before commit.
func checkForwardMessage(ctx context.Context, tx *sql.Tx) error {
	guard, ok := ctx.Value(forwardMessageContextKey{}).(forwardMessageGuard)
	if !ok {
		return nil
	}
	current, err := readForwardSource(ctx, tx, guard.source)
	if err != nil {
		return err
	}
	if !sameForwardSource(guard.snapshot, current) {
		return errForwardSourceChanged
	}
	var available, protected bool
	err = tx.QueryRowContext(ctx, `SELECT
		EXISTS(SELECT 1 FROM timelines WHERE id=?),
		EXISTS(SELECT 1 FROM ai_binding WHERE timeline_id=?)`,
		timelineID(ctx), timelineID(ctx)).Scan(&available, &protected)
	if err != nil {
		return err
	}
	if !available {
		return ErrTimelineNotFound
	}
	if protected {
		return errForwardTargetProtected
	}
	return nil
}

// A disconnected request stops the local stream too. An original truncated or
// enlarged after OpenFile must not become a different, apparently valid copy.
type forwardFileReader struct {
	ctx            context.Context
	source         io.Reader
	expected, read int64
}

func (reader *forwardFileReader) Read(buffer []byte) (int, error) {
	if err := reader.ctx.Err(); err != nil {
		return 0, err
	}
	n, err := reader.source.Read(buffer)
	reader.read += int64(n)
	if reader.read > reader.expected || errors.Is(err, io.EOF) && reader.read != reader.expected {
		return n, errForwardSourceChanged
	}
	return n, err
}
