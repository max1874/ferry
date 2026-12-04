package main

import (
	"bytes"
	"errors"
	"os"
	"syscall"
	"unsafe"
)

var lockFileEx = syscall.NewLazyDLL("kernel32.dll").NewProc("LockFileEx")

func tryLock(f *os.File) error {
	var ov syscall.Overlapped
	ok, _, err := lockFileEx.Call(f.Fd(), 3 /* exclusive, fail immediately */, 0, 1, 0, uintptr(unsafe.Pointer(&ov)))
	if ok == 0 {
		return err
	}
	return nil
}

// Unix permission bits do not protect secrets on Windows. Use current-user
// DPAPI (never machine-wide), with prompting explicitly disabled.
func protectToken(b []byte, seal bool) ([]byte, error) {
	type blob struct {
		size uint32
		data *byte
	}
	if len(b) == 0 {
		return nil, errors.New("empty credential")
	}
	in := blob{uint32(len(b)), &b[0]}
	var out blob
	name := "CryptUnprotectData"
	if seal {
		name = "CryptProtectData"
	}
	proc := syscall.NewLazyDLL("crypt32.dll").NewProc(name)
	ok, _, err := proc.Call(uintptr(unsafe.Pointer(&in)), 0, 0, 0, 0, 1, uintptr(unsafe.Pointer(&out)))
	if ok == 0 {
		return nil, err
	}
	defer syscall.LocalFree(syscall.Handle(unsafe.Pointer(out.data)))
	return bytes.Clone(unsafe.Slice(out.data, out.size)), nil
}
