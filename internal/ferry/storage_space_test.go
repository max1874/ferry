package ferry

import (
	"math"
	"net/http"
	"os"
	"runtime"
	"strings"
	"testing"
)

func TestStorageCapacityCounts(t *testing.T) {
	for _, tc := range []struct {
		avail, total, unit uint64
		want               storageSpace
		valid              bool
	}{
		{1, 4, 4096, storageSpace{4096, 16384}, true},
		{0, 4, 4096, storageSpace{0, 16384}, true}, // No writable space is not a probe failure.
		{4, 4, 4096, storageSpace{16384, 16384}, true},
		{1, 2, 0, storageSpace{}, false}, {0, 0, 4096, storageSpace{}, false},
		{5, 4, 4096, storageSpace{}, false}, {1, math.MaxInt64/4096 + 1, 4096, storageSpace{}, false},
	} {
		got, err := capacityFromBlocks(tc.avail, tc.total, tc.unit)
		if (err == nil) != tc.valid || got != tc.want {
			t.Errorf("capacityFromBlocks(%d, %d, %d) = %v, %v", tc.avail, tc.total, tc.unit, got, err)
		}
	}
}

func TestStorageStatusUsesAttachmentVolumeAndDeviceAuth(t *testing.T) {
	const path = "/api/v1/server/storage"
	h, store := newRawTestApp(t, false)
	owner := joinEditDevice(t, h, "Status client")
	if r := authenticatedRequest(t, h, http.MethodGet, path, "", ""); r.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous status = %d", r.Code)
	}
	for _, scope := range []string{"read", "read_write"} {
		r := authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, `{"name":"status test","scope":"`+scope+`"}`, owner.Token)
		if r.Code != http.StatusCreated {
			t.Fatalf("create %s credential: %d", scope, r.Code)
		}
		var integration issuedIntegration
		decodeResponse(t, r, &integration)
		if r := authenticatedRequest(t, h, http.MethodGet, path, "", integration.Token); r.Code != http.StatusForbidden {
			t.Fatalf("%s status = %d", scope, r.Code)
		}
	}
	get := func() (int, string) {
		r := authenticatedRequest(t, h, http.MethodGet, path, "", owner.Token)
		if r.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("storage reply must not be cached")
		}
		if r.Code == http.StatusOK {
			assertJSONKeys(t, r.Body.Bytes(), "volume", []string{"available_bytes", "total_bytes"})
			var space storageSpace
			decodeResponse(t, r, &space)
			if space.TotalBytes <= 0 || space.AvailableBytes < 0 || space.AvailableBytes > space.TotalBytes {
				t.Fatalf("impossible reading: %+v", space)
			}
		}
		return r.Code, r.Body.String()
	}
	switch runtime.GOOS {
	case "linux", "android", "darwin", "ios", "freebsd", "dragonfly", "windows":
		if code, body := get(); code != http.StatusOK {
			t.Fatalf("live volume: %d %s", code, body)
		}
	}
	// If only the blob mount disappears, never fall back to the DB/working directory.
	if err := os.Rename(store.blobsDir, store.blobsDir+".aside"); err != nil {
		t.Fatal(err)
	}
	if code, body := get(); code != http.StatusServiceUnavailable || !strings.Contains(body, "storage_unavailable") || strings.Contains(body, store.blobsDir) {
		t.Fatalf("missing volume: %d %s", code, body)
	}
}
