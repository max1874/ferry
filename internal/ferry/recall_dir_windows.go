package ferry

import (
	"os"
	"syscall"
)

// File.Sync calls FlushFileBuffers, which needs GENERIC_WRITE. Go's normal
// writable open omits FILE_FLAG_BACKUP_SEMANTICS and can't open directories.
const recallDirOpenFlags = os.O_WRONLY | syscall.FILE_FLAG_BACKUP_SEMANTICS
