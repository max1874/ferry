package ferry

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode"
)

const aiArtifactMaxBody = aiMediaMaxTotalBytes + maxJSONBody + multipartOverhead
const aiArtifactHeaderLimit = 16 << 10

// A body-wide cap alone would allow a 64 MiB MIME preamble before lease
// validation. Each parser phase has a separate cap; the multipart reader's
// small buffered read-ahead stays inside the transport envelope as well.
type aiPartReader struct {
	r    io.Reader
	left int64
}

func (r *aiPartReader) Read(b []byte) (int, error) {
	if r.left <= 0 {
		return 0, ErrTooLarge
	}
	if int64(len(b)) > r.left {
		b = b[:r.left]
	}
	n, err := r.r.Read(b)
	r.left -= int64(n)
	return n, err
}

type aiArtifactForm struct {
	body   io.Reader
	stream *aiPartReader
	parts  *multipart.Reader
}

func artifactParseError(err error) error {
	var large *http.MaxBytesError
	if errors.As(err, &large) || errors.Is(err, ErrTooLarge) || errors.Is(err, multipart.ErrMessageTooLarge) {
		return ErrTooLarge
	}
	return fmt.Errorf("%w: invalid or incomplete artifact form", ErrInvalid)
}

func artifactDisposition(p *multipart.Part) (map[string]string, error) {
	if len(p.Header.Values("Content-Disposition")) != 1 || len(p.Header.Values("Content-Type")) > 1 || len(p.Header.Values("Content-Transfer-Encoding")) != 0 {
		return nil, ErrInvalid
	}
	media, params, err := mime.ParseMediaType(p.Header.Get("Content-Disposition"))
	if err != nil || media != "form-data" {
		return nil, ErrInvalid
	}
	return params, nil
}

func openArtifactForm(w http.ResponseWriter, r *http.Request) (*aiArtifactForm, aiPublication, error) {
	var p aiPublication
	if r.ContentLength > aiArtifactMaxBody {
		return nil, p, ErrTooLarge
	}
	_, params, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	boundary := params["boundary"]
	if err != nil || len(boundary) == 0 || len(boundary) > 70 {
		return nil, p, ErrInvalid
	}
	body := http.MaxBytesReader(w, r.Body, aiArtifactMaxBody)
	stream := &aiPartReader{body, aiArtifactHeaderLimit}
	// As in openUpload, truncated headers of an extra part must never look
	// like the form's closing boundary (Go can otherwise return bare EOF).
	parts := multipart.NewReader(io.MultiReader(stream, strings.NewReader("\r\n\r\n")), boundary)
	first, err := parts.NextRawPart()
	if err != nil {
		return nil, p, artifactParseError(err)
	}
	disposition, err := artifactDisposition(first)
	if err != nil || len(disposition) != 1 || disposition["name"] != "result" {
		return nil, p, ErrInvalid
	}
	stream.left = maxJSONBody + aiArtifactHeaderLimit
	raw, err := io.ReadAll(io.LimitReader(first, maxJSONBody+1))
	if err != nil {
		return nil, p, artifactParseError(err)
	}
	if len(raw) > maxJSONBody {
		return nil, p, ErrTooLarge
	}
	if err := aiDecodeFields(raw, p.fields(), aiFields{"inline_keyboard": aiValue(&p.Keyboard)}); err != nil {
		return nil, p, ErrInvalid
	}
	if err := p.validate(true); err != nil {
		return nil, p, err
	}
	return &aiArtifactForm{body, stream, parts}, p, nil
}

// Validate the original parameter, not Part.FileName(), which silently strips
// directories. Portable basenames keep a connector from returning unsafe local
// save targets. Neither basename nor media type is used to locate the blob.
var aiReservedBasename = regexp.MustCompile(`(?i)^(con|conin\$|conout\$|prn|aux|nul|(?:com|lpt)[1-9¹²³]) *(?:\.|$)`)

func aiArtifactName(raw string) (string, error) {
	name, err := normalizeFileName(raw)
	if err != nil {
		return "", err
	}
	if name != raw || strings.ContainsAny(name, `<>:"|?*`) || strings.TrimSpace(name) != name || strings.HasSuffix(name, ".") || aiReservedBasename.MatchString(name) || integrationTokenInName.MatchString(name) ||
		strings.ContainsFunc(name, func(r rune) bool { return unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp) }) {
		return "", ErrInvalid
	}
	return name, nil
}

func (form *aiArtifactForm) stage(ctx context.Context, dir string) ([]aiStagedArtifact, error) {
	var files []aiStagedArtifact
	var total int64
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		form.stream.left = aiArtifactHeaderLimit
		part, err := form.parts.NextRawPart()
		if err == io.EOF && len(files) > 0 {
			// Count any MIME epilogue too, including for chunked transports.
			if _, err := io.Copy(io.Discard, form.body); err != nil {
				return nil, artifactParseError(err)
			}
			return files, nil
		}
		if err != nil {
			return nil, artifactParseError(err)
		}
		if len(files) == aiMediaMaxFiles {
			return nil, ErrTooLarge
		}
		params, err := artifactDisposition(part)
		if err != nil || len(params) != 2 || params["name"] != "file" {
			return nil, ErrInvalid
		}
		name, err := aiArtifactName(params["filename"])
		if err != nil {
			return nil, err
		}
		media, _, err := mime.ParseMediaType(part.Header.Get("Content-Type"))
		if err != nil || !strings.Contains(media, "/") || strings.Contains(media, "*") {
			return nil, ErrInvalid
		}
		limit := min(int64(aiMediaMaxFileBytes), int64(aiMediaMaxTotalBytes)-total)
		form.stream.left = limit + aiArtifactHeaderLimit
		f, err := stageArtifact(part, dir, name, media, limit)
		if err != nil {
			return nil, err
		}
		total += f.Size
		files = append(files, f)
	}
}

func stageArtifact(part *multipart.Part, dir, name, media string, limit int64) (aiStagedArtifact, error) {
	f := aiStagedArtifact{aiArtifactIdentity: aiArtifactIdentity{Name: name, MediaType: media}}
	hash := sha256.New()
	var dst io.Writer = hash
	var disk *os.File
	var err error
	if dir != "" {
		f.id, err = newID()
		if err != nil {
			return f, err
		}
		f.path = filepath.Join(dir, f.id)
		disk, err = os.OpenFile(f.path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return f, err
		}
		defer disk.Close()
		dst = io.MultiWriter(disk, hash)
	}
	f.Size, err = io.Copy(dst, io.LimitReader(part, limit+1))
	if err != nil {
		var fs *os.PathError
		if errors.As(err, &fs) {
			return f, err
		}
		return f, artifactParseError(err)
	}
	if f.Size > limit {
		return f, ErrTooLarge
	}
	copy(f.SHA256[:], hash.Sum(nil))
	if disk != nil {
		if err := disk.Sync(); err != nil {
			return f, err
		}
		return f, disk.Close()
	}
	return f, nil
}

func (s *server) aiArtifactResult(w http.ResponseWriter, r *http.Request) {
	controller := http.NewResponseController(w)
	if err := controller.SetReadDeadline(time.Now().Add(15 * time.Second)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		s.internalError(w, err)
		return
	}
	form, p, err := openArtifactForm(w, r)
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	body, status, err := s.artifactIntake(r.Context(), controller, form, p)
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, status, body)
}

func (s *server) artifactIntake(ctx context.Context, controller *http.ResponseController, form *aiArtifactForm, p aiPublication) (body any, status int, err error) {
	ticket, err := newID()
	if err != nil {
		return nil, 0, err
	}
	var stage, reserved bool
	defer func() {
		if !reserved {
			return
		}
		// Even a failed Commit can be ambiguous. Use the exact ticket, not
		// the cancelled request context, to reconcile against durable state.
		cleanup, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if cleanupErr := s.store.cleanupAIArtifacts(cleanup, ticket); cleanupErr != nil {
			err = cleanupErr
		}
	}()
	_, _, err = s.aiTransaction(ctx, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		g, err := s.store.aiPublicationGrant(ctx, tx, timeline, generation, p, true)
		if err != nil {
			return nil, 0, err
		}
		stage = g.state == "claimed"
		if !stage {
			var artifact bool
			err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM ai_artifact_messages WHERE job=?)`, p.ID).Scan(&artifact)
			if err != nil {
				return nil, 0, err
			}
			if !artifact {
				return nil, 0, errAIStale
			}
		}
		// Never reserve cleanup authority over a pre-existing directory, even
		// in the unlikely event of an ID collision.
		if _, err := os.Lstat(s.store.artifactDir(ticket)); !errors.Is(err, os.ErrNotExist) {
			if err == nil {
				err = errors.New("artifact intake ticket collision")
			}
			return nil, 0, err
		}
		res, err := tx.ExecContext(ctx, `INSERT INTO ai_artifact_intake(singleton,ticket,generation) VALUES(1,?,?) ON CONFLICT DO NOTHING`, ticket, generation)
		if err != nil {
			return nil, 0, err
		}
		n, err := res.RowsAffected()
		reserved = err == nil && n == 1
		if err == nil && !reserved {
			err = errAICapacity
		}
		return nil, 0, err
	})
	if err != nil {
		return nil, 0, err
	}
	return s.receiveArtifacts(ctx, controller, form, p, ticket, stage)
}

func (s *server) receiveArtifacts(ctx context.Context, c *http.ResponseController, form *aiArtifactForm, p aiPublication, ticket string, stage bool) (any, int, error) {
	deadline := time.Now().Add(5 * time.Minute)
	if err := c.SetReadDeadline(deadline); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return nil, 0, err
	}
	if err := c.SetWriteDeadline(deadline.Add(time.Minute)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return nil, 0, err
	}
	var dir string
	if stage {
		var err error
		dir, err = s.store.openArtifactDir(ctx, ticket)
		if err != nil {
			return nil, 0, err
		}
	}
	files, err := form.stage(ctx, dir)
	if err != nil {
		return nil, 0, err
	}
	return s.aiTransaction(ctx, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		id, err := s.store.aiPublish(ctx, tx, timeline, generation, p, files...)
		return map[string]string{"message_id": id}, 200, err
	})
}
