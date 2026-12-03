package ferry

import "golang.org/x/sys/unix"

func volumeCapacity(path string) (storageSpace, error) {
	var stat unix.Statfs_t
	if err := unix.Statfs(path, &stat); err != nil {
		return storageSpace{}, err
	}
	// Linux statvfs reports block counts in fragment-size units.
	unit := stat.Frsize
	if unit == 0 {
		unit = stat.Bsize
	}
	return capacityFromBlocks(uint64(stat.Bavail), uint64(stat.Blocks), uint64(unit))
}
