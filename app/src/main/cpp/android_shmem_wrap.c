/*
 * Wrapper around libandroid-shmem's shmem.c (third_party/libandroid-shmem).
 *
 * shmem.c uses the compile-time _PATH_TMP for exactly one thing: the
 * "ashv_key_<key>" symlink that maps a SysV shm key to a shmid in shmget().
 * Hardcoding one applicationId's cache dir there breaks the .gguf clone
 * (com.jarves.mh.gguf): that directory belongs to another app, symlink()
 * fails, and shmget()'s retry loop spins forever.
 *
 * Instead of patching the submodule, this wrapper interposes the three
 * libc calls shmem.c makes on that path (symlink/readlink/unlink -- they
 * are used for nothing else in shmem.c) and rewrites ashv_key_* paths to
 * a directory resolved at runtime:
 *
 *   1. $PROOT_TMP_DIR -- set by RuntimeInstaller to <cacheDir>/proot-tmp,
 *      a host path that is automatically correct for every applicationId.
 *   2. $TMPDIR -- only if it is an absolute, writable host directory
 *      (guest TMPDIR values like /workspace/... do not exist on the host
 *      and are skipped by the writability check).
 *   3. The legacy _PATH_TMP directory, if writable (online variant).
 *   4. The current working directory (proot is started with cwd=filesDir).
 *
 * The first writable candidate wins, so symlink() can always succeed
 * somewhere and shmget() cannot spin. All other paths pass through
 * untouched.
 */

#define _DEFAULT_SOURCE 1
#define _POSIX_C_SOURCE 200809L

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

int mh_shmem_symlink(const char *target, const char *path);
ssize_t mh_shmem_readlink(const char *path, char *buf, size_t buf_size);
int mh_shmem_unlink(const char *path);

#define symlink mh_shmem_symlink
#define readlink mh_shmem_readlink
#define unlink mh_shmem_unlink
#include "shmem.c"
#undef symlink
#undef readlink
#undef unlink

static int mh_dir_writable(const char *dir)
{
    return dir != NULL && dir[0] == '/' && access(dir, W_OK | X_OK) == 0;
}

/* If `path` is an ashv_key_* registry path, write the runtime-resolved
 * equivalent into `out` and return 1. Otherwise return 0. */
static int mh_rewrite_ashv_path(const char *path, char *out, size_t out_size)
{
    const char *base = strrchr(path, '/');
    base = base != NULL ? base + 1 : path;
    if (strncmp(base, "ashv_key_", 9) != 0) {
        return 0;
    }

    const char *candidates[3];
    candidates[0] = getenv("PROOT_TMP_DIR");
    candidates[1] = getenv("TMPDIR");
    candidates[2] = _PATH_TMP;

    char cwd[PATH_MAX];
    const char *dir = NULL;
    for (int i = 0; i < 3; i++) {
        if (candidates[i] != NULL && candidates[i][0] == '/') {
            /* Best effort: the dir may not have been created yet. */
            mkdir(candidates[i], 0700);
        }
        if (mh_dir_writable(candidates[i])) {
            dir = candidates[i];
            break;
        }
    }
    if (dir == NULL) {
        dir = getcwd(cwd, sizeof(cwd)) != NULL ? cwd : ".";
    }

    size_t dir_len = strlen(dir);
    while (dir_len > 1 && dir[dir_len - 1] == '/') {
        dir_len--;
    }
    if (snprintf(out, out_size, "%.*s/%s", (int)dir_len, dir, base) >=
        (int)out_size) {
        return 0;
    }
    return 1;
}

int mh_shmem_symlink(const char *target, const char *path)
{
    char rewritten[PATH_MAX];
    if (mh_rewrite_ashv_path(path, rewritten, sizeof(rewritten))) {
        return symlink(target, rewritten);
    }
    return symlink(target, path);
}

ssize_t mh_shmem_readlink(const char *path, char *buf, size_t buf_size)
{
    char rewritten[PATH_MAX];
    if (mh_rewrite_ashv_path(path, rewritten, sizeof(rewritten))) {
        return readlink(rewritten, buf, buf_size);
    }
    return readlink(path, buf, buf_size);
}

int mh_shmem_unlink(const char *path)
{
    char rewritten[PATH_MAX];
    if (mh_rewrite_ashv_path(path, rewritten, sizeof(rewritten))) {
        return unlink(rewritten);
    }
    return unlink(path);
}
