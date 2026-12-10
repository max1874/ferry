package ferry

import (
	"context"
	"database/sql"
	"errors"
	"math"
	"net/http"
	"net/url"
)

type exportPage struct {
	ArchiveID  string       `json:"archive_id"`
	Revision   string       `json:"revision"`
	Items      []exportItem `json:"items"`
	NextCursor int64        `json:"next_cursor"`
	HasMore    bool         `json:"has_more"`
}

type exportItem struct {
	ExpiresAt string      `json:"expires_at,omitempty"`
	ID        string      `json:"id"`
	Sequence  int64       `json:"sequence"`
	Entry     string      `json:"entry"`
	File      *exportFile `json:"file,omitempty"`
}

type exportFile struct {
	MediaType    string `json:"media_type,omitempty"`
	Name         string `json:"name"`
	Path         string `json:"path"`
	Size         int64  `json:"size"`
	DownloadURL  string `json:"download_url"`
	Presentation string `json:"presentation,omitempty"`
}

func (s *server) exportTimeline(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "invalid export query")
		return
	}
	for key, values := range q {
		if (key != "after" && key != "limit" && key != "revision") || len(values) != 1 || values[0] == "" {
			writeError(w, http.StatusBadRequest, "invalid_request", "expected only after, limit and revision, each with a single non-empty value")
			return
		}
	}
	after, err := parseNonNegativeInt64(q.Get("after"), 0)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "after must be a non-negative integer")
		return
	}
	limit, err := parseBoundedInt(q.Get("limit"), 100, 1, 200)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "limit must be an integer from 1 to 200")
		return
	}
	page, err := s.store.exportPage(r.Context(), currentDevice(r).ID, after, math.MaxInt64, limit, q.Get("revision"))
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, errExportChanged):
		writeError(w, http.StatusConflict, "export_changed", err.Error())
	case err != nil:
		s.internalError(w, err)
	default:
		writeJSON(w, http.StatusOK, page)
	}
}

// The listing ends at sequence through; revision, when set, must still be current.
func (s *Store) exportPage(ctx context.Context, deviceID string, after, through int64, limit int, revision string) (exportPage, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return exportPage{}, err
	}
	defer tx.Rollback()
	page := exportPage{NextCursor: after, Items: []exportItem{}}
	var authorized bool
	err = tx.QueryRowContext(ctx, `SELECT archive_id, revision, EXISTS (SELECT 1 FROM devices WHERE id = ?)
		FROM timelines WHERE id = ?`, deviceID, timelineID(ctx)).Scan(&page.ArchiveID, &page.Revision, &authorized)
	if err != nil {
		return exportPage{}, err
	}
	if !authorized {
		return exportPage{}, ErrUnauthorized
	}
	if revision != "" && revision != page.Revision {
		return exportPage{}, errExportChanged
	}

	rows, err := tx.QueryContext(ctx, `SELECT `+modernMessageColumns+`, COALESCE(f.favorite,0)`+modernMessageFrom+`
		LEFT JOIN message_favorites f ON f.message_id = m.id WHERE m.timeline_id=? AND m.sequence > ? AND m.sequence <= ?
		AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)
		ORDER BY m.sequence LIMIT ?`, timelineID(ctx), after, through, limit+1)
	if err != nil {
		return exportPage{}, err
	}
	defer rows.Close()
	for rows.Next() {
		if len(page.Items) == limit {
			page.HasMore = true
			continue // lookahead only; the next page owns this row
		}
		var favorite bool
		message, _, err := scanModernMessage(rows, &favorite)
		if err != nil {
			return exportPage{}, err
		}
		page.Items = append(page.Items, transcriptItem(message, favorite))
		page.NextCursor = message.Sequence
	}
	if err := rows.Err(); err != nil {
		return exportPage{}, err
	}
	return page, tx.Commit()
}

func transcriptItem(m Message, favorite bool) exportItem {
	item := exportItem{ID: m.ID, Sequence: m.Sequence, ExpiresAt: m.ExpiresAt}
	header := "[" + m.CreatedAt + "] " + m.SenderName
	if favorite {
		header += " [★]"
	}
	if m.EditedBy != "" {
		header += " (edited by " + m.EditedBy + ")"
	}
	if m.File == nil {
		item.Entry = header + "\n" + *m.Text + "\n\n"
	} else {
		f := m.File
		item.File = &exportFile{Name: f.Name, Path: "files/" + m.ID + "-" + exportBasename(f.Name), Size: f.Size, DownloadURL: f.DownloadURL, Presentation: f.Presentation, MediaType: f.MediaType}
		item.Entry = header + "\nFile: " + f.Name + "\n" + item.File.Path + "\n\n"
	}
	return item
}
