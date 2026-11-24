#pragma once

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "common.h"
#pragma clang diagnostic pop
#include <SDL3/SDL.h>

struct sc_controller;
struct sc_input_manager;
struct sc_screen;

typedef void (*sc_macos_input_handler_fn)(struct sc_input_manager *im,
                                          const SDL_Event *event);

enum handover_tier {
    HANDOVER_TIER_NONE = 0,
    HANDOVER_TIER_1_USB = 1,
    HANDOVER_TIER_2_HOTSPOT = 2,
    HANDOVER_TIER_3_WEBRTC = 3,
};

typedef enum handover_tier sc_handover_tier;
#define SC_HANDOVER_TIER_NONE HANDOVER_TIER_NONE
#define SC_HANDOVER_TIER_1_USB HANDOVER_TIER_1_USB
#define SC_HANDOVER_TIER_2_HOTSPOT HANDOVER_TIER_2_HOTSPOT
#define SC_HANDOVER_TIER_3_WEBRTC HANDOVER_TIER_3_WEBRTC

void
ui_macos_configure_window(SDL_Window *window,
                          struct sc_controller *controller,
                          const char *title);

void
ui_macos_update_window(SDL_Window *window);

void
ui_macos_apply_app_icon(void);

enum sc_transfer_hud_status {
    SC_TRANSFER_HUD_PROGRESS = 0,
    SC_TRANSFER_HUD_SUCCESS = 1,
    SC_TRANSFER_HUD_ERROR = 2,
};

void
ui_macos_show_handover_hud(enum handover_tier tier);

void
ui_macos_show_transfer_hud(const char *filename, float progress,
                           enum sc_transfer_hud_status status);

void
ui_macos_show_received_file_hud(const char *saved_path);

bool
ui_macos_is_native_display_active(void);

void
ui_macos_render_pixel_buffer(void *pixel_buffer, int orientation);

void
ui_macos_render_software_frame(const void *avframe, int orientation);

void
ui_macos_update_content_rect(const SDL_FRect *rect);

void
ui_macos_attach_display(struct sc_screen *screen,
                        sc_macos_input_handler_fn input_handler);

void
ui_macos_on_device_vibrate(bool active);

bool
ui_macos_is_device_vibrating(void);

uint64_t
ui_macos_device_vibrate_pulse_count(void);

void
ui_macos_flush_device_vibrate_for_test(void);

#define sc_ui_macos_configure_window ui_macos_configure_window
#define sc_ui_macos_update_window ui_macos_update_window
#define sc_ui_macos_apply_app_icon ui_macos_apply_app_icon
#define sc_ui_macos_show_handover_hud ui_macos_show_handover_hud
