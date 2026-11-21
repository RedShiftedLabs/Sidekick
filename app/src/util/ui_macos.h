#ifndef SC_UI_MACOS_H
#define SC_UI_MACOS_H

#include "common.h"
#include <SDL3/SDL.h>

struct sc_controller;

void
sc_ui_macos_configure_window(SDL_Window *window,
                             struct sc_controller *controller,
                             const char *title);

void
sc_ui_macos_update_window(SDL_Window *window);

void
sc_ui_macos_apply_app_icon(void);

#endif
