#pragma once

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

void
ui_haptics_on_device_vibrate(bool active);

bool
ui_haptics_is_device_vibrating(void);

uint64_t
ui_haptics_device_vibrate_pulse_count(void);

void
ui_haptics_flush_device_vibrate_for_test(void);

void
ui_haptics_play_tap(void);

#ifdef __cplusplus
}
#endif
