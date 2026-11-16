#include "props.h"

#include <errno.h>
#include <string.h>

#ifdef __ANDROID__
#include <sys/system_properties.h>

int props_get(const char *name, char *out, size_t capacity) {
    char value[PROP_VALUE_MAX] = "";
    if (!name || !*name || !out || !capacity) return -1;
    int length = __system_property_get(name, value);
    if (length < 0 || (size_t)length >= capacity) return -1;
    memcpy(out, value, (size_t)length + 1);
    return 0;
}

int props_set(const char *name, const char *value) {
    if (!name || !*name || !value) return -1;
    return __system_property_set(name, value) == 0 ? 0 : -1;
}
#else
/* Host builds have no property area or property service. Tests that need them provide their own. */
int props_get(const char *name, char *out, size_t capacity) {
    (void)name; (void)out; (void)capacity;
    errno = ENOSYS;
    return -1;
}

int props_set(const char *name, const char *value) {
    (void)name; (void)value;
    errno = ENOSYS;
    return -1;
}
#endif
