// LD_PRELOAD shim that makes every stat and open cost a fixed time, to EMULATE the per-file cost of Android's FUSE shared
// storage in the speed tests (backend-tests/safety/CheckpointSpeedTest.kt). Defaults are the audit's measurements:
// SLOWFS_STAT_US=190 per directory entry, SLOWFS_OPEN_US=1260 per open(). It sleeps, so it costs no CPU and parallel readers overlap.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static long env_us(const char *n, long d) { const char *v = getenv(n); return v ? atol(v) : d; }

// With SLOWFS_PREFIX set, only paths under it are slow (like /storage/emulated/0 on a phone); everything else (libraries,
// the checkpoint store, temporary files) is fast, as it is on internal storage. Without it every path is slow.
static int slow(int dirfd, const char *p) {
  const char *pre = getenv("SLOWFS_PREFIX");
  if (!pre || !*pre) return 1;
  size_t n = strlen(pre);
  char buf[4096];
  if (p && p[0] == '/') return strncmp(p, pre, n) == 0;
  if (dirfd == AT_FDCWD) return getcwd(buf, sizeof buf) && strncmp(buf, pre, n) == 0;
  char link[64]; snprintf(link, sizeof link, "/proc/self/fd/%d", dirfd);
  ssize_t r = readlink(link, buf, sizeof buf - 1);
  if (r <= 0) return 0;
  buf[r] = 0;
  return strncmp(buf, pre, n) == 0;
}
static void nap(long us) { if (us <= 0) return; struct timespec t = { us / 1000000, (us % 1000000) * 1000 }; nanosleep(&t, 0); }
#define STAT_US env_us("SLOWFS_STAT_US", 190)
#define OPEN_US env_us("SLOWFS_OPEN_US", 1260)

#define WRAP_STAT(ret, name, decl, call, dirfd, path) \
  ret name decl { static ret (*real) decl; if (!real) real = dlsym(RTLD_NEXT, #name); if (slow(dirfd, path)) nap(STAT_US); return real call; }

WRAP_STAT(int, fstatat, (int d, const char *p, struct stat *b, int f), (d, p, b, f), d, p)
WRAP_STAT(int, fstatat64, (int d, const char *p, struct stat64 *b, int f), (d, p, b, f), d, p)
WRAP_STAT(int, lstat, (const char *p, struct stat *b), (p, b), AT_FDCWD, p)
WRAP_STAT(int, lstat64, (const char *p, struct stat64 *b), (p, b), AT_FDCWD, p)
WRAP_STAT(int, stat, (const char *p, struct stat *b), (p, b), AT_FDCWD, p)
WRAP_STAT(int, stat64, (const char *p, struct stat64 *b), (p, b), AT_FDCWD, p)
WRAP_STAT(int, statx, (int d, const char *p, int f, unsigned m, struct statx *b), (d, p, f, m, b), d, p)

#define WRAP_OPEN(name, atform) \
  int name(const char *p, int fl, ...) { static int (*real)(const char *, int, ...); if (!real) real = dlsym(RTLD_NEXT, #name); \
    mode_t m = 0; if (fl & (O_CREAT | O_TMPFILE)) { va_list a; va_start(a, fl); m = va_arg(a, mode_t); va_end(a); } if (slow(AT_FDCWD, p)) nap(OPEN_US); return real(p, fl, m); }
WRAP_OPEN(open, 0)
WRAP_OPEN(open64, 0)

#define WRAP_OPENAT(name) \
  int name(int d, const char *p, int fl, ...) { static int (*real)(int, const char *, int, ...); if (!real) real = dlsym(RTLD_NEXT, #name); \
    mode_t m = 0; if (fl & (O_CREAT | O_TMPFILE)) { va_list a; va_start(a, fl); m = va_arg(a, mode_t); va_end(a); } if (slow(d, p)) nap(OPEN_US); return real(d, p, fl, m); }
WRAP_OPENAT(openat)
WRAP_OPENAT(openat64)

// Fortified builds (_FORTIFY_SOURCE) call these two-argument variants.
#define WRAP_OPEN2(name) \
  int name(const char *p, int fl) { static int (*real)(const char *, int); if (!real) real = dlsym(RTLD_NEXT, #name); if (slow(AT_FDCWD, p)) nap(OPEN_US); return real(p, fl); }
#define WRAP_OPENAT2(name) \
  int name(int d, const char *p, int fl) { static int (*real)(int, const char *, int); if (!real) real = dlsym(RTLD_NEXT, #name); if (slow(d, p)) nap(OPEN_US); return real(d, p, fl); }
WRAP_OPEN2(__open_2)
WRAP_OPEN2(__open64_2)
WRAP_OPENAT2(__openat_2)
WRAP_OPENAT2(__openat64_2)
