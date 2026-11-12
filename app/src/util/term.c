#include "term.h"

#include <assert.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <unistd.h>

bool sc_term_get_size(unsigned *rows, unsigned *cols) {
  struct winsize ws;
  int r = ioctl(STDOUT_FILENO, TIOCGWINSZ, &ws);
  if (r == -1) {
    return false;
  }

  if (rows) {
    *rows = ws.ws_row;
  }

  if (cols) {
    *cols = ws.ws_col;
  }

  return true;
}

static inline bool sc_term_stdout_isatty(void) { return isatty(STDOUT_FILENO); }

static bool sc_term_stdout_supports_vt(void) { return isatty(STDOUT_FILENO); }

void sc_term_set_title(const char *title) {
  if (!sc_term_stdout_isatty()) {
    return;
  }

  // Emit an OSC 0 escape sequence recognized by most terminals
  printf("\033]0;%s\007", title);
  fflush(stdout);
}

void sc_term_save_title(void) {
  if (sc_term_stdout_supports_vt()) {
    printf("\033[22;2t");
  }
}

void sc_term_restore_title(void) {
  if (sc_term_stdout_supports_vt()) {
    printf("\033[23;2t");
    fflush(stdout);
  }
}
