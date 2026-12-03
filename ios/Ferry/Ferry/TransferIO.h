#ifndef FERRY_TRANSFER_IO_H
#define FERRY_TRANSFER_IO_H

#include <stdbool.h>
#include <fcntl.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/param.h>
#include <sys/stat.h>
#include <unistd.h>

// Keep Darwin variadic functions and type-checking macros in C. All Swift
// call sites use fixed signatures; no variadic shim or private Apple API.
static inline int ferry_open_directory(const char *path) {
    return open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
}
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
static inline int ferry_open_child(int parent, const char *name, bool directory, bool create) {
    int flags = O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK | (directory ? O_DIRECTORY : 0);
    return create ? openat(parent, name, flags | O_CREAT | O_EXCL | O_RDWR, 0600)
                  : openat(parent, name, flags | O_RDONLY);
}
static inline bool ferry_expected_type(const struct stat *st, bool directory) {
    return directory ? S_ISDIR(st->st_mode) : S_ISREG(st->st_mode) && st->st_nlink == 1;
}
static inline bool ferry_exact_name(int fd, const char *name) {
    char path[MAXPATHLEN];
    if (fcntl(fd, F_GETPATH, path) < 0) return false;
    const char *slash = strrchr(path, '/');
    return slash && strcmp(slash + 1, name) == 0;
}
static inline int ferry_publish_at(int directory, const char *from, const char *to, bool swap) {
    return renameatx_np(directory, from, directory, to, swap ? RENAME_SWAP : RENAME_EXCL);
}
#endif
