package ferry

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
)

// Qualify an explicit send identifier by the authenticated device. Clients
// can group using the returned key without learning the sender's device ID.
func canonicalBatchID(deviceID, clientBatch string) (string, error) {
	if clientBatch == "" {
		return "", nil
	}
	if !validID(clientBatch) {
		return "", fmt.Errorf("%w: invalid file batch id", ErrInvalid)
	}
	digest := sha256.Sum256([]byte("ferry/file-batch/v1/" + deviceID + "/" + clientBatch))
	return hex.EncodeToString(digest[:16]), nil
}
