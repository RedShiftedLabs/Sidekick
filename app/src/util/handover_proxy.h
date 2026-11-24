#ifndef SC_HANDOVER_PROXY_H
#define SC_HANDOVER_PROXY_H

#include "common.h"
#include <stdbool.h>
#include <stdint.h>
#include "util/intr.h"
#include "util/net.h"
#include "util/ui_macos.h"

struct sc_tls_ctx;

struct sc_handover_params {
    struct sc_intr *intr;
    struct sc_tls_ctx *tls_ctx;
    uint16_t port;
    uint32_t configured_addr;
    const char *peer_device_id;
    const char *cloud_backend;
    const char *cloud_user_id;
    const char *ble_key_path;
    const char *ble_counter_path;
    bool video;
    bool audio;
    bool control;
};

struct sc_handover_proxy;

/**
 * Create a new handover proxy multiplexer.
 */
struct sc_handover_proxy *
sc_handover_proxy_create(const struct sc_handover_params *params);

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
sc_handover_proxy_start(struct sc_handover_proxy *hp,
                        sc_socket *out_video,
                        sc_socket *out_audio,
                        sc_socket *out_control,
                        enum sc_handover_tier *out_initial_tier);

/**
 * Returns current active tier.
 */
enum sc_handover_tier
sc_handover_proxy_get_current_tier(struct sc_handover_proxy *hp);

/**
 * Explicitly trigger a handover to target_tier (thread-safe).
 */
bool
sc_handover_proxy_trigger_handover(struct sc_handover_proxy *hp,
                                   enum sc_handover_tier target_tier);

/**
 * Stop all forwarding threads and background monitor.
 */
void
sc_handover_proxy_stop(struct sc_handover_proxy *hp);

/**
 * Destroy the handover proxy and free all resources.
 */
void
sc_handover_proxy_destroy(struct sc_handover_proxy *hp);

#endif
