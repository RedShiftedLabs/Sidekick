#include "tick.h"

#include <assert.h>
#include <stdlib.h>
#include <time.h>

sc_tick sc_tick_now(void) {
  // Maximum sc_tick precision (microsecond)
  struct timespec ts;
  int ret = clock_gettime(CLOCK_MONOTONIC, &ts);
  if (ret) {
    abort();
  }

  return SC_TICK_FROM_SEC(ts.tv_sec) + SC_TICK_FROM_NS(ts.tv_nsec);
}
