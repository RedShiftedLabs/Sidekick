#include "env.h"

#include <stdlib.h>
#include <string.h>

char *sc_get_env(const char *varname) {
  const char *value = getenv(varname);
  if (!value) {
    return NULL;
  }

  return strdup(value);
}
