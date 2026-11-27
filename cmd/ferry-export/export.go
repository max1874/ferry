package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
)

const transcript = "conversation.txt"

// Bind the checkpoint to this transcript name. The legacy "transcript"
// checkpoint (including a pending replacement) belongs to the old path only.
const transcriptReceipt = transcript + ".receipt"

// Keep one tiny receipt per output, not an in-memory manifest proportional to
// history. Record the intended hash BEFORE publication: a killed process may
// leave either side of a transcript replacement, but never an ambiguous copy.
type output struct {
	path, receipt string
	before, after string
}

func inspect(root *os.Root, path, receipt string, size int64) (output, error) {
	o := output{path: path, receipt: state + receipt}
	collision := fmt.Errorf("unconfirmed or changed %s; move it aside or choose another destination", path)
	b, err := small(root, o.receipt)
	if err != nil {
		return o, err
	}
	var old, next string
	if b != nil {
		fields := strings.Split(string(b), "\n")
		if len(fields) != 3 || fields[0] != path || len(fields[2]) != 64 {
			return o, collision
		}
		old, next = fields[1], fields[2]
	}
	s, err := regular(root, path)
	if err != nil || s == nil {
		return o, err
	}
	if b == nil || size >= 0 && s.Size() != size {
		return o, collision
	}
	f, err := root.Open(path)
	if err != nil {
		return o, err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return o, err
	}
	o.before = fmt.Sprintf("%x", h.Sum(nil))
	if o.before != old && o.before != next {
		return o, collision
	}
	return o, nil
}

func (o output) publish(root *os.Root, tmp string) error {
	if o.before == o.after {
		return nil
	}
	checkpoint := func(old string) error {
		return replace(root, o.receipt, state+"receipt.tmp", []byte(o.path+"\n"+old+"\n"+o.after))
	}
	if err := checkpoint(o.before); err != nil {
		return err
	}
	if o.before == "" {
		// Rename on Unix would silently overwrite a late collision. Link is an
		// atomic no-replace publication of the already verified regular file.
		if err := root.Link(tmp, o.path); err != nil {
			// Never let the pending receipt certify a racing user file, even
			// if its bytes happen to match (notably a zero-byte attachment).
			return errors.Join(fmt.Errorf("publish without overwriting (destination must support hard links): %w", err), root.Remove(o.receipt))
		}
		return nil
	}
	if err := root.Rename(tmp, o.path); err != nil {
		return err
	}
	return checkpoint("")
}

func scratch(root *os.Root, name string) (*os.File, error) {
	if err := discard(root, name); err != nil {
		return nil, err
	}
	return exclusive(root, name)
}

func (a *apiClient) save(ctx context.Context, r *os.Root, it item, progress io.Writer) (bool, error) {
	f := it.File
	o, err := inspect(r, f.Path, it.ID, *f.Size)
	if err != nil || o.before != "" {
		return false, err
	}
	fmt.Fprintf(progress, "Downloading attachment #%d (%d bytes)\n", it.Sequence, *f.Size)
	resp, err := a.request(ctx, "GET", f.URL, nil, http.StatusOK)
	if err != nil {
		return false, err
	}
	defer resp.Body.Close()
	if resp.ContentLength >= 0 && resp.ContentLength != *f.Size {
		return false, errors.New("attachment length disagrees with manifest")
	}
	const tmp = state + "attachment.tmp"
	w, err := exclusive(r, tmp)
	if err != nil {
		return false, err
	}
	defer r.Remove(tmp)
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(w, h), io.LimitReader(resp.Body, *f.Size+1))
	var diskError *os.PathError
	if err != nil && !errors.As(err, &diskError) {
		err = errors.New("attachment transfer interrupted; run again") // no remote error text
	}
	if err == nil && n != *f.Size {
		err = errors.New("attachment size disagrees with manifest")
	}
	if err == nil {
		err = w.Sync()
	}
	if err := errors.Join(err, w.Close()); err != nil {
		return false, err
	}
	o.after = fmt.Sprintf("%x", h.Sum(nil))
	return true, o.publish(r, tmp)
}

func (a *apiClient) export(ctx context.Context, dest string, progress io.Writer) error {
	p, err := a.page(ctx, 0, "", "")
	if err != nil {
		return fmt.Errorf("export manifest: %w", err)
	}
	r, err := openArchive(dest, p.ArchiveID)
	if err != nil {
		return err
	}
	defer r.Close()
	l, err := lock(r, state+"writer.lock")
	if err != nil {
		return err
	}
	defer l.Close()
	if err := discard(r, state+"attachment.tmp"); err != nil { // left by a killed writer
		return err
	}
	if err := directory(r, "files"); err != nil {
		return err
	}
	if _, err := inspect(r, transcript, transcriptReceipt, -1); err != nil {
		return err
	}
	const tmp = state + "transcript.tmp"
	w, err := scratch(r, tmp)
	if err != nil {
		return err
	}
	defer r.Remove(tmp)
	defer w.Close()
	h := sha256.New()
	text := io.MultiWriter(w, h)
	entries, downloaded, reused := 0, 0, 0
	for {
		fmt.Fprintf(progress, "Checking %d entries through sequence %d\n", len(p.Items), *p.Next)
		for _, it := range p.Items {
			if err := ctx.Err(); err != nil {
				return err
			}
			if it.File != nil {
				fresh, err := a.save(ctx, r, it, progress)
				if err != nil {
					return fmt.Errorf("attachment #%d: %w", it.Sequence, err)
				}
				if fresh {
					downloaded++
				} else {
					reused++
				}
			}
			if _, err := io.WriteString(text, it.Entry); err != nil {
				return err
			}
			entries++
		}
		if !*p.More {
			break
		}
		p, err = a.page(ctx, *p.Next, p.ArchiveID, p.Revision)
		if err != nil {
			return fmt.Errorf("export manifest: %w", err)
		}
	}
	if err := w.Sync(); err != nil {
		return err
	}
	if err := w.Close(); err != nil {
		return err
	}
	// Even a one-page snapshot can change (or the device be revoked) while
	// its last attachment is in flight. Fence it before publishing the text.
	fence, err := a.page(ctx, *p.Next, p.ArchiveID, p.Revision)
	if err != nil {
		return fmt.Errorf("final snapshot check: %w", err)
	}
	if len(fence.Items) != 0 || *fence.More {
		return errors.New("final snapshot check: expected an empty page; run again")
	}
	// Check again immediately before replacing the transcript; the user might
	// have changed it during a long download.
	o, err := inspect(r, transcript, transcriptReceipt, -1)
	if err != nil {
		return err
	}
	o.after = fmt.Sprintf("%x", h.Sum(nil))
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := o.publish(r, tmp); err != nil {
		return err
	}
	fmt.Fprintf(progress, "%s: %d entries, %d downloaded, %d reused\n", r.Name(), entries, downloaded, reused)
	return nil
}
