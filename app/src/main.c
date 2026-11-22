#include "common.h"

#include <SDL3/SDL.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>

#include "cli.h"
#include "events.h"
#include "options.h"
#include "scrcpy.h"
#ifdef HAVE_USB
#include "usb/scrcpy_otg.h"
#endif
#include "util/log.h"
#include "util/net.h"
#include "util/term.h"
#include "version.h"

static int main_scrcpy(int argc, char *argv[]) {
#ifdef __APPLE__
  const char *old_path = getenv("PATH");
  const char *home = getenv("HOME");
  char new_path[1024];
  if (home) {
    snprintf(new_path, sizeof(new_path), "%s:/opt/homebrew/bin:/usr/local/bin:%s/Library/Android/sdk/platform-tools",
             old_path ? old_path : "/usr/bin:/bin", home);
  } else {
    snprintf(new_path, sizeof(new_path), "%s:/opt/homebrew/bin:/usr/local/bin",
             old_path ? old_path : "/usr/bin:/bin");
  }
  setenv("PATH", new_path, 1);
#endif

  printf("scrcpy " SCRCPY_VERSION " <https://github.com/Genymobile/scrcpy>\n");

  struct scrcpy_cli_args args = {
      .opts = scrcpy_options_default,
      .help = false,
      .version = false,
      .pause_on_exit = SC_PAUSE_ON_EXIT_UNDEFINED,
  };

#ifndef NDEBUG
  args.opts.log_level = SC_LOG_LEVEL_DEBUG;
#endif

  enum scrcpy_exit_code ret;

  bool term_title_saved = false;

  if (!scrcpy_parse_args(&args, argc, argv)) {
    ret = SCRCPY_EXIT_FAILURE;
    goto end;
  }

  sc_set_log_level(args.opts.log_level);

  if (args.opts.update_terminal_title) {
    sc_term_save_title();
    sc_term_set_title("scrcpy");
    term_title_saved = true;
  }

  if (args.help) {
    scrcpy_print_usage(argv[0]);
    ret = SCRCPY_EXIT_SUCCESS;
    goto end;
  }

  if (args.version) {
    scrcpy_print_version();
    ret = SCRCPY_EXIT_SUCCESS;
    goto end;
  }

  if (!net_init()) {
    ret = SCRCPY_EXIT_FAILURE;
    goto end;
  }

  sc_log_configure();

  if (!sc_main_thread_init()) {
    ret = SCRCPY_EXIT_FAILURE;
    goto net_cleanup;
  }

#ifdef HAVE_USB
  ret = args.opts.otg ? scrcpy_otg(&args.opts) : scrcpy(&args.opts);
#else
  ret = scrcpy(&args.opts);
#endif

  sc_main_thread_destroy();

net_cleanup:
  net_cleanup();

end:
  if (args.pause_on_exit == SC_PAUSE_ON_EXIT_TRUE ||
      (args.pause_on_exit == SC_PAUSE_ON_EXIT_IF_ERROR &&
       ret != SCRCPY_EXIT_SUCCESS)) {
    printf("Press Enter to continue...\n");
    getchar();
  }

  if (term_title_saved) {
    sc_term_set_title(""); // fallback if restore is ignored
    sc_term_restore_title();
  }

  return ret;
}

int main(int argc, char *argv[]) { return main_scrcpy(argc, argv); }
