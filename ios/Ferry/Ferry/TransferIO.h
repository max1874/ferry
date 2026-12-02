#ifndef FERRY_TRANSFER_IO_H
#define FERRY_TRANSFER_IO_H
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>
#include <unistd.h>
// Fixed signatures for Darwin's variadic open and file-type macros.
static inline int ferry_create_private_file(const char *path) {
    return open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
}
static inline int ferry_read_regular(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return -1;
    struct stat info;
    if (fstat(fd, &info) == 0 && S_ISREG(info.st_mode)) return fd;
    close(fd); errno = EINVAL; return -1;
}
#endif
