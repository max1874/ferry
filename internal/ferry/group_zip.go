package ferry

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode"
)

const (
	maxGroupZIPIDs  = 200
	maxGroupZIPBody = 16 << 10 // enough for 200 IDs and JSON framing
)

// Immutable once issued. A group grant never derives membership from a batch
// alone: unrelated timeline, Search and Favorites rows must stay out of it.
type groupZIPSelection struct {
	batchID string
	ids     []string
}

const liveZIPFiles = `m.timeline_id=? AND m.kind='file' AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id=m.id)`

// Both the admission count and the streaming query use this exact predicate.
func (g *groupZIPSelection) filter(scope string) (string, []any) {
	if g == nil { // The empty-body full ZIP endpoint only.
		return liveZIPFiles, []any{scope}
	}
	args := make([]any, 0, 2+len(g.ids))
	args = append(args, scope, g.batchID)
	for _, id := range g.ids {
		args = append(args, id)
	}
	return liveZIPFiles + ` AND m.batch_id=? AND m.id IN (` + strings.TrimSuffix(strings.Repeat("?,", len(g.ids)), ",") + `)`, args
}

// A group has no transcript to show the original display names. Keep common
// names (including spaces and Unicode) intact behind the collision-safe ID.
// Fall back to the directory-export path for long or empty sanitized names.
func (g *groupZIPSelection) filePath(m Message) string {
	if g != nil && len(m.File.Name) <= 120 {
		name := strings.Map(func(r rune) rune {
			if !unicode.IsPrint(r) || strings.ContainsRune(`<>:"/\|?*`, r) {
				return '_'
			}
			return r
		}, m.File.Name)
		if name = strings.TrimRight(name, " ."); name != "" {
			return "files/" + m.ID + "-" + name
		}
	}
	return "files/" + m.ID + "-" + exportBasename(m.File.Name)
}

func (s *server) createGroupZIPLink(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var group groupZIPSelection
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, maxGroupZIPBody), map[string]func(*json.Decoder) error{
		"batch_id":    func(d *json.Decoder) error { return d.Decode(&group.batchID) },
		"message_ids": func(d *json.Decoder) error { return d.Decode(&group.ids) },
	})
	var tooLarge *http.MaxBytesError
	switch {
	case errors.As(err, &tooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	case err != nil || !validID(group.batchID) || len(group.ids) == 0:
		writeError(w, http.StatusBadRequest, "invalid_request", "expected a canonical batch_id and a nonempty array of message_ids")
		return
	case len(group.ids) > maxGroupZIPIDs:
		writeError(w, http.StatusRequestEntityTooLarge, "export_too_large", "too many selected files")
		return
	}
	seen := make(map[string]bool, len(group.ids))
	for _, id := range group.ids {
		if !validID(id) || seen[id] {
			writeError(w, http.StatusBadRequest, "invalid_request", "message_ids must be distinct original message IDs")
			return
		}
		seen[id] = true
	}
	s.issueZIPLink(w, r, &group)
}
