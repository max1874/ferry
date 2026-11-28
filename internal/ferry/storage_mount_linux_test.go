package ferry

import (
	"net/http"
	"os"
	"testing"

	"golang.org/x/sys/unix"
)

func TestServerStorageFollowsSeparateAttachmentFilesystem(t *testing.T) {
	// /dev/shm gives Linux CI a second filesystem without creating a mount,
	// touching its contents, or requiring Docker or elevated privileges.
	const volume = "/dev/shm"
	h, store := newRawTestApp(t, false)
	var expected, original unix.Statfs_t
	if err := unix.Statfs(volume, &expected); err != nil {
		t.Skipf("no second filesystem: %v", err)
	}
	if err := unix.Statfs(store.blobsDir, &original); err != nil {
		t.Fatal(err)
	}
	want := int64(expected.Blocks) * int64(expected.Frsize)
	if want == 0 || want == int64(original.Blocks)*int64(original.Frsize) {
		t.Skip("need two filesystems with distinguishable capacities")
	}
	owner := joinEditDevice(t, h, "Second volume")
	// Replace only the empty test blob directory, not the database or process working directory.
	if err := os.Remove(store.blobsDir); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(volume, store.blobsDir); err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/server/storage", "", owner.Token)
	if r.Code != http.StatusOK {
		t.Fatalf("status = %d", r.Code)
	}
	var got storageSpace
	decodeResponse(t, r, &got)
	if got.TotalBytes != want {
		t.Fatalf("capacity = %d, want %d from the attachment filesystem", got.TotalBytes, want)
	}
}
