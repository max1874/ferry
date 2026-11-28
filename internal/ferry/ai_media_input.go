package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
)

const (
	aiMediaMaxFiles      = 16
	aiMediaMaxFileBytes  = 50 << 20
	aiMediaMaxTotalBytes = 64 << 20
)

var errAIMediaUnavailable = errors.New("active connector does not support media")

type aiAttachmentInfo struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	MediaType string `json:"media_type"`
	Size      int64  `json:"size"`
}

func (s *Store) aiInspectFile(info aiAttachmentInfo) (int64, error) {
	name, err := normalizeFileName(info.Name)
	if err != nil || name != info.Name || normalizeMediaType(info.MediaType) != info.MediaType || !validID(info.ID) || info.Size < 0 {
		return 0, errAIStale
	}
	if info.Size > aiMediaMaxFileBytes {
		return 0, fmt.Errorf("%w: AI files may not exceed 50 MiB", ErrTooLarge)
	}
	// Metadata is not evidence of a readable original. Inspect the canonical
	// regular blob without reading a second data copy into memory or SQLite.
	f, err := s.openStoredBlob(info.ID, info.ID+".blob", info.Size)
	if errors.Is(err, ErrNotFound) {
		return 0, errAIStale
	}
	if err != nil {
		return 0, err
	}
	stat, err := f.Stat()
	if err = errors.Join(err, f.Close()); err != nil {
		return 0, err
	}
	return stat.ModTime().UnixNano(), nil
}

func (s *Store) aiBindFiles(ctx context.Context, tx *sql.Tx, q aiInvocation, timeline, owner string) error {
	var total int64
	for pos, id := range q.FileIDs {
		var sequence int64
		info := aiAttachmentInfo{ID: id}
		err := tx.QueryRowContext(ctx, `SELECT f.sequence,f.file_name,f.media_type,f.file_size FROM messages f
		 WHERE f.id=? AND f.timeline_id=? AND f.sender_device_id=? AND `+aiOriginalFile, id, timeline, owner).Scan(&sequence, &info.Name, &info.MediaType, &info.Size)
		if errors.Is(err, sql.ErrNoRows) {
			return errAIStale
		}
		if err != nil {
			return err
		}
		modified, err := s.aiInspectFile(info)
		if err != nil {
			return err
		}
		total += info.Size
		if total > aiMediaMaxTotalBytes {
			return fmt.Errorf("%w: AI inputs may not exceed 64 MiB together", ErrTooLarge)
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO ai_job_files(job,position,file_id,source_sequence,blob_modified) VALUES(?,?,?,?,?)`, q.ID, pos, id, sequence, modified); err != nil {
			return err
		}
	}
	return nil
}

func aiCurrentMediaClient(ctx context.Context, tx *sql.Tx, generation, client string) error {
	var current bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM ai_clients WHERE generation=? AND client=? AND controls_version=2 AND media_version=1 AND `+aiFresh+`)`, generation, client).Scan(&current)
	if err == nil && !current {
		return errAIStale
	}
	return err
}

func (s *Store) aiClaimFiles(ctx context.Context, tx *sql.Tx, j *aiJob, media int) error {
	files, err := s.aiSourceFiles(ctx, tx, j.ID)
	if len(files) > 0 && (media != 1 || j.Kind != "prompt") {
		return errAIStale
	}
	j.Attachments = files
	return err
}

func (s *Store) aiCheckSourceFiles(ctx context.Context, tx *sql.Tx, id string) error {
	_, err := s.aiSourceFiles(ctx, tx, id)
	return err
}

// Called after joining ai_valid_sources under this same reservation. Never
// treat a missing association as a text-only prompt or a shorter set.
func (s *Store) aiSourceFiles(ctx context.Context, tx *sql.Tx, id string) ([]aiAttachmentInfo, error) {
	var expected int
	if err := tx.QueryRowContext(ctx, `SELECT file_count FROM ai_jobs WHERE id=?`, id).Scan(&expected); err != nil {
		return nil, err
	}
	if expected == 0 {
		return nil, nil
	}
	if expected < 1 || expected > aiMediaMaxFiles {
		return nil, errAIStale
	}
	rows, err := tx.QueryContext(ctx, `SELECT f.id,f.file_name,f.media_type,f.file_size,a.blob_modified FROM ai_job_files a JOIN messages f ON f.id=a.file_id
	 WHERE a.job=? AND a.stale=0 AND f.sequence=a.source_sequence ORDER BY a.position`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var total int64
	files := make([]aiAttachmentInfo, 0, expected)
	for rows.Next() {
		var info aiAttachmentInfo
		var pinned int64
		if err := rows.Scan(&info.ID, &info.Name, &info.MediaType, &info.Size, &pinned); err != nil {
			return nil, err
		}
		modified, err := s.aiInspectFile(info)
		if err != nil {
			return nil, err
		}
		if pinned != modified {
			return nil, errAIStale
		}
		total += info.Size
		if total > aiMediaMaxTotalBytes {
			return nil, errAIStale
		}
		files = append(files, info)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(files) != expected {
		return nil, errAIStale
	}
	return files, nil
}

type aiMediaLease struct{ client, generation, id, lease string }

func (q *aiMediaLease) fields() aiFields {
	return aiFields{"client_id": aiString(&q.client), "generation": aiString(&q.generation), "id": aiString(&q.id), "lease": aiString(&q.lease)}
}

func (q aiMediaLease) valid() bool {
	return validID(q.client) && validID(q.generation) && validID(q.id) && validID(q.lease)
}

// Caller holds the writer reservation and has revalidated the exact bridge
// bearer. Check, do not renew: only a claim poll may advance the heartbeat.
func (s *Store) aiCheckMediaPrompt(ctx context.Context, tx *sql.Tx, timeline, generation string, q aiMediaLease) error {
	if q.generation != generation {
		return errAIStale
	}
	var owner string
	err := tx.QueryRowContext(ctx, `SELECT j.owner FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id
	 JOIN ai_clients c ON c.client=j.client AND c.generation=j.generation
	 WHERE j.id=? AND j.lease=? AND j.client=? AND j.timeline=? AND j.generation=? AND j.state='claimed' AND j.kind='prompt' AND j.lane='turn'
	 AND c.media_version=1 AND c.controls_version=2 AND `+aiFresh, q.id, q.lease, q.client, timeline, generation).Scan(&owner)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !s.aiOperators.allows(owner)) {
		return errAIStale
	}
	if err != nil {
		return err
	}
	if err := s.aiCheckSourceFiles(ctx, tx, q.id); err != nil {
		return err
	}
	// The writer fence excludes revocations, not the passage of time while
	// checking storage. Don't admit processing on an expired heartbeat.
	return aiCurrentMediaClient(ctx, tx, generation, q.client)
}

func (s *server) aiAttachmentCheck(w http.ResponseWriter, r *http.Request) {
	var q aiMediaLease
	if !aiRead(w, r, q.fields(), nil) {
		return
	}
	if !q.valid() {
		s.domainError(w, ErrInvalid)
		return
	}
	s.aiWrite(w, r, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		if err := s.store.aiCheckMediaPrompt(ctx, tx, timeline, generation, q); err != nil {
			return nil, 0, err
		}
		return map[string]bool{"authorized": true}, http.StatusOK, nil
	})
}

func (s *server) aiAttachment(w http.ResponseWriter, r *http.Request) {
	var q aiMediaLease
	var fileID string
	fields := q.fields()
	fields["file_id"] = aiString(&fileID)
	if !aiRead(w, r, fields, nil) {
		return
	}
	if !q.valid() || !validID(fileID) {
		s.domainError(w, ErrInvalid)
		return
	}
	var file *os.File
	var size int64
	_, _, err := s.aiTransaction(r.Context(), true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		if err := s.store.aiCheckMediaPrompt(ctx, tx, timeline, generation, q); err != nil {
			return nil, 0, err
		}
		var blobName string
		var modified int64
		err := tx.QueryRowContext(ctx, `SELECT f.blob_name,f.file_size,a.blob_modified FROM ai_jobs j JOIN ai_job_files a ON a.job=j.id
		 JOIN messages f ON f.id=a.file_id AND f.sequence=a.source_sequence
		 WHERE j.id=? AND a.file_id=? AND a.position<j.file_count AND a.stale=0
		 AND f.timeline_id=j.timeline AND f.sender_device_id=j.owner AND `+aiOriginalFile, q.id, fileID).Scan(&blobName, &size, &modified)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, 0, errAIStale
		}
		if err != nil {
			return nil, 0, err
		}
		if size < 0 || size > aiMediaMaxFileBytes {
			return nil, 0, errAIStale
		}
		file, err = s.store.openStoredBlob(fileID, blobName, size)
		if errors.Is(err, ErrNotFound) {
			return nil, 0, errAIStale
		}
		if err != nil {
			return nil, 0, err
		}
		stat, err := file.Stat()
		if err == nil && stat.ModTime().UnixNano() != modified {
			err = errAIStale
		}
		return nil, 0, err
	})
	if file != nil {
		defer file.Close() // includes a failed commit after a successful open
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	// The open descriptor is an authorized in-flight read. Do not hold a
	// writer reservation while streaming; recall blocks all subsequent reads.
	if err := setFileDeadlines(w, false); err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", "attachment")
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
	w.WriteHeader(http.StatusOK)
	if _, err := io.CopyN(w, file, size); err != nil {
		s.logger.Printf("stream AI input: %v", err)
	}
}
