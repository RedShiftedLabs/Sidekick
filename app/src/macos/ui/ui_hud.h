#pragma once

#import <AppKit/AppKit.h>
#include "ui_macos.h"

void
show_handover_hud(enum handover_tier tier, NSWindow *targetWindow);

void
show_transfer_hud(NSString *filename, float progress,
                  enum sc_transfer_hud_status status,
                  NSWindow *targetWindow);

void
show_received_file_hud(NSString *savedPath, NSWindow *targetWindow);

void
show_clipboard_hud(BOOL fromPhone, NSWindow *targetWindow);

void
show_status_toast_hud(NSString *message, NSWindow *targetWindow);

void
show_error_toast_hud(NSString *message, NSWindow *targetWindow);

void
toggle_telemetry_overlay(NSWindow *targetWindow);

void
update_telemetry_overlay(double fps, double bitrateKbps, double rttMs,
                         NSString *tierLabel, NSWindow *targetWindow);
