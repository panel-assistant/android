#ifndef HAPANELD_PROPS_H
#define HAPANELD_PROPS_H

#include <stddef.h>

/*
 * System properties through the platform property API, without a child process. A getprop or
 * setprop child per read or write cost the panel about ten process starts a minute from the ADB
 * recovery lease alone.
 *
 * props_get copies the value (empty when unset) and returns 0, or -1 when it does not fit `capacity`.
 * props_set returns 0 only when init's property service accepts the write.
 */
int props_get(const char *name, char *out, size_t capacity);
int props_set(const char *name, const char *value);

#endif
