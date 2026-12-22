/*
 * libegbox-qemu-exec.so (x86_64)
 * LD_PRELOAD shim inside EGBox proot container for x86_64 Doubao CLI.
 *
 * Problem: qemu-x86_64-static (ARM64 host binary) emulates x86_64 doubao, but when
 * doubao spawns child processes via exec-family calls or posix_spawn on an x86_64
 * ELF, proot's loader maps that x86_64 ELF directly onto the ARM64 CPU -> SIGILL
 * in 0.1s (service_unavailable: 共享服务启动期间退出（退出码：-1）).
 *
 * Fix: intercept exec-family and posix_spawn via PLT; if target resolves to an
 * x86_64 ELF, execute it through /usr/bin/qemu-x86_64-static (an ARM64 binary, so
 * host kernel runs it natively) and propagate LD_PRELOAD so grandchildren are
 * also covered. ARM64 binaries (python3, node, sh, ...) run natively untouched.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <limits.h>
#include <spawn.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

extern char **environ;

static const char *SHIM_SO_PATH = "/usr/local/lib/libegbox-qemu-exec.so";

typedef int (*posix_spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                              const posix_spawnattr_t *, char *const [], char *const []);

static posix_spawn_fn real_spawn(void) {
    static posix_spawn_fn fn = NULL;
    if (!fn) fn = (posix_spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
    return fn;
}

static posix_spawn_fn real_spawnp(void) {
    static posix_spawn_fn fn = NULL;
    if (!fn) fn = (posix_spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
    return fn;
}

static const char *qemu_bin(void) {
    const char *q = getenv("EG_QEMU_BIN");
    return (q && *q) ? q : "/usr/bin/qemu-x86_64-static";
}

static int is_x86_64_elf(const char *path) {
    if (!path || !*path) return 0;
    FILE *f = fopen(path, "rb");
    if (!f) return 0;
    unsigned char hdr[20];
    size_t n = fread(hdr, 1, sizeof(hdr), f);
    fclose(f);
    if (n != sizeof(hdr)) return 0;
    if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return 0;
    if (hdr[4] != 2 || hdr[5] != 1) return 0;
    unsigned int mach = (unsigned int)hdr[18] | ((unsigned int)hdr[19] << 8);
    return mach == EM_X86_64;
}

static const char *resolve_special(const char *path) {
    if (path && strcmp(path, "/proc/self/exe") == 0) {
        const char *t = getenv("EG_QEMU_TARGET_EXE");
        if (t && *t) return t;
    }
    return path;
}

static int resolve_in_path(const char *file, char *const envp[], char *out, size_t outsz) {
    if (!file || !*file) return 0;
    if (strchr(file, '/')) {
        if (strlen(file) >= outsz) return 0;
        strcpy(out, file);
        return is_x86_64_elf(out);
    }
    const char *pathenv = NULL;
    if (envp) {
        for (int i = 0; envp[i]; i++) {
            if (strncmp(envp[i], "PATH=", 5) == 0) { pathenv = envp[i] + 5; break; }
        }
    }
    if (!pathenv) pathenv = getenv("PATH");
    if (!pathenv) pathenv = "/usr/local/bin:/usr/bin:/bin";
    const char *p = pathenv;
    while (*p) {
        const char *colon = strchr(p, ':');
        size_t dlen = colon ? (size_t)(colon - p) : strlen(p);
        char cand[PATH_MAX];
        cand[0] = '\0';
        if (dlen == 0) {
            snprintf(cand, sizeof(cand), "./%s", file);
        } else if (dlen + strlen(file) + 2 < sizeof(cand)) {
            memcpy(cand, p, dlen);
            cand[dlen] = '/';
            strcpy(cand + dlen + 1, file);
        }
        if (cand[0] && is_x86_64_elf(cand)) {
            if (strlen(cand) < outsz) {
                strcpy(out, cand);
                return 1;
            }
        }
        if (!colon) break;
        p = colon + 1;
    }
    return 0;
}

typedef struct {
    char **argv;
    char **envp;
    char *preload_str; /* non-NULL only if we malloc'd a new LD_PRELOAD=... string */
} Wrapped;

static void build_wrapped(const char *target, char *const argv[], char *const envp[], Wrapped *w) {
    memset(w, 0, sizeof(*w));
    int argc = 0;
    if (argv) { while (argv[argc]) argc++; }
    w->argv = (char **)calloc((size_t)argc + 3, sizeof(char *));
    w->argv[0] = (char *)qemu_bin();
    w->argv[1] = (char *)target;
    for (int i = 1; i < argc; i++) w->argv[i + 1] = argv[i];
    w->argv[argc + 1] = NULL;

    if (!envp) envp = environ;
    int ec = 0, has_preload = 0;
    while (envp[ec]) ec++;

    w->envp = (char **)calloc((size_t)ec + 2, sizeof(char *));
    int j = 0;
    for (int i = 0; i < ec; i++) {
        if (strncmp(envp[i], "LD_PRELOAD=", 11) == 0) {
            has_preload = 1;
            const char *val = envp[i] + 11;
            if (strstr(val, SHIM_SO_PATH)) {
                w->envp[j++] = envp[i];
            } else {
                size_t need = 11 + strlen(SHIM_SO_PATH) + 1 + strlen(val) + 1;
                w->preload_str = (char *)malloc(need);
                snprintf(w->preload_str, need, "LD_PRELOAD=%s:%s", SHIM_SO_PATH, val);
                w->envp[j++] = w->preload_str;
            }
        } else {
            w->envp[j++] = envp[i];
        }
    }
    if (!has_preload) {
        size_t need = 11 + strlen(SHIM_SO_PATH) + 1;
        w->preload_str = (char *)malloc(need);
        snprintf(w->preload_str, need, "LD_PRELOAD=%s", SHIM_SO_PATH);
        w->envp[j++] = w->preload_str;
    }
    w->envp[j] = NULL;
}

static void free_wrapped(Wrapped *w) {
    free(w->preload_str);
    free(w->argv);
    free(w->envp);
    memset(w, 0, sizeof(*w));
}

int execve(const char *pathname, char *const argv[], char *const envp[]) {
    const char *rp = resolve_special(pathname);
    char resolved[PATH_MAX];
    const char *target = NULL;
    if (rp && is_x86_64_elf(rp)) {
        target = rp;
    } else if (rp && resolve_in_path(rp, envp, resolved, sizeof(resolved))) {
        target = resolved;
    }
    if (!target) {
        return (int)syscall(SYS_execve, pathname, argv, envp);
    }
    Wrapped w;
    build_wrapped(target, argv, envp, &w);
    long rc = syscall(SYS_execve, qemu_bin(), w.argv, w.envp);
    int saved = errno;
    free_wrapped(&w);
    errno = saved;
    return (int)rc;
}

int execv(const char *pathname, char *const argv[]) {
    return execve(pathname, argv, environ);
}

int execvp(const char *file, char *const argv[]) {
    char resolved[PATH_MAX];
    if (resolve_in_path(file, environ, resolved, sizeof(resolved))) {
        return execve(resolved, argv, environ);
    }
    static int (*real_execvp)(const char *, char *const []) = NULL;
    if (!real_execvp) real_execvp = (int (*)(const char *, char *const []))dlsym(RTLD_NEXT, "execvp");
    return real_execvp(file, argv);
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    char resolved[PATH_MAX];
    if (resolve_in_path(file, envp, resolved, sizeof(resolved))) {
        return execve(resolved, argv, envp);
    }
    static int (*real_execvpe)(const char *, char *const [], char *const []) = NULL;
    if (!real_execvpe) real_execvpe = (int (*)(const char *, char *const [], char *const []))dlsym(RTLD_NEXT, "execvpe");
    if (real_execvpe) return real_execvpe(file, argv, envp);
    return execve(file, argv, envp);
}

int posix_spawn(pid_t *pid, const char *path,
                const posix_spawn_file_actions_t *file_actions,
                const posix_spawnattr_t *attrp,
                char *const argv[], char *const envp[]) {
    const char *rp = resolve_special(path);
    if (rp && is_x86_64_elf(rp)) {
        Wrapped w;
        build_wrapped(rp, argv, envp, &w);
        int rc = real_spawn()(pid, qemu_bin(), file_actions, attrp, w.argv, w.envp);
        free_wrapped(&w);
        return rc;
    }
    return real_spawn()(pid, path, file_actions, attrp, argv, envp);
}

int posix_spawnp(pid_t *pid, const char *file,
                 const posix_spawn_file_actions_t *file_actions,
                 const posix_spawnattr_t *attrp,
                 char *const argv[], char *const envp[]) {
    char resolved[PATH_MAX];
    if (resolve_in_path(file, envp, resolved, sizeof(resolved))) {
        Wrapped w;
        build_wrapped(resolved, argv, envp, &w);
        int rc = real_spawn()(pid, qemu_bin(), file_actions, attrp, w.argv, w.envp);
        free_wrapped(&w);
        return rc;
    }
    return real_spawnp()(pid, file, file_actions, attrp, argv, envp);
}
