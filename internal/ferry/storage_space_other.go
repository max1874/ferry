//go:build !linux && !darwin && !freebsd && !dragonfly && !windows

package ferry

func volumeCapacity(string) (storageSpace, error) { return storageSpace{}, errUnknownCapacity }
