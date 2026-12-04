package ferry

import (
	"context"
	"log"
	"time"
)

// RunDeviceCleanup checks the persisted monthly schedule until shutdown.
func (s *Store) RunDeviceCleanup(ctx context.Context, logger *log.Logger) {
	if logger == nil {
		logger = log.Default()
	}
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		if removed, err := s.removeStaleDevices(ctx, time.Now()); err != nil && ctx.Err() == nil {
			logger.Printf("device cleanup failed: %v", err)
		} else if removed > 0 {
			logger.Printf("device cleanup: removed %d device(s) not seen for six months", removed)
		}
		timer.Reset(10 * time.Second)
	}
}
