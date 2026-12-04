package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

func directory(root *os.Root, name string) error {
	if err := root.Mkdir(name, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	s, err := root.Lstat(name)
	if err == nil && !s.IsDir() {
		return fmt.Errorf("%s is not a real directory", name)
	}
	return err
}

// Neither a symlink (even one inside the root) nor a special file counts as
// an existing copy. A nil FileInfo means absent, not empty.
func regular(root *os.Root, name string) (os.FileInfo, error) {
	s, err := root.Lstat(name)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err == nil && !s.Mode().IsRegular() {
		return nil, fmt.Errorf("refusing non-regular file %s", name)
	}
	return s, err
}

func small(root *os.Root, name string) ([]byte, error) {
	s, err := regular(root, name)
	if err != nil || s == nil {
		return nil, err
	}
	f, err := root.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	b, err := io.ReadAll(io.LimitReader(f, 8193))
	if len(b) > 8192 {
		return nil, errors.New("oversized marker, credential or checkpoint")
	}
	return b, err
}

func exclusive(root *os.Root, name string) (*os.File, error) {
	return root.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
}

func put(root *os.Root, name string, data []byte) error {
	f, err := exclusive(root, name)
	if err != nil {
		return err
	}
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	return errors.Join(err, f.Close())
}

// Only use for reserved private scratch paths while holding the writer lock.
// Unlink rather than truncating: scratch may survive a crash after publication.
func discard(root *os.Root, name string) error {
	err := root.Remove(name)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

func replace(root *os.Root, name, scratch string, data []byte) error {
	if err := discard(root, scratch); err != nil {
		return err
	}
	defer root.Remove(scratch)
	if err := put(root, scratch, data); err != nil {
		return err
	}
	return root.Rename(scratch, name)
}

func lock(root *os.Root, name string) (*os.File, error) {
	if _, err := regular(root, name); err != nil {
		return nil, err
	}
	f, err := root.OpenFile(name, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err := tryLock(f); err != nil {
		f.Close()
		return nil, fmt.Errorf("cannot lock %s (another exporter running?): %w", name, err)
	}
	return f, nil // close releases the OS lock, including on process exit
}

func within(parent, path string) bool {
	rel, err := filepath.Rel(parent, path)
	return err == nil && (rel == "." || filepath.IsLocal(rel))
}

func (a *apiClient) deviceToken(ctx context.Context, dest string) (string, error) {
	if token, ok := os.LookupEnv("FERRY_DEVICE_TOKEN"); ok && token != "" {
		if !tokenRE.MatchString(token) {
			return "", errors.New("invalid FERRY_DEVICE_TOKEN")
		}
		return token, nil
	}
	base, err := os.UserConfigDir()
	if err != nil || !filepath.IsAbs(base) {
		return "", errors.New("private user config directory unavailable; supply FERRY_DEVICE_TOKEN")
	}
	if err := os.MkdirAll(base, 0700); err != nil {
		return "", err
	}
	base, err = realDir(base)
	if err != nil {
		return "", err
	}
	path := filepath.Join(base, "ferry-export")
	if within(dest, path) || within(path, dest) {
		return "", errors.New("credential directory overlaps destination; choose another folder or supply FERRY_DEVICE_TOKEN")
	}
	for p := base; ; p = filepath.Dir(p) {
		if _, err := os.Lstat(filepath.Join(p, ".git")); !errors.Is(err, os.ErrNotExist) {
			return "", errors.New("refusing token storage inside a source tree; supply FERRY_DEVICE_TOKEN")
		}
		if filepath.Dir(p) == p {
			break
		}
	}
	if err := os.Mkdir(path, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return "", err
	}
	s, err := os.Lstat(path)
	if err != nil || !s.IsDir() || runtime.GOOS != "windows" && s.Mode().Perm()&0077 != 0 {
		return "", errors.New("credential directory is not private; secure it or supply FERRY_DEVICE_TOKEN")
	}
	r, err := os.OpenRoot(path)
	if err != nil {
		return "", err
	}
	defer r.Close()
	l, err := lock(r, "join.lock")
	if err != nil {
		return "", err
	}
	defer l.Close()
	name := fmt.Sprintf("%x.token", sha256.Sum256([]byte(a.origin)))
	s, err = regular(r, name)
	if err != nil {
		return "", err
	}
	if s != nil {
		if runtime.GOOS != "windows" && s.Mode().Perm()&0077 != 0 {
			return "", errors.New("saved device token is not private")
		}
		sealed, err := small(r, name)
		if err != nil {
			return "", err
		}
		b, err := protectToken(sealed, false)
		if err != nil || !tokenRE.Match(b) {
			return "", errors.New("unreadable saved device token")
		}
		return string(b), nil
	}
	token, err := a.join(ctx, os.Getenv("FERRY_ACCESS_PASSWORD"))
	if err != nil {
		return "", err
	}
	b, err := protectToken([]byte(token), true)
	if err != nil {
		return "", err
	}
	return token, replace(r, name, "token.tmp", b)
}

const marker = ".ferry-export-v1"
const state = ".ferry-export-native/"

func openArchive(dest, id string) (*os.Root, error) {
	d, err := os.OpenRoot(dest)
	if err != nil {
		return nil, err
	}
	defer d.Close()
	r, err := markedDir(d, "Ferry-"+id, marker, id)
	if err != nil {
		return nil, err
	}
	// Another client may already own the marked archive. Don't treat an
	// unrelated subdirectory at our bookkeeping name as disposable scratch.
	s, err := markedDir(r, strings.TrimSuffix(state, "/"), "format", id)
	if err != nil {
		r.Close()
		return nil, err
	}
	s.Close()
	return r, nil
}

func markedDir(parent *os.Root, name, mark, id string) (*os.Root, error) {
	if err := directory(parent, name); err != nil {
		return nil, err
	}
	r, err := parent.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	if err := claim(r, mark, id); err != nil {
		r.Close()
		return nil, err
	}
	return r, nil
}

func claim(r *os.Root, mark, id string) error {
	want := "Ferry export v1\n" + id + "\n"
	b, err := small(r, mark)
	if err != nil {
		return err
	}
	if b != nil {
		if string(b) != want {
			return errors.New("wrong export marker; choose another destination")
		}
		return nil
	}
	d, err := r.Open(".")
	if err != nil {
		return err
	}
	defer d.Close()
	if _, err := d.ReadDir(1); err != io.EOF {
		return errors.New("will not claim a nonempty or unreadable folder without the export marker")
	}
	return put(r, mark, []byte(want))
}
