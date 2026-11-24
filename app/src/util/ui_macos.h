#ifndef SC_UI_MACOS_H
#define SC_UI_MACOS_H

#include "common.h"
#include <SDL3/SDL.h>

struct sc_controller;

enum sc_handover_tier {
    SC_HANDOVER_TIER_NONE = 0,
    SC_HANDOVER_TIER_1_USB = 1,
    SC_HANDOVER_TIER_2_HOTSPOT = 2,
    SC_HANDOVER_TIER_3_WEBRTC = 3,
};

void
sc_ui_macos_configure_window(SDL_Window *window,
                             struct sc_controller *controller,
                             const char *title);

void
sc_ui_macos_update_window(SDL_Window *window);

void
sc_ui_macos_apply_app_icon(void);

void
sc_ui_macos_show_handover_hud(enum sc_handover_tier tier);

#endif
