package ferry

import "golang.org/x/sys/windows"

func volumeCapacity(path string) (storageSpace, error) {
	name, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return storageSpace{}, err
	}
	var available, total uint64
	if err := windows.GetDiskFreeSpaceEx(name, &available, &total, nil); err != nil {
		return storageSpace{}, err
	}
	return capacityFromBlocks(available, total, 1)
}
