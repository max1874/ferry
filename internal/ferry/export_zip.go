package ferry

import (
	"archive/zip"
	"context"
	"errors"
	"io"
	"mime"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

const (
	zipTranscriptPage = 16 // at most ~1 MiB of text at a time
	zipFilePage       = 64
	zipBufferSize     = 64 << 10
	// archive/zip retains a header per entry. Bound those, not the number
	// of transcript pages or the archive byte offset (ZIP64 is automatic).
	maxZIPFiles = 100_000
)

func (s *server) downloadZIP(w http.ResponseWriter, r *http.Request) {
	hash, ok := hashDeviceToken(r.PathValue("ticket"))
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	g, ok := s.zipLinks.lookup(hash, s.now())
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), fileTransferTimeout)
	defer cancel()
	check := func() error { return g.check(ctx, s.store) }
	if err := check(); err != nil {
		if ctx.Err() != nil {
			panic(http.ErrAbortHandler)
		}
		s.zipError(w, err)
		return
	}
	if !s.now().Before(g.expiresAt) {
		s.downloadLinkNotFound(w)
		return
	}
	w.Header().Set("Accept-Ranges", "none")
	if len(r.Header.Values("Range")) != 0 {
		writeError(w, http.StatusRequestedRangeNotSatisfiable, "range_not_supported", "ZIP exports do not support Range requests")
		return
	}
	if r.Method == http.MethodHead {
		zipHeaders(w, g.archiveID)
		w.WriteHeader(http.StatusOK)
		return
	}
	if !s.zipLinks.start(hash) {
		writeError(w, http.StatusTooManyRequests, "export_busy", "ZIP download already active or server busy")
		return
	}
	defer s.zipLinks.finish(hash)
	if err := setFileDeadlines(w, false, 0); err != nil {
		s.internalError(w, err)
		return
	}
	out := &zipResponse{ctx: ctx, w: w, archiveID: g.archiveID, check: check}
	if err := s.streamZIP(ctx, g, out); err != nil {
		if out.started || ctx.Err() != nil {
			if ctx.Err() == nil {
				s.logger.Printf("ZIP export aborted: %v", err)
			}
			// Never turn a short archive into a successful chunked response,
			// append an error envelope, or defer Close on a failed zip.Writer.
			panic(http.ErrAbortHandler)
		}
		s.zipError(w, err)
	}
}

func (s *server) zipError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errExportChanged), errors.Is(err, ErrUnauthorized), errors.Is(err, os.ErrNotExist):
		s.downloadLinkNotFound(w)
	case errors.Is(err, ErrTooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, "export_too_large", "ZIP export exceeds the attachment count limit")
	default:
		s.internalError(w, err)
	}
}

func zipHeaders(w http.ResponseWriter, archiveID string) {
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": "Ferry-" + archiveID + ".zip"}))
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("X-Accel-Buffering", "no")
}

// Commit headers only on the first actual ZIP byte. Recheck even inside a
// slow single file, without doing a DB round trip per copy buffer.
type zipResponse struct {
	ctx       context.Context
	w         http.ResponseWriter
	archiveID string
	check     func() error
	lastCheck time.Time
	started   bool
}

func (o *zipResponse) Write(p []byte) (int, error) {
	if err := o.ctx.Err(); err != nil {
		return 0, err
	}
	if time.Since(o.lastCheck) >= time.Second {
		if err := o.check(); err != nil {
			return 0, err
		}
		o.lastCheck = time.Now()
	}
	if !o.started {
		zipHeaders(o.w, o.archiveID)
		o.started = true
	}
	n, err := o.w.Write(p)
	if err == nil && n != len(p) {
		err = io.ErrShortWrite
	}
	if err == nil {
		err = o.ctx.Err() // a disconnect during this write must stop the next source read
	}
	return n, err
}

func (s *Store) zipFileCount(ctx context.Context, last int64, limit int) (int, error) {
	var count int
	err := s.db.QueryRowContext(ctx, `SELECT count(*) FROM (SELECT 1 FROM messages m WHERE `+liveZIPFiles+` AND m.sequence<=? LIMIT ?)`, last, limit+1).Scan(&count)
	if count > limit {
		return 0, ErrTooLarge
	}
	return count, err
}

func (s *Store) writeZIPTranscript(ctx context.Context, g zipGrant, z *zip.Writer, buf []byte) error {
	text, err := zipEntry(z, "conversation.txt")
	if err != nil {
		return err
	}
	var after int64
	for {
		p, err := s.exportPage(ctx, g.deviceID, after, g.last, zipTranscriptPage, "")
		if err != nil {
			return err
		}
		if p.ArchiveID != g.archiveID {
			return errExportChanged
		}
		for _, item := range p.Items {
			for entry := item.Entry; len(entry) > 0; {
				n := copy(buf, entry)
				if _, err := text.Write(buf[:n]); err != nil {
					return err
				}
				entry = entry[n:]
			}
		}
		if !p.HasMore {
			return nil
		}
		after = p.NextCursor
	}
}

func (s *Store) writeZIPFiles(ctx context.Context, g zipGrant, z *zip.Writer, buf []byte, count int) error {
	// Release each page's SQL connection before opening a blob.
	where, params := g.group.filter()
	var after int64
	written := 0
	for written < count {
		if err := g.check(ctx, s); err != nil {
			return err
		}
		files, err := s.queryModernMessages(ctx, selectModernMessage+`WHERE `+where+` AND m.sequence>? AND m.sequence<=? ORDER BY m.sequence LIMIT ?`, append(params, after, g.last, zipFilePage)...)
		if err != nil {
			return err
		}
		if len(files) == 0 || len(files) > count-written {
			return errExportChanged
		}
		for _, m := range files {
			if err := g.check(ctx, s); err != nil {
				return err
			}
			if err := s.copyZIPFile(z, m, g.group.filePath(m), buf); err != nil {
				return err
			}
			after = m.Sequence
			written++
		}
	}
	return nil
}

func (s *server) streamZIP(ctx context.Context, g zipGrant, out *zipResponse) error {
	gate := &zipSeal{dst: out}
	z := zip.NewWriter(gate)
	buf := make([]byte, zipBufferSize)
	var count int
	if g.group != nil {
		count = len(g.group.ids)
	} else {
		var err error
		count, err = s.store.zipFileCount(ctx, g.last, maxZIPFiles)
		if err != nil {
			return err
		}
		if err := s.store.writeZIPTranscript(ctx, g, z, buf); err != nil {
			return err
		}
	}
	if err := s.store.writeZIPFiles(ctx, g, z, buf, count); err != nil {
		return err
	}
	if err := out.check(); err != nil {
		return err
	}
	if err := z.Flush(); err != nil { // drain the last file before any central directory output
		return err
	}
	gate.closing = true
	if err := z.Close(); err != nil {
		return err
	}
	// Flush preceding bytes to the transport, then take one last live
	// snapshot at the seal. No SQLite transaction waits on the client.
	if err := http.NewResponseController(out.w).Flush(); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return err
	}
	if err := out.check(); err != nil {
		return err
	}
	_, err := out.Write(gate.tail)
	return err
}

func zipEntry(z *zip.Writer, name string) (io.Writer, error) {
	return z.CreateHeader(&zip.FileHeader{Name: name, Method: zip.Store})
}

func (s *Store) copyZIPFile(z *zip.Writer, m Message, entryName string, buf []byte) error {
	// queryMessages validated both the ID and stored blob name. Never open
	// the display name, traverse directories, or follow a substituted link.
	path := filepath.Join(s.blobsDir, m.ID+".blob")
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() != m.File.Size {
		return errors.New("invalid ZIP source blob")
	}
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil {
		return err
	}
	if !os.SameFile(info, opened) {
		return errors.New("ZIP source blob replaced")
	}
	dst, err := zipEntry(z, entryName)
	if err != nil {
		return err
	}
	// LimitReader avoids os.File.WriteTo bypassing the shared buffer and
	// bounds a growing file. CRC and data descriptor are computed in flight.
	n, err := io.CopyBuffer(dst, io.LimitReader(f, m.File.Size+1), buf)
	if err != nil {
		return err
	}
	info, err = os.Lstat(path)
	if err != nil {
		return err
	}
	if n != m.File.Size || info.Size() != n || !os.SameFile(info, opened) {
		return errors.New("ZIP source blob changed during copy")
	}
	return nil
}

// During Close only, withhold the end of the most recent nonempty write (up
// to one comment-free EOCD record). This lets even a large ZIP64 directory
// stream normally without making it readable before the final live check.
// archive/zip owns *all* format encoding, offsets, checksums and descriptors.
type zipSeal struct {
	dst     io.Writer
	closing bool
	tail    []byte
}

func (g *zipSeal) Write(p []byte) (int, error) {
	if !g.closing || len(p) == 0 {
		return g.dst.Write(p)
	}
	if len(g.tail) != 0 {
		if _, err := g.dst.Write(g.tail); err != nil {
			return 0, err
		}
	}
	n := len(p) - min(22, len(p))
	if n > 0 {
		if wrote, err := g.dst.Write(p[:n]); err != nil {
			return wrote, err
		}
	}
	g.tail = append(g.tail[:0], p[n:]...)
	return len(p), nil
}

func noStore(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		next.ServeHTTP(w, r)
	})
}
