#ifndef SC_FILE_H
#define SC_FILE_H

#include "common.h"

#include <stdbool.h>

#define SC_PATH_SEPARATOR '/'

/**
 * Indicate if an executable exists using $PATH
 */
bool
sc_file_executable_exists(const char *file);

/**
 * Return the absolute path of the executable (the scrcpy binary)
 *
 * The result must be freed by the caller using free(). It may return NULL on
 * error.
 */
char *
sc_file_get_executable_path(void);

/**
 * Return the absolute path of a file in the same directory as the executable
 *
 * The result must be freed by the caller using free(). It may return NULL on
 * error.
 */
char *
sc_file_get_local_path(const char *name);

/**
 * Return the concatenation of dir, the path separator and the filename.
 *
 * The result must be freed by the caller using free(). It may return NULL on
 * error.
 */
char *
sc_file_build_path(const char *dir, const char *filename);

/**
 * Indicate if the file exists and is not a directory
 */
bool
sc_file_is_regular(const char *path);

#endif
