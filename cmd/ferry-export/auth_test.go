package main

import (
	"encoding/json"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
)

func isolatedConfig(t *testing.T) string {
	t.Helper()
	// go-env.sh places TMPDIR under the source tree, which must never be a
	// credential store. Exercise real persistence, but outside that tree.
	if runtime.GOOS != "windows" {
		t.Setenv("TMPDIR", "/tmp")
		t.Setenv("GOTMPDIR", "")
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("AppData", home)
	t.Setenv("XDG_CONFIG_HOME", home)
	t.Setenv("FERRY_DEVICE_TOKEN", "")
	t.Setenv("FERRY_ACCESS_PASSWORD", "")
	base, err := os.UserConfigDir()
	if err != nil {
		t.Fatal(err)
	}
	return filepath.Join(base, "ferry-export")
}

func TestPasswordJoinAndPrivateTokenReuse(t *testing.T) {
	config := isolatedConfig(t)
	const password = "fixture-password-never-write"
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/access/join":
			attempts.Add(1)
			var data map[string]string
			if r.Method != "POST" || r.URL.RawQuery != "" || r.Header.Get("Authorization") != "" || json.NewDecoder(r.Body).Decode(&data) != nil || len(data) != 2 || data["device_name"] != "Ferry Export" {
				t.Error("invalid join request")
				return
			}
			if data["password"] != password {
				http.Error(w, password, 401)
				return
			}
			w.WriteHeader(201)
			json.NewEncoder(w).Encode(object{"token": mockToken})
		case "/api/v1/export":
			if r.Header.Get("Authorization") != "Bearer "+mockToken {
				http.Error(w, "", 401)
				return
			}
			json.NewEncoder(w).Encode(manifest("r", 0, false))
		default:
			t.Error("unexpected request")
		}
	}))
	defer srv.Close()
	dest := t.TempDir()
	var log strings.Builder
	click := func() error { return run(t.Context(), srv.URL, dest, &log) }
	if err := click(); err == nil || !strings.Contains(err.Error(), "FERRY_ACCESS_PASSWORD") || strings.Contains(err.Error(), password) {
		t.Fatalf("unsafe or missing password-required error: %v", err)
	}
	t.Setenv("FERRY_ACCESS_PASSWORD", password)
	if err := click(); err != nil {
		t.Fatal(err)
	}
	t.Setenv("FERRY_ACCESS_PASSWORD", "")
	if err := click(); err != nil {
		t.Fatal(err)
	}
	if attempts.Load() != 2 {
		t.Fatal("did not reuse persisted credential")
	}
	tokens, err := filepath.Glob(filepath.Join(config, "*.token"))
	if err != nil || len(tokens) != 1 {
		t.Fatal("expected one private device token")
	}
	if runtime.GOOS != "windows" {
		for _, p := range []string{config, tokens[0]} {
			s, err := os.Stat(p)
			if err != nil || s.Mode().Perm()&0077 != 0 {
				t.Fatal("credential store not owner-only")
			}
		}
	}
	for _, dir := range []string{dest, config} {
		err := filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
			if err != nil || d.IsDir() {
				return err
			}
			b, err := os.ReadFile(path)
			if strings.Contains(string(b), password) || ((path != tokens[0] || runtime.GOOS == "windows") && strings.Contains(string(b), mockToken)) {
				t.Fatal("credential persisted outside intended token store")
			}
			return err
		})
		if err != nil {
			t.Fatal(err)
		}
	}
	if strings.Contains(log.String(), password) || strings.Contains(log.String(), mockToken) {
		t.Fatal("credential in progress")
	}
	// Credentials are per origin. A second server must never receive the
	// first one's bearer, even on the same host at a different port.
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/access/join" || r.Header.Get("Authorization") != "" {
			t.Error("token escaped its origin")
		}
		w.WriteHeader(401)
	}))
	defer other.Close()
	if err := run(t.Context(), other.URL, dest, io.Discard); err == nil {
		t.Fatal("unexpected join")
	}
}

func TestPrivateOriginAndRedirectBoundary(t *testing.T) {
	for _, s := range []string{"http://8.8.8.8", "http://0.0.0.0", "http://[::]", "ftp://localhost", "http://a:b@localhost", "https://localhost/path", "http://localhost?", "http://localhost/#", "http://localhost:99999", "http://localhost:"} {
		if _, err := newAPI(s); err == nil {
			t.Errorf("accepted origin %s", s)
		}
	}
	for raw, want := range map[string]string{"http://LOCALHOST:80/": "http://localhost", "https://Ferry.Example:443": "https://ferry.example", "http://[fd00::1]:123": "http://[fd00::1]:123"} {
		a, err := newAPI(raw)
		if err != nil || a.origin != want {
			t.Errorf("invalid normalization for %s", raw)
		}
	}
	config := isolatedConfig(t)
	dest := t.TempDir()
	external := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { t.Error("redirect followed") }))
	defer external.Close()
	local := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, external.URL, http.StatusTemporaryRedirect)
	}))
	defer local.Close()
	for _, token := range []string{mockToken, ""} {
		t.Setenv("FERRY_DEVICE_TOKEN", token)
		t.Setenv("FERRY_ACCESS_PASSWORD", "do-not-forward")
		if err := run(t.Context(), local.URL, dest, io.Discard); err == nil {
			t.Fatal("redirect accepted")
		}
		if token != "" {
			if _, err := os.Stat(config); !os.IsNotExist(err) {
				t.Fatal("env token touched credential store")
			}
		}
	}
	if err := run(t.Context(), local.URL, filepath.Dir(config), io.Discard); err == nil || !strings.Contains(err.Error(), "overlaps") {
		t.Fatal("allowed config inside export destination")
	}
}
