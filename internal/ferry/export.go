package ferry

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/url"
	"path"
	"strings"
)

// Install on both new and existing databases. A fresh stamp is committed with
// each visible change, not with device/settings writes or recall cleanup. In
// particular, a restored backup that takes a different edit at the same
// sequence won't accidentally accept a revision from the discarded history.
const exportSchema = `
CREATE TABLE IF NOT EXISTS export_state (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    archive_id TEXT NOT NULL,
    revision TEXT NOT NULL
);
INSERT INTO export_state (singleton, archive_id, revision)
VALUES (1, lower(hex(randomblob(16))), lower(hex(randomblob(16))))
ON CONFLICT(singleton) DO NOTHING;
CREATE TRIGGER IF NOT EXISTS export_on_message AFTER INSERT ON messages BEGIN
    UPDATE export_state SET revision = lower(hex(randomblob(16)));
END;
CREATE TRIGGER IF NOT EXISTS export_on_edit AFTER INSERT ON message_edits BEGIN
    UPDATE export_state SET revision = lower(hex(randomblob(16)));
END;
CREATE TRIGGER IF NOT EXISTS export_on_recall AFTER INSERT ON retractions BEGIN
    UPDATE export_state SET revision = lower(hex(randomblob(16)));
END;
`

var errExportChanged = errors.New("the timeline changed during export")

type exportPage struct {
	ArchiveID  string       `json:"archive_id"`
	Revision   string       `json:"revision"`
	Items      []exportItem `json:"items"`
	NextCursor int64        `json:"next_cursor"`
	HasMore    bool         `json:"has_more"`
}

type exportItem struct {
	ID       string      `json:"id"`
	Sequence int64       `json:"sequence"`
	Entry    string      `json:"entry"`
	File     *exportFile `json:"file,omitempty"`
}

type exportFile struct {
	Name        string `json:"name"`
	Path        string `json:"path"`
	Size        int64  `json:"size"`
	DownloadURL string `json:"download_url"`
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
	page, err := s.store.exportPage(r.Context(), currentDevice(r).ID, after, limit, q.Get("revision"))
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

func (s *Store) exportPage(ctx context.Context, deviceID string, after int64, limit int, revision string) (exportPage, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return exportPage{}, err
	}
	defer tx.Rollback()
	page := exportPage{NextCursor: after, Items: []exportItem{}}
	var authorized bool
	err = tx.QueryRowContext(ctx, `SELECT archive_id, revision, EXISTS (SELECT 1 FROM devices WHERE id = ?)
		FROM export_state WHERE singleton = 1`, deviceID).Scan(&page.ArchiveID, &page.Revision, &authorized)
	if err != nil {
		return exportPage{}, err
	}
	if !authorized {
		return exportPage{}, ErrUnauthorized
	}
	if revision != "" && revision != page.Revision {
		return exportPage{}, errExportChanged
	}

	rows, err := tx.QueryContext(ctx, `SELECT `+messageColumns+`, COALESCE(f.favorite,0)`+messageFrom+`
		LEFT JOIN message_favorites f ON f.message_id = m.id WHERE m.sequence > ?
		AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)
		ORDER BY m.sequence LIMIT ?`, after, limit+1)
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
		message, _, err := scanMessage(rows, &favorite)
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
	item := exportItem{ID: m.ID, Sequence: m.Sequence}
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
		item.File = &exportFile{Name: f.Name, Path: "files/" + m.ID + "-" + exportBasename(f.Name), Size: f.Size, DownloadURL: f.DownloadURL}
		item.Entry = header + "\nFile: " + f.Name + "\n" + item.File.Path + "\n\n"
	}
	return item
}

// The original name belongs in the transcript, not in a filesystem path.
// ASCII avoids provider-specific Unicode normalization and byte truncation;
// the mandatory ID prefix prevents case collisions and Windows device names.
func exportBasename(original string) string {
	const maxBytes = 120 // whole component <= 153 bytes including ID + hyphen
	name := strings.Map(func(r rune) rune {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '.' || r == '-' || r == '_' {
			return r
		}
		return '_'
	}, original)
	name = strings.Trim(name, ".")
	if len(name) > maxBytes {
		ext := path.Ext(name)
		if len(ext) > 16 {
			ext = "" // not a short, useful extension
		}
		name = strings.TrimRight(name[:maxBytes-len(ext)], ".") + ext
	}
	if name == "" {
		return "file"
	}
	return name
}
