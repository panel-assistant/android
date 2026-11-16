#ifndef HAPANELD_PROPS_H
#define HAPANELD_PROPS_H

#include <stddef.h>

/*
 * System property reads from the property area, without a getprop child. The read is a memory
 * read; it waits on init only while init is writing that same property (Android 8.x). Writes are
 * not here: they go through init and must stay killable.
 *
 * props_get copies the value (empty when unset) and returns 0, or -1 when it does not fit `capacity`.
 */
int props_get(const char *name, char *out, size_t capacity);

#endif
