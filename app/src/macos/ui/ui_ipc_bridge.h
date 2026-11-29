#pragma once

#include "ui_macos.h"
#include <stdbool.h>
#include <stdint.h>

struct sc_controller;

#ifdef __cplusplus
extern "C" {
#endif

void
ui_ipc_bridge_start(int ipc_fd,
                    struct sc_controller *controller,
                    const struct sc_macos_host_callbacks *cbs);

void
ui_ipc_bridge_stop(void);

void
ui_ipc_bridge_send_tier(enum handover_tier tier,
                        const char *label,
                        const char *host,
                        uint16_t port);

void
ui_ipc_bridge_send_stats(double fps,
                         double bitrate_kbps,
                         double rtt_ms,
                         int width,
                         int height,
                         int dropped_frames);

void
ui_ipc_bridge_send_state(const char *state, const char *detail);

#ifdef __cplusplus
}
#endif
