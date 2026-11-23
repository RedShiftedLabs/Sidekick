#ifndef SC_WEBRTC_BRIDGE_H
#define SC_WEBRTC_BRIDGE_H

#include "common.h"
#include <stdbool.h>
#include <stdint.h>

#define SC_WEBRTC_DEFAULT_STUN "stun:stun.l.google.com:19302"
#define SC_WEBRTC_DEFAULT_TIMEOUT_MS 10000

struct sc_webrtc_bridge;

struct sc_webrtc_config {
    const char *stun_server;      // e.g. "stun:stun.l.google.com:19302"
    const char *cloud_backend;    // e.g. "https://..." or mock
    const char *user_id;          // Google user ID / room ID
    const char *peer_device_id;   // Remote Android device ID / SPKI
    const char *ble_key_path;     // BLE key for fallback BLE signaling
    const char *ble_counter_path; // BLE monotonic counter file
    int timeout_ms;
};

/**
 * Initialize WebRTC DataChannel engine using embedded libdatachannel.
 */
struct sc_webrtc_bridge *
sc_webrtc_bridge_create(const struct sc_webrtc_config *config);

/**
 * Start the local loopback TCP listener and initiate WebRTC ICE / STUN negotiation.
 * When a connection is accepted on out_port, it transparently forwards to a DataChannel
 * on the remote Android companion, which forwards to 127.0.0.1:27183.
 *
 * Returns true if the WebRTC PeerConnection gathered candidates and established
 * connectivity to the remote companion.
 */
bool
sc_webrtc_bridge_start(struct sc_webrtc_bridge *bridge, uint16_t *out_port);

/**
 * Tear down the bridge, close all active DataChannels and the PeerConnection.
 */
void
sc_webrtc_bridge_destroy(struct sc_webrtc_bridge *bridge);

#endif
