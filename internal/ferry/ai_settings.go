package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
)

var (
	errAIForbidden      = errors.New("this action requires an authorized AI operator device")
	errAIDisabled       = errors.New("local AI is disabled")
	errAIBindingChanged = errors.New("the local AI binding changed; refresh its settings")
)

// This policy only filters device IDs. It is not a credential: mutations
// still verify the live device or exact bridge grant inside their transaction.
// Its zero value denies everyone, including on malformed legacy configuration.
type aiOperatorPolicy struct {
	allowJoined bool
	ids         map[string]bool
}

func parseAIOperators(value string) aiOperatorPolicy {
	if strings.TrimSpace(value) == "" {
		return aiOperatorPolicy{allowJoined: true}
	}
	ids := make(map[string]bool)
	for id := range strings.SplitSeq(value, ",") {
		id = strings.TrimSpace(id)
		if !validID(id) {
			return aiOperatorPolicy{}
		}
		ids[id] = true
	}
	return aiOperatorPolicy{ids: ids}
}

func (p aiOperatorPolicy) allows(id string) bool {
	return validID(id) && (p.allowJoined || p.ids[id])
}

func (s *Store) requireAIOperator(ctx context.Context, tx *sql.Tx) error {
	device, _ := ctx.Value(deviceContextKey{}).(Device)
	return s.requireAIOperatorOwner(ctx, tx, device.ID)
}

func (s *Store) requireAIOperatorOwner(ctx context.Context, tx *sql.Tx, owner string) error {
	device, ok := ctx.Value(deviceContextKey{}).(Device)
	if !ok || device.ID != owner || ctx.Value(integrationContextKey{}) != nil || !s.aiOperators.allows(owner) {
		return errAIForbidden
	}
	return requireCatalogWriter(ctx, tx, owner)
}

func activeAI(ctx context.Context, tx *sql.Tx, requested string) (string, error) {
	var timeline, generation string
	var enabled bool
	err := tx.QueryRowContext(ctx, `SELECT coalesce(timeline_id,''),generation,enabled FROM ai_binding WHERE singleton=1`).Scan(&timeline, &generation, &enabled)
	switch {
	case err != nil:
		return "", err
	case requested == "" || timeline != requested:
		return "", ErrTimelineNotFound
	case !enabled:
		return "", errAIDisabled
	default:
		return generation, nil
	}
}

// Call grant helpers only inside the transaction that consumes the grant.
func (s *Store) aiOperatorGrant(ctx context.Context, tx *sql.Tx, timeline string) (string, error) {
	if err := s.requireAIOperator(ctx, tx); err != nil {
		return "", err
	}
	return activeAI(ctx, tx, timeline)
}

func (s *Store) requireBridgeIssuer(ctx context.Context, tx *sql.Tx, owner, timeline string) error {
	if err := s.requireAIOperatorOwner(ctx, tx, owner); err != nil {
		return err
	}
	_, err := activeAI(ctx, tx, timeline)
	return err
}

func (s *Store) aiConnectorGrant(ctx context.Context, tx *sql.Tx) (string, string, error) {
	cred, ok := ctx.Value(integrationContextKey{}).(integrationCredential)
	owner, hasOwner := ctx.Value(deviceContextKey{}).(Device)
	if !ok || cred.scope != aiBridgeScope || !hasOwner || !s.aiOperators.allows(owner.ID) {
		return "", "", errAIForbidden
	}
	var bound string
	err := tx.QueryRowContext(ctx, `SELECT i.timeline_id FROM integration_tokens i JOIN devices d ON d.id=i.device_id
		WHERE i.token_hash=? AND i.scope='ai_bridge' AND i.device_id=?`, cred.digest[:], owner.ID).Scan(&bound)
	if errors.Is(err, sql.ErrNoRows) {
		return "", "", ErrUnauthorized
	}
	if err != nil {
		return "", "", err
	}
	generation, err := activeAI(ctx, tx, bound)
	if err != nil {
		return "", "", err
	}
	return bound, generation, nil
}

type aiCommand struct {
	Command     string `json:"command"`
	Description string `json:"description"`
}

var aiLegacyCommands = []aiCommand{
	{"help", "Show available commands"},
	{"status", "Show connector status"},
	{"queue", "Show waiting turns"},
	{"abort", "Interrupt the active turn"},
	{"stop", "Interrupt the active turn and cancel waiting turns"},
}

type localAIStatus struct {
	Enabled      bool        `json:"enabled"`
	TimelineID   string      `json:"timeline_id"`
	TimelineName string      `json:"timeline_name"`
	Revision     string      `json:"revision"`
	CanOperate   bool        `json:"can_operate"`
	Online       bool        `json:"online"`
	MediaVersion int         `json:"media_version,omitempty"`
	Commands     []aiCommand `json:"commands"`
}

type aiRowReader interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func (s *Store) readAIStatus(ctx context.Context, db aiRowReader) (localAIStatus, string, error) {
	var status localAIStatus
	var previous string
	var version, media int
	err := db.QueryRowContext(ctx, `SELECT b.enabled,coalesce(t.id,''),coalesce(t.name,''),b.generation,coalesce(b.toggle_from,''),coalesce(c.controls_version,0),coalesce(c.media_version,0)
		FROM ai_binding b LEFT JOIN timelines t ON t.id=b.timeline_id
		LEFT JOIN ai_clients c ON c.generation=b.generation AND `+aiFresh+` WHERE b.singleton=1`).Scan(&status.Enabled, &status.TimelineID, &status.TimelineName, &status.Revision, &previous, &version, &media)
	device, _ := ctx.Value(deviceContextKey{}).(Device)
	status.CanOperate = ctx.Value(integrationContextKey{}) == nil && s.aiOperators.allows(device.ID)
	status.Commands = []aiCommand{}
	if status.Enabled {
		status.Online = version != 0
		status.Commands = aiLegacyCommands
		if version == 2 {
			status.Commands = aiCommands
			status.MediaVersion = media
		}
	}
	return status, previous, err
}

func (s *Store) toggleAI(ctx context.Context, enabled bool, revision string) (localAIStatus, error) {
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return localAIStatus{}, err
	}
	defer tx.Rollback()
	if err := s.requireAIOperator(ctx, tx); err != nil {
		return localAIStatus{}, err
	}
	status, previous, err := s.readAIStatus(ctx, tx)
	if err != nil {
		return localAIStatus{}, err
	}
	// Accept a replay of the immediately preceding transition only. A clear,
	// credential change or restart consumes that replay window too.
	if revision != status.Revision && !(revision == previous && previous != "" && enabled == status.Enabled) {
		return localAIStatus{}, errAIBindingChanged
	}
	if status.Enabled == enabled {
		return status, tx.Commit()
	}
	if status.TimelineID == "" {
		entry, err := insertCatalogTimeline(ctx, tx, "Agent", true)
		if err != nil {
			return localAIStatus{}, err
		}
		status.TimelineID = entry.ID
	}
	if _, err := tx.ExecContext(ctx, `UPDATE ai_binding SET timeline_id=?,enabled=?,toggle_from=generation,generation=lower(hex(randomblob(16))) WHERE singleton=1`, status.TimelineID, enabled); err != nil {
		return localAIStatus{}, err
	}
	status, _, err = s.readAIStatus(ctx, tx)
	if err != nil {
		return localAIStatus{}, err
	}
	return status, tx.Commit()
}

func (s *server) localAISettings(w http.ResponseWriter, r *http.Request) {
	status, _, err := s.store.readAIStatus(r.Context(), s.store.db)
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *server) updateLocalAISettings(w http.ResponseWriter, r *http.Request) {
	if !s.store.aiOperators.allows(currentDevice(r).ID) {
		s.aiGrantError(w, errAIForbidden)
		return
	}
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, 415, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var enabled *bool
	var revision strictString
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), map[string]func(*json.Decoder) error{
		"enabled":  func(d *json.Decoder) error { return d.Decode(&enabled) },
		"revision": func(d *json.Decoder) error { return d.Decode(&revision) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, 413, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || enabled == nil || !validID(string(revision)) {
		writeError(w, 400, "invalid_request", "expected enabled and a binding revision")
		return
	}
	status, err := s.store.toggleAI(r.Context(), *enabled, string(revision))
	if err != nil {
		s.aiGrantError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *server) aiGrantError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errAIForbidden):
		writeError(w, 403, "ai_forbidden", errAIForbidden.Error())
	case errors.Is(err, errAIDisabled):
		writeError(w, 409, "ai_disabled", errAIDisabled.Error())
	case errors.Is(err, errAIBindingChanged):
		writeError(w, 409, "ai_binding_changed", errAIBindingChanged.Error())
	default:
		s.catalogError(w, err)
	}
}
