//go:build darwin || freebsd || dragonfly

package ferry

import "golang.org/x/sys/unix"

func volumeCapacity(path string) (storageSpace, error) {
	var stat unix.Statfs_t
	if err := unix.Statfs(path, &stat); err != nil {
		return storageSpace{}, err
	}
	return capacityFromBlocks(uint64(stat.Bavail), uint64(stat.Blocks), uint64(stat.Bsize))
}
