//go:build !windows

package ferry

import "os"

const recallDirOpenFlags = os.O_RDONLY
