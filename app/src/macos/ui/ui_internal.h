#pragma once

#import <Foundation/Foundation.h>
#include <stdbool.h>

struct sc_controller;

NSString *
get_default_device_name(void);

void
inject_single_keycode(struct sc_controller *controller, int keycode);

void
set_display_power(struct sc_controller *controller, bool on);

void
expand_notification_panel(struct sc_controller *controller);

void
cancel_touch(struct sc_controller *controller);

void
switch_to_last_app(struct sc_controller *controller);

void
open_app_search(struct sc_controller *controller);

