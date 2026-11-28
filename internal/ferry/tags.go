package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	maxTags             = 64
	maxTagNameRunes     = 32
	maxTaggedMessages   = 200
	tagCatalogBodyBytes = 4096
	tagAssignBodyBytes  = 16384
)

var tagColors = []string{"gray", "red", "orange", "yellow", "green", "teal", "blue", "purple", "pink"}

var (
	errTagsChanged   = errors.New("the tag catalog changed; review it again before saving")
	errTagNameTaken  = errors.New("a tag with that name already exists")
	errTagLimit      = errors.New("the tag limit has been reached")
	errTagNotAllowed = errors.New("a tag is not shared with this timeline")
	errTagNotFound   = errors.New("tag was not found")
)

// Appended to every full message row; the v1.0.5 projection never reads it.
const messageLifecycleColumns = `, m.expires_at,
 (SELECT group_concat(tag_id) FROM message_tags WHERE message_id=m.id)`

type messageTagsScanner struct{ m *Message }

func (s messageTagsScanner) Scan(src any) error {
	tags, err := scanTagList(src)
	s.m.Tags = tags
	return err
}

// Stored comma-separated IDs, returned sorted. A missing list is nil.
func scanTagList(src any) ([]string, error) {
	var value string
	switch v := src.(type) {
	case nil:
		return nil, nil
	case string:
		value = v
	case []byte:
		value = string(v)
	default:
		return nil, errors.New("stored tag list is invalid")
	}
	tags := strings.Split(value, ",")
	for _, id := range tags {
		if !validID(id) {
			return nil, errors.New("stored tag id is invalid")
		}
	}
	slices.Sort(tags)
	return tags, nil
}

type tagEntry struct {
	ID        string    `json:"id"`
	Name      string    `json:"name"`
	Color     string    `json:"color"`
	Scope     string    `json:"scope"`
	Timelines *[]string `json:"timelines,omitempty"` // present, possibly empty, only for scope list
	Count     int64     `json:"count"`
}

type tagChange struct {
	ID       string   `json:"id"`
	Tags     []string `json:"tags"`
	Sequence int64    `json:"sequence"`
}

type tagUsage struct {
	Total     int64            `json:"total"`
	Timelines map[string]int64 `json:"timelines"`
}

// Names fold like timeline names (Unicode simple case folding); the key is
// stored so uniqueness is enforced by the database, not by a scan.
func normalizeTagName(name string) (string, string, error) {
	if !utf8.ValidString(name) || strings.ContainsFunc(name, unicode.IsControl) {
		return "", "", fmt.Errorf("%w: tag name contains invalid characters", ErrInvalid)
	}
	name = strings.TrimSpace(name)
	if count := utf8.RuneCountInString(name); count == 0 || count > maxTagNameRunes {
		return "", "", fmt.Errorf("%w: tag name must be 1 to %d characters", ErrInvalid, maxTagNameRunes)
	}
	if integrationTokenInName.MatchString(name) {
		return "", "", fmt.Errorf("%w: tag name must not contain a token", ErrInvalid)
	}
	return name, searchFold(name), nil
}

func validTagTimelines(list []string) error {
	if len(list) > maxTimelines {
		return fmt.Errorf("%w: too many timelines", ErrInvalid)
	}
	seen := map[string]bool{}
	for _, id := range list {
		if id != defaultTimelineID && !validID(id) || seen[id] {
			return fmt.Errorf("%w: timelines must be distinct timeline IDs", ErrInvalid)
		}
		seen[id] = true
	}
	return nil
}

func validIDSet(list []string, maximum int) bool {
	if len(list) > maximum {
		return false
	}
	seen := map[string]bool{}
	for _, id := range list {
		if !validID(id) || seen[id] {
			return false
		}
		seen[id] = true
	}
	return true
}

const tagColumns = `SELECT g.id,g.name,g.color,g.scope,
 (SELECT COUNT(*) FROM message_tags mt JOIN messages m ON m.id=mt.message_id JOIN timelines t ON t.id=m.timeline_id
  WHERE mt.tag_id=g.id AND m.history_starred IS NOT NULL
  AND (g.scope='all' OR EXISTS(SELECT 1 FROM tag_timelines tt WHERE tt.tag_id=g.id AND tt.timeline_id=m.timeline_id))),
 (SELECT group_concat(timeline_id) FROM tag_timelines WHERE tag_id=g.id)
 FROM tags g `

func readTags(ctx context.Context, db pageReader, where string, args ...any) ([]tagEntry, error) {
	rows, err := db.QueryContext(ctx, tagColumns+where+` ORDER BY g.name_key, g.id`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	tags := []tagEntry{}
	for rows.Next() {
		var tag tagEntry
		var timelines sql.NullString
		if err := rows.Scan(&tag.ID, &tag.Name, &tag.Color, &tag.Scope, &tag.Count, &timelines); err != nil {
			return nil, err
		}
		if tag.Scope == "list" {
			list := []string{}
			if timelines.Valid {
				list = strings.Split(timelines.String, ",")
				slices.Sort(list)
			}
			tag.Timelines = &list
		}
		tags = append(tags, tag)
	}
	return tags, rows.Err()
}

func readTag(ctx context.Context, db pageReader, id string) (tagEntry, error) {
	tags, err := readTags(ctx, db, `WHERE g.id=?`, id)
	if err != nil {
		return tagEntry{}, err
	}
	if len(tags) != 1 {
		return tagEntry{}, errTagNotFound
	}
	return tags[0], nil
}

func tagsRevision(ctx context.Context, tx *sql.Tx) (string, error) {
	var revision string
	err := tx.QueryRowContext(ctx, `SELECT revision FROM tag_catalog WHERE singleton=1`).Scan(&revision)
	if err == nil && !validID(revision) {
		return "", errors.New("stored tag catalog revision is invalid")
	}
	return revision, err
}

func (s *Store) listTags(ctx context.Context) (string, []tagEntry, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return "", nil, err
	}
	defer tx.Rollback()
	revision, err := tagsRevision(ctx, tx)
	if err != nil {
		return "", nil, err
	}
	tags, err := readTags(ctx, tx, "")
	if err != nil {
		return "", nil, err
	}
	return revision, tags, tx.Commit()
}

// Take the writer reservation, authorize the device and, when expected is
// set, compare the catalog revision before any predicate is read.
func (s *Store) beginTagWrite(ctx context.Context, deviceID, expected string) (*sql.Tx, error) {
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return nil, err
	}
	if err := requireCatalogWriter(ctx, tx, deviceID); err != nil {
		tx.Rollback()
		return nil, err
	}
	if expected != "" {
		current, err := tagsRevision(ctx, tx)
		if err == nil && current != expected {
			err = errTagsChanged
		}
		if err != nil {
			tx.Rollback()
			return nil, err
		}
	}
	return tx, nil
}

func bumpTagsRevision(ctx context.Context, tx *sql.Tx) error {
	_, err := tx.ExecContext(ctx, `UPDATE tag_catalog SET revision=lower(hex(randomblob(16))) WHERE singleton=1`)
	return err
}

func requireTimelines(ctx context.Context, tx *sql.Tx, list []string) error {
	for _, id := range list {
		var exists bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM timelines WHERE id=?)`, id).Scan(&exists); err != nil {
			return err
		}
		if !exists {
			return ErrTimelineNotFound
		}
	}
	return nil
}

func replaceTagTimelines(ctx context.Context, tx *sql.Tx, id string, list []string) error {
	if _, err := tx.ExecContext(ctx, `DELETE FROM tag_timelines WHERE tag_id=?`, id); err != nil {
		return err
	}
	for _, timeline := range list {
		if _, err := tx.ExecContext(ctx, `INSERT INTO tag_timelines(tag_id,timeline_id) VALUES (?,?)`, id, timeline); err != nil {
			return err
		}
	}
	return nil
}

// A new state row allocates the next stream sequence for this message.
func touchTagState(ctx context.Context, tx *sql.Tx, messageID, timeline string) error {
	_, err := tx.ExecContext(ctx, `INSERT OR REPLACE INTO message_tag_states(message_id,timeline_id) VALUES (?,?)`, messageID, timeline)
	return err
}

type tagFields struct {
	name, color, scope *string
	timelines          *[]string
}

func (f tagFields) validate() (name, key string, err error) {
	if f.name != nil {
		if name, key, err = normalizeTagName(*f.name); err != nil {
			return "", "", err
		}
	}
	if f.color != nil && !slices.Contains(tagColors, *f.color) {
		return "", "", fmt.Errorf("%w: unknown tag color", ErrInvalid)
	}
	if f.scope != nil && *f.scope != "all" && *f.scope != "list" {
		return "", "", fmt.Errorf("%w: scope must be all or list", ErrInvalid)
	}
	if f.timelines != nil {
		if err := validTagTimelines(*f.timelines); err != nil {
			return "", "", err
		}
	}
	return name, key, nil
}

func (s *Store) createTag(ctx context.Context, deviceID string, f tagFields) (tagEntry, error) {
	name, key, err := f.validate()
	if err != nil {
		return tagEntry{}, err
	}
	if f.name == nil || f.color == nil || f.scope == nil || (*f.scope == "list") != (f.timelines != nil) {
		return tagEntry{}, fmt.Errorf("%w: timelines is required exactly when scope is list", ErrInvalid)
	}
	tx, err := s.beginTagWrite(ctx, deviceID, "")
	if err != nil {
		return tagEntry{}, err
	}
	defer tx.Rollback()
	var taken bool
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM tags WHERE name_key=?), (SELECT COUNT(*) FROM tags)`, key).Scan(&taken, &count); err != nil {
		return tagEntry{}, err
	}
	if taken {
		return tagEntry{}, errTagNameTaken
	}
	if count >= maxTags {
		return tagEntry{}, errTagLimit
	}
	var list []string
	if f.timelines != nil {
		list = *f.timelines
	}
	if err := requireTimelines(ctx, tx, list); err != nil {
		return tagEntry{}, err
	}
	id, err := newID()
	if err != nil {
		return tagEntry{}, err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO tags(id,name,name_key,color,scope,created_at) VALUES (?,?,?,?,?,?)`,
		id, name, key, *f.color, *f.scope, time.Now().UTC().Format(time.RFC3339Nano)); err != nil {
		return tagEntry{}, err
	}
	if err := replaceTagTimelines(ctx, tx, id, list); err != nil {
		return tagEntry{}, err
	}
	if err := bumpTagsRevision(ctx, tx); err != nil {
		return tagEntry{}, err
	}
	tag, err := readTag(ctx, tx, id)
	if err != nil {
		return tagEntry{}, err
	}
	return tag, tx.Commit()
}

// Narrowing removes the tag from every live message in a timeline it no
// longer covers, recording one state change per message. Widening and
// renaming change no assignment. An unchanged tag keeps the revision.
func (s *Store) patchTag(ctx context.Context, deviceID, id, expected string, f tagFields) (tagEntry, int64, error) {
	name, key, err := f.validate()
	if err != nil {
		return tagEntry{}, 0, err
	}
	if !validID(expected) {
		return tagEntry{}, 0, fmt.Errorf("%w: expected_revision is required", ErrInvalid)
	}
	if !validID(id) {
		return tagEntry{}, 0, errTagNotFound
	}
	tx, err := s.beginTagWrite(ctx, deviceID, expected)
	if err != nil {
		return tagEntry{}, 0, err
	}
	defer tx.Rollback()
	current, err := readTag(ctx, tx, id)
	if err != nil {
		return tagEntry{}, 0, err
	}
	next := current
	if f.name != nil && name != current.Name {
		var taken bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM tags WHERE name_key=? AND id<>?)`, key, id).Scan(&taken); err != nil {
			return tagEntry{}, 0, err
		}
		if taken {
			return tagEntry{}, 0, errTagNameTaken
		}
		next.Name = name
	}
	if f.color != nil {
		next.Color = *f.color
	}
	if f.scope != nil {
		next.Scope = *f.scope
	}
	switch {
	case next.Scope == "all" && f.timelines != nil:
		return tagEntry{}, 0, fmt.Errorf("%w: timelines applies only to scope list", ErrInvalid)
	case next.Scope == "all":
		next.Timelines = nil
	case f.timelines != nil:
		list := slices.Clone(*f.timelines)
		slices.Sort(list)
		next.Timelines = &list
	case current.Scope != "list":
		return tagEntry{}, 0, fmt.Errorf("%w: changing scope to list requires timelines", ErrInvalid)
	}
	listChanged := next.Scope != current.Scope ||
		next.Scope == "list" && !slices.Equal(*next.Timelines, *current.Timelines)
	if !listChanged && next.Name == current.Name && next.Color == current.Color {
		return current, 0, tx.Commit()
	}
	var removed int64
	if next.Scope == "list" {
		if err := requireTimelines(ctx, tx, *next.Timelines); err != nil {
			return tagEntry{}, 0, err
		}
		allowed, err := json.Marshal(*next.Timelines)
		if err != nil {
			return tagEntry{}, 0, err
		}
		if removed, err = s.untagOutside(ctx, tx, id, string(allowed)); err != nil {
			return tagEntry{}, 0, err
		}
	}
	// Keep the stored key unless the name changes.
	newKey := sql.NullString{String: key, Valid: next.Name != current.Name}
	if _, err := tx.ExecContext(ctx, `UPDATE tags SET name=?,name_key=COALESCE(?,name_key),color=?,scope=? WHERE id=?`, next.Name, newKey, next.Color, next.Scope, id); err != nil {
		return tagEntry{}, 0, err
	}
	var list []string
	if next.Timelines != nil {
		list = *next.Timelines
	}
	if err := replaceTagTimelines(ctx, tx, id, list); err != nil {
		return tagEntry{}, 0, err
	}
	if err := bumpTagsRevision(ctx, tx); err != nil {
		return tagEntry{}, 0, err
	}
	tag, err := readTag(ctx, tx, id)
	if err != nil {
		return tagEntry{}, 0, err
	}
	return tag, removed, tx.Commit()
}

func (s *Store) untagOutside(ctx context.Context, tx *sql.Tx, id, allowed string) (int64, error) {
	type assignment struct{ message, timeline string }
	rows, err := tx.QueryContext(ctx, `SELECT mt.message_id,m.timeline_id FROM message_tags mt JOIN messages m ON m.id=mt.message_id
		WHERE mt.tag_id=? AND m.timeline_id NOT IN (SELECT value FROM json_each(?)) ORDER BY m.sequence`, id, allowed)
	if err != nil {
		return 0, err
	}
	var affected []assignment
	for rows.Next() {
		var a assignment
		if err := rows.Scan(&a.message, &a.timeline); err != nil {
			rows.Close()
			return 0, err
		}
		affected = append(affected, a)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return 0, err
	}
	for _, a := range affected {
		if _, err := tx.ExecContext(ctx, `DELETE FROM message_tags WHERE message_id=? AND tag_id=?`, a.message, id); err != nil {
			return 0, err
		}
		if err := touchTagState(ctx, tx, a.message, a.timeline); err != nil {
			return 0, err
		}
	}
	return int64(len(affected)), nil
}

func (s *Store) deleteTag(ctx context.Context, deviceID, id, expected string) (int64, error) {
	if !validID(expected) {
		return 0, fmt.Errorf("%w: expected_revision is required", ErrInvalid)
	}
	if !validID(id) {
		return 0, errTagNotFound
	}
	tx, err := s.beginTagWrite(ctx, deviceID, expected)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	if _, err := readTag(ctx, tx, id); err != nil {
		return 0, err
	}
	removed, err := s.untagOutside(ctx, tx, id, "[]")
	if err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM tags WHERE id=?`, id); err != nil {
		return 0, err
	}
	if err := bumpTagsRevision(ctx, tx); err != nil {
		return 0, err
	}
	return removed, tx.Commit()
}

func (s *Store) tagUsage(ctx context.Context, id string) (tagUsage, error) {
	usage := tagUsage{Timelines: map[string]int64{}}
	if !validID(id) {
		return usage, errTagNotFound
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return usage, err
	}
	defer tx.Rollback()
	if _, err := readTag(ctx, tx, id); err != nil {
		return usage, err
	}
	rows, err := tx.QueryContext(ctx, `SELECT m.timeline_id,COUNT(*) FROM message_tags mt JOIN messages m ON m.id=mt.message_id
		JOIN timelines t ON t.id=m.timeline_id WHERE mt.tag_id=? AND m.history_starred IS NOT NULL GROUP BY m.timeline_id`, id)
	if err != nil {
		return usage, err
	}
	defer rows.Close()
	for rows.Next() {
		var timeline string
		var count int64
		if err := rows.Scan(&timeline, &count); err != nil {
			return usage, err
		}
		usage.Timelines[timeline] = count
		usage.Total += count
	}
	if err := rows.Err(); err != nil {
		return usage, err
	}
	return usage, tx.Commit()
}

// All or nothing: every message must be live here and every added tag
// allowed here. Only a message whose set changed gets a new sequence.
func (s *Store) assignTags(ctx context.Context, deviceID string, messageIDs, add, remove []string) ([]tagChange, error) {
	if len(messageIDs) == 0 || !validIDSet(messageIDs, maxTaggedMessages) || !validIDSet(add, maxTags) || !validIDSet(remove, maxTags) ||
		len(add)+len(remove) == 0 || slices.ContainsFunc(add, func(id string) bool { return slices.Contains(remove, id) }) {
		return nil, fmt.Errorf("%w: expected 1 to %d distinct message_ids and distinct, disjoint add and remove tag IDs", ErrInvalid, maxTaggedMessages)
	}
	scope := timelineID(ctx)
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var authorized, available bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id=?), EXISTS(SELECT 1 FROM timelines WHERE id=?)`,
		deviceID, scope).Scan(&authorized, &available); err != nil {
		return nil, err
	}
	if !authorized {
		return nil, ErrUnauthorized
	}
	if !available {
		return nil, ErrTimelineNotFound
	}
	for _, id := range messageIDs {
		var live bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM messages m WHERE m.timeline_id=? AND m.id=?
			AND m.history_starred IS NOT NULL AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=m.id))`, scope, id).Scan(&live); err != nil {
			return nil, err
		}
		if !live {
			return nil, ErrNotFound
		}
	}
	for _, tag := range add {
		var allowed bool
		err := tx.QueryRowContext(ctx, `SELECT g.scope='all' OR EXISTS(SELECT 1 FROM tag_timelines tt WHERE tt.tag_id=g.id AND tt.timeline_id=?)
			FROM tags g WHERE g.id=?`, scope, tag).Scan(&allowed)
		if errors.Is(err, sql.ErrNoRows) || err == nil && !allowed {
			return nil, errTagNotAllowed
		}
		if err != nil {
			return nil, err
		}
	}
	removeList, err := json.Marshal(remove)
	if err != nil {
		return nil, err
	}
	changes := make([]tagChange, 0, len(messageIDs))
	for _, id := range messageIDs {
		var changed int64
		for _, tag := range add {
			result, err := tx.ExecContext(ctx, `INSERT INTO message_tags(message_id,tag_id) VALUES (?,?) ON CONFLICT DO NOTHING`, id, tag)
			if err != nil {
				return nil, err
			}
			n, err := result.RowsAffected()
			if err != nil {
				return nil, err
			}
			changed += n
		}
		if len(remove) > 0 {
			result, err := tx.ExecContext(ctx, `DELETE FROM message_tags WHERE message_id=? AND tag_id IN (SELECT value FROM json_each(?))`, id, string(removeList))
			if err != nil {
				return nil, err
			}
			n, err := result.RowsAffected()
			if err != nil {
				return nil, err
			}
			changed += n
		}
		if changed > 0 {
			if err := touchTagState(ctx, tx, id, scope); err != nil {
				return nil, err
			}
		}
		change := tagChange{ID: id}
		var tags any
		if err := tx.QueryRowContext(ctx, `SELECT COALESCE((SELECT sequence FROM message_tag_states WHERE message_id=?),0),
			(SELECT group_concat(tag_id) FROM message_tags WHERE message_id=?)`, id, id).Scan(&change.Sequence, &tags); err != nil {
			return nil, err
		}
		if change.Tags, err = scanTagList(tags); err != nil {
			return nil, err
		}
		if change.Tags == nil {
			change.Tags = []string{}
		}
		changes = append(changes, change)
	}
	return changes, tx.Commit()
}

// Last state per message after the cursor. A recall intent deletes the state
// row, so a recalled message never reappears here.
func (s *Store) tagChanges(ctx context.Context, after int64, limit int) ([]tagChange, int64, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT s.message_id,s.sequence,(SELECT group_concat(tag_id) FROM message_tags WHERE message_id=s.message_id)
		FROM message_tag_states s JOIN messages m ON m.id=s.message_id
		WHERE s.timeline_id=? AND s.sequence>? AND m.history_starred IS NOT NULL ORDER BY s.sequence LIMIT ?`, timelineID(ctx), after, limit)
	if err != nil {
		return nil, after, err
	}
	defer rows.Close()
	changes := []tagChange{}
	for rows.Next() {
		var change tagChange
		var tags any
		if err := rows.Scan(&change.ID, &change.Sequence, &tags); err != nil {
			return nil, after, err
		}
		if change.Tags, err = scanTagList(tags); err != nil {
			return nil, after, err
		}
		if change.Tags == nil {
			change.Tags = []string{}
		}
		changes = append(changes, change)
		after = change.Sequence
	}
	return changes, after, rows.Err()
}

func (s *Store) currentTagsRevision(ctx context.Context) (string, error) {
	var revision string
	err := s.db.QueryRowContext(ctx, `SELECT revision FROM tag_catalog WHERE singleton=1`).Scan(&revision)
	return revision, err
}

func (s *Store) tagExists(ctx context.Context, id string) (bool, error) {
	if !validID(id) {
		return false, nil
	}
	var exists bool
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM tags WHERE id=?)`, id).Scan(&exists)
	return exists, err
}

// HTTP

func decodeStringField(dest **string) func(*json.Decoder) error {
	return func(d *json.Decoder) error {
		var value *strictString
		if err := d.Decode(&value); err != nil {
			return err
		}
		if value == nil {
			return errors.New("expected a string")
		}
		text := string(*value)
		*dest = &text
		return nil
	}
}

func decodeStringArray(dest **[]string) func(*json.Decoder) error {
	return func(d *json.Decoder) error {
		var raw json.RawMessage
		if err := d.Decode(&raw); err != nil {
			return err
		}
		if len(raw) == 0 || raw[0] != '[' {
			return errors.New("expected an array of strings")
		}
		var values []strictString
		if err := json.Unmarshal(raw, &values); err != nil {
			return err
		}
		list := make([]string, len(values))
		for i, value := range values {
			list[i] = string(value)
		}
		*dest = &list
		return nil
	}
}

func readTagRequest(w http.ResponseWriter, r *http.Request, limit int64, fields map[string]func(*json.Decoder) error, optional map[string]bool) bool {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return false
	}
	err := decodeStrictObjectOptional(http.MaxBytesReader(w, r.Body, limit), fields, optional)
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return false
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected exactly the documented JSON fields")
		return false
	}
	return true
}

func (s *server) tagError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errTagsChanged):
		writeError(w, http.StatusConflict, "tags_changed", err.Error())
	case errors.Is(err, errTagNameTaken):
		writeError(w, http.StatusConflict, "tag_name_taken", err.Error())
	case errors.Is(err, errTagLimit):
		writeError(w, http.StatusConflict, "tag_limit", err.Error())
	case errors.Is(err, errTagNotAllowed):
		writeError(w, http.StatusConflict, "tag_not_allowed", err.Error())
	case errors.Is(err, errTagNotFound):
		writeError(w, http.StatusNotFound, "not_found", err.Error())
	case errors.Is(err, ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "message was not found")
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	default:
		s.domainError(w, err)
	}
}

func (s *server) listTags(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	revision, tags, err := s.store.listTags(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"revision": revision, "tags": tags})
}

func tagFieldDecoders(f *tagFields) map[string]func(*json.Decoder) error {
	return map[string]func(*json.Decoder) error{
		"name":      decodeStringField(&f.name),
		"color":     decodeStringField(&f.color),
		"scope":     decodeStringField(&f.scope),
		"timelines": decodeStringArray(&f.timelines),
	}
}

func (s *server) createTag(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var f tagFields
	if !readTagRequest(w, r, tagCatalogBodyBytes, tagFieldDecoders(&f), map[string]bool{"timelines": true}) {
		return
	}
	tag, err := s.store.createTag(r.Context(), currentDevice(r).ID, f)
	if err != nil {
		s.tagError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, tag)
}

func (s *server) updateTag(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var f tagFields
	var expected strictString
	fields := tagFieldDecoders(&f)
	fields["expected_revision"] = func(d *json.Decoder) error { return d.Decode(&expected) }
	if !readTagRequest(w, r, tagCatalogBodyBytes, fields, map[string]bool{"name": true, "color": true, "scope": true, "timelines": true}) {
		return
	}
	tag, removed, err := s.store.patchTag(r.Context(), currentDevice(r).ID, r.PathValue("tag_id"), string(expected), f)
	if err != nil {
		s.tagError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"tag": tag, "removed": removed})
}

func (s *server) deleteTag(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var expected strictString
	if !readTagRequest(w, r, 2048, map[string]func(*json.Decoder) error{
		"expected_revision": func(d *json.Decoder) error { return d.Decode(&expected) },
	}, nil) {
		return
	}
	removed, err := s.store.deleteTag(r.Context(), currentDevice(r).ID, r.PathValue("tag_id"), string(expected))
	if err != nil {
		s.tagError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]int64{"removed": removed})
}

func (s *server) getTagUsage(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	usage, err := s.store.tagUsage(r.Context(), r.PathValue("tag_id"))
	if err != nil {
		s.tagError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, usage)
}

func (s *server) assignTags(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var messages, add, remove *[]string
	if !readTagRequest(w, r, tagAssignBodyBytes, map[string]func(*json.Decoder) error{
		"message_ids": decodeStringArray(&messages),
		"add":         decodeStringArray(&add),
		"remove":      decodeStringArray(&remove),
	}, map[string]bool{"add": true, "remove": true}) {
		return
	}
	deref := func(list *[]string) []string {
		if list == nil {
			return nil
		}
		return *list
	}
	changes, err := s.store.assignTags(r.Context(), currentDevice(r).ID, deref(messages), deref(add), deref(remove))
	if err != nil {
		s.tagError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string][]tagChange{"changes": changes})
}

// The catalog is server-wide like the timeline catalog: content tokens may
// read it, only joined devices may change it.
func (s *server) registerTagRoutes(api *protectedAPI) {
	api.route("GET /api/v1/tags", readContent, s.listTags)
	api.HandleFunc("POST /api/v1/tags", s.createTag)
	api.HandleFunc("PATCH /api/v1/tags/{tag_id}", s.updateTag)
	api.HandleFunc("DELETE /api/v1/tags/{tag_id}", s.deleteTag)
	api.route("GET /api/v1/tags/{tag_id}/usage", readContent, s.getTagUsage)
}
