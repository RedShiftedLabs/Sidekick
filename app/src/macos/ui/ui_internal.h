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
