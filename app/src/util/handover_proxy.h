#pragma once

#include "common.h"
#include <stdbool.h>
#include <stdint.h>
#include "util/intr.h"
#include "util/net.h"
#include "macos/ui/ui_macos.h"

struct sc_tls_ctx;

struct handover_params {
    struct sc_intr *intr;
    struct sc_tls_ctx *tls_ctx;
    uint16_t port;
    uint32_t configured_addr;
    const char *peer_device_id;
    const char *ble_key_path;
    const char *ble_counter_path;
    bool video;
    bool audio;
    bool control;
};

// Typedef alias for backwards compatibility
typedef struct handover_params sc_handover_params;

struct handover_proxy;
typedef struct handover_proxy sc_handover_proxy;

/**
 * Create a new handover proxy multiplexer.
 */
struct handover_proxy *
handover_proxy_create(const struct handover_params *params);

/**
 * Start the handover proxy:
 * - Allocates local socketpairs for video, audio, control.
 * - Establishes initial connection on the best available tier (Tier 1 > Tier 2 > Tier 3).
 * - Spawns forwarder threads and the link monitor background watcher.
 * - Emits initial HUD notification.
 * - Populates out_video, out_audio, out_control with local client sockets.
 * - Populates out_initial_tier with the established tier.
 */
bool
handover_proxy_start(struct handover_proxy *hp,
                     sc_socket *out_video,
                     sc_socket *out_audio,
                     sc_socket *out_control,
                     enum handover_tier *out_initial_tier);

/**
 * Returns current active tier.
 */
enum handover_tier
handover_proxy_get_current_tier(struct handover_proxy *hp);

double
handover_proxy_get_rtt_ms(struct handover_proxy *hp);

/**
 * Explicitly trigger a handover to target_tier (thread-safe).
 */
bool
handover_proxy_trigger_handover(struct handover_proxy *hp,
                                enum handover_tier target_tier);

/**
 * Stop all forwarding threads and background monitor.
 */
void
handover_proxy_stop(struct handover_proxy *hp);

/**
 * Destroy the handover proxy and free all resources.
 */
void
handover_proxy_destroy(struct handover_proxy *hp);

// Backward compatibility macros
#define sc_handover_proxy_create handover_proxy_create
#define sc_handover_proxy_start handover_proxy_start
#define sc_handover_proxy_get_current_tier handover_proxy_get_current_tier
#define sc_handover_proxy_trigger_handover handover_proxy_trigger_handover
#define sc_handover_proxy_stop handover_proxy_stop
#define sc_handover_proxy_destroy handover_proxy_destroy
