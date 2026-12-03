package ferry

import (
	"errors"
	"math"
	"net/http"
)

// Available means writable by the server account, not all unused blocks.
// Only expose the capacity of the attachment volume, never its name or path.
type storageSpace struct {
	AvailableBytes int64 `json:"available_bytes"`
	TotalBytes     int64 `json:"total_bytes"`
}

var errUnknownCapacity = errors.New("storage capacity unavailable")

func capacityFromBlocks(available, total, unit uint64) (storageSpace, error) {
	if unit == 0 || total == 0 || available > total || total > math.MaxInt64/unit {
		return storageSpace{}, errUnknownCapacity
	}
	return storageSpace{AvailableBytes: int64(available * unit), TotalBytes: int64(total * unit)}, nil
}

func (s *server) serverStorage(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	space, err := volumeCapacity(s.store.blobsDir)
	if err != nil {
		s.logger.Printf("read storage capacity: %v", err)
		writeError(w, http.StatusServiceUnavailable, "storage_unavailable", "Server storage information is unavailable.")
		return
	}
	writeJSON(w, http.StatusOK, space)
}
