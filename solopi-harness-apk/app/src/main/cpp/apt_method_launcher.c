#include <dirent.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define MAX_KEYRINGS 64

static const char LINKER[] = "/system/bin/linker64";

static int is_allowed_method(const char *method) {
    static const char *const allowed[] = {
        "apt-key", "copy", "dpkg", "dpkg-deb", "dpkg-split", "file", "gpgv",
        "http", "https", "rm", "rsh", "ssh", "store", "tar"
    };
    size_t i;

    for (i = 0; i < sizeof(allowed) / sizeof(allowed[0]); ++i) {
        if (strcmp(method, allowed[i]) == 0) {
            return 1;
        }
    }
    return 0;
}

static int has_suffix(const char *value, const char *suffix) {
    size_t value_length = strlen(value);
    size_t suffix_length = strlen(suffix);

    return value_length >= suffix_length &&
        strcmp(value + value_length - suffix_length, suffix) == 0;
}

static int add_keyring(
    char (*keyrings)[PATH_MAX],
    int *keyring_count,
    const char *path
) {
    struct stat info;

    if (*keyring_count >= MAX_KEYRINGS || stat(path, &info) != 0 || !S_ISREG(info.st_mode) ||
        info.st_size <= 0) {
        return 0;
    }
    if (snprintf(keyrings[*keyring_count], PATH_MAX, "%s", path) >= PATH_MAX) {
        return 0;
    }
    ++(*keyring_count);
    return 1;
}

static int launch_apt_key_verify(const char *prefix, int argc, char **argv) {
    const char *status_fd = NULL;
    const char *signature = NULL;
    const char *data = NULL;
    char expected_tmp_prefix[PATH_MAX];
    char trusted_keyring[PATH_MAX];
    char trusted_dir[PATH_MAX];
    char gpgv[PATH_MAX];
    char (*keyrings)[PATH_MAX];
    char **linker_argv;
    DIR *directory;
    struct dirent *entry;
    int keyring_count = 0;
    int argument_count;
    int output_index = 0;
    int i;

    for (i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--quiet") == 0 || strcmp(argv[i], "--readonly") == 0 ||
            strcmp(argv[i], "verify") == 0) {
            continue;
        }
        if (strcmp(argv[i], "--status-fd") == 0 && i + 1 < argc) {
            status_fd = argv[++i];
            continue;
        }
        if (argv[i][0] == '-') {
            fprintf(stderr, "SoloPi-AI apt launcher: unsupported apt-key option %s\n", argv[i]);
            return 126;
        }
        if (signature == NULL) {
            signature = argv[i];
        } else if (data == NULL) {
            data = argv[i];
        } else {
            fputs("SoloPi-AI apt launcher: too many apt-key paths\n", stderr);
            return 126;
        }
    }

    if (status_fd == NULL || *status_fd == '\0' || signature == NULL || data == NULL ||
        strspn(status_fd, "0123456789") != strlen(status_fd)) {
        fputs("SoloPi-AI apt launcher: invalid apt-key verify arguments\n", stderr);
        return 126;
    }

    if (snprintf(expected_tmp_prefix, sizeof(expected_tmp_prefix), "%s/tmp/apt.", prefix) >=
        (int) sizeof(expected_tmp_prefix) ||
        strncmp(signature, expected_tmp_prefix, strlen(expected_tmp_prefix)) != 0 ||
        strncmp(data, expected_tmp_prefix, strlen(expected_tmp_prefix)) != 0) {
        fputs("SoloPi-AI apt launcher: apt-key paths must be apt temporary files\n", stderr);
        return 126;
    }

    keyrings = calloc(MAX_KEYRINGS, sizeof(*keyrings));
    if (keyrings == NULL) {
        fprintf(stderr, "SoloPi-AI apt launcher: keyring allocation failed: %s\n", strerror(errno));
        return 126;
    }

    snprintf(trusted_keyring, sizeof(trusted_keyring), "%s/etc/apt/trusted.gpg", prefix);
    add_keyring(keyrings, &keyring_count, trusted_keyring);
    snprintf(trusted_dir, sizeof(trusted_dir), "%s/etc/apt/trusted.gpg.d", prefix);
    directory = opendir(trusted_dir);
    if (directory != NULL) {
        while ((entry = readdir(directory)) != NULL && keyring_count < MAX_KEYRINGS) {
            char path[PATH_MAX];

            if (!has_suffix(entry->d_name, ".gpg")) {
                continue;
            }
            if (snprintf(path, sizeof(path), "%s/%s", trusted_dir, entry->d_name) <
                (int) sizeof(path)) {
                add_keyring(keyrings, &keyring_count, path);
            }
        }
        closedir(directory);
    }
    if (keyring_count == 0) {
        free(keyrings);
        fputs("SoloPi-AI apt launcher: no trusted keyrings found\n", stderr);
        return 126;
    }

    snprintf(gpgv, sizeof(gpgv), "%s/bin/gpgv", prefix);
    argument_count = 7 + (keyring_count * 2);
    linker_argv = calloc((size_t) argument_count + 1U, sizeof(char *));
    if (linker_argv == NULL) {
        free(keyrings);
        fprintf(stderr, "SoloPi-AI apt launcher: argv allocation failed: %s\n", strerror(errno));
        return 126;
    }

    linker_argv[output_index++] = (char *) LINKER;
    linker_argv[output_index++] = gpgv;
    linker_argv[output_index++] = "--status-fd";
    linker_argv[output_index++] = (char *) status_fd;
    linker_argv[output_index++] = "--ignore-time-conflict";
    for (i = 0; i < keyring_count; ++i) {
        linker_argv[output_index++] = "--keyring";
        linker_argv[output_index++] = keyrings[i];
    }
    linker_argv[output_index++] = (char *) signature;
    linker_argv[output_index++] = (char *) data;

    execv(LINKER, linker_argv);
    fprintf(stderr, "SoloPi-AI apt launcher: gpgv exec failed: %s\n", strerror(errno));
    free(linker_argv);
    free(keyrings);
    return 127;
}

int main(int argc, char **argv) {
    const char *prefix = getenv("PREFIX");
    const char *method;
    char target[PATH_MAX];
    char **linker_argv;
    int written;
    int i;

    if (argc < 1 || argv == NULL || argv[0] == NULL || prefix == NULL) {
        fputs("SoloPi-AI apt launcher: missing argv[0] or PREFIX\n", stderr);
        return 126;
    }

    method = strrchr(argv[0], '/');
    method = method == NULL ? argv[0] : method + 1;
    if (!is_allowed_method(method)) {
        fprintf(stderr, "SoloPi-AI apt launcher: unsupported method %s\n", method);
        return 126;
    }
    if (strcmp(method, "apt-key") == 0) {
        return launch_apt_key_verify(prefix, argc, argv);
    }

    written = snprintf(
        target,
        sizeof(target),
        strncmp(method, "dpkg", 4) == 0 || strcmp(method, "rm") == 0 ||
            strcmp(method, "tar") == 0
            ? "%s/bin/%s"
            : "%s/lib/apt/methods/%s",
        prefix,
        method
    );
    if (written < 0 || (size_t) written >= sizeof(target)) {
        fputs("SoloPi-AI apt launcher: method path is too long\n", stderr);
        return 126;
    }

    linker_argv = calloc((size_t) argc + 2U, sizeof(char *));
    if (linker_argv == NULL) {
        fprintf(stderr, "SoloPi-AI apt launcher: calloc failed: %s\n", strerror(errno));
        return 126;
    }

    linker_argv[0] = (char *) LINKER;
    linker_argv[1] = target;
    for (i = 1; i < argc; ++i) {
        linker_argv[i + 1] = argv[i];
    }

    execv(LINKER, linker_argv);
    fprintf(stderr, "SoloPi-AI apt launcher: execv failed: %s\n", strerror(errno));
    free(linker_argv);
    return 127;
}
