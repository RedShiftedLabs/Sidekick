#pragma once

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "common.h"
#pragma clang diagnostic pop
#include <SDL3/SDL.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

struct sc_controller;
struct sc_input_manager;
struct sc_screen;

typedef void (*sc_macos_input_handler_fn)(struct sc_input_manager *im,
                                          const SDL_Event *event);

typedef void (*sc_macos_frame_render_fn)(struct sc_screen *screen);

enum handover_tier {
    HANDOVER_TIER_NONE = 0,
    HANDOVER_TIER_1_USB = 1,
    HANDOVER_TIER_2_HOTSPOT = 2,
};

typedef enum handover_tier sc_handover_tier;
#define SC_HANDOVER_TIER_NONE HANDOVER_TIER_NONE
#define SC_HANDOVER_TIER_1_USB HANDOVER_TIER_1_USB
#define SC_HANDOVER_TIER_2_HOTSPOT HANDOVER_TIER_2_HOTSPOT

struct sc_macos_host_callbacks {
    void (*set_audio_muted)(bool muted, void *userdata);
    bool (*is_audio_muted)(void *userdata);
    bool (*toggle_recording)(char *out_path_buf, size_t out_path_cap, void *userdata);
    bool (*is_recording)(void *userdata);
    void (*request_handover)(int tier, void *userdata);
    void *userdata;
};

void
ui_macos_set_host_callbacks(const struct sc_macos_host_callbacks *cbs);

void
ui_macos_set_no_status_item(bool no_status_item);

void
ui_macos_set_initial_display_power(bool on);

bool
ui_macos_is_hosted_mode(void);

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

void
ui_macos_show_clipboard_hud(bool from_phone);

void
ui_macos_capture_screenshot(const char *optional_path);

void
ui_macos_toggle_pip(void);

void
ui_macos_open_app_launcher(void);

void
ui_macos_open_phone_files(void);

void
ui_macos_toggle_display_power(void);

void
ui_macos_set_pip(bool enabled);

void
ui_macos_toggle_app_launcher(void);

void
ui_macos_toggle_telemetry(void);

void
ui_macos_update_telemetry(double fps, double bitrate_kbps, double rtt_ms,
                          const char *tier_label);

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
ui_macos_set_frame_render_handler(sc_macos_frame_render_fn handler);

void
ui_macos_schedule_frame_render(void);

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
