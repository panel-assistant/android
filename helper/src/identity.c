// The shared app identity table, presence checks, and peer-uid caller resolution.
#include "identity.h"
#include <errno.h>
#include <sys/stat.h>
#include <string.h>

int helper_app_data_absent(void) {
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++) {
        const char *paths[] = { HELPER_APP_PACKAGES[i].data_dir, HELPER_APP_PACKAGES[i].user_dir };
        for (size_t j = 0; j < 2; j++) {
            struct stat st;
            if (lstat(paths[j], &st) == 0 || errno != ENOENT) return 0;
        }
    }
    return 1;
}

const helper_app_package HELPER_APP_PACKAGES[HELPER_APP_PACKAGE_COUNT] = {
    { HELPER_CALLER_SUCCESSOR, "io.panelassistant.android", APP_DATA, APP_USER_DATA },
};

const helper_app_package *helper_app_package_for(enum helper_caller caller) {
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++)
        if (HELPER_APP_PACKAGES[i].caller == caller) return &HELPER_APP_PACKAGES[i];
    return NULL;
}

int helper_known_package(const char *package) {
    if (!package || !*package) return 0;
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++)
        if (strcmp(package, HELPER_APP_PACKAGES[i].package) == 0) return 1;
    return 0;
}

enum helper_caller helper_resolve_caller(uid_t uid) {
    if (uid == 0) return HELPER_CALLER_ROOT;
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++) {
        struct stat st;
        if (stat(HELPER_APP_PACKAGES[i].data_dir, &st) != 0) continue;  // absent pre-install/after uninstall
        if (uid == st.st_uid) return HELPER_APP_PACKAGES[i].caller;
    }
    return HELPER_CALLER_NONE;
}
