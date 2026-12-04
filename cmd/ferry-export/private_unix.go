//go:build linux || darwin || freebsd || netbsd || openbsd || dragonfly

package main

import (
	"os"
	"syscall"
)

func tryLock(f *os.File) error { return syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) }

// The enclosing directory and credential file are owner-only.
func protectToken(b []byte, _ bool) ([]byte, error) { return b, nil }
