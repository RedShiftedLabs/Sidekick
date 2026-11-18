#ifndef SC_P2P_MACOS_H
#define SC_P2P_MACOS_H

#include "common.h"
#include "util/p2p_crypto.h"

#include <stdbool.h>
#include <stdint.h>

#define SC_P2P_DEFAULT_TIMEOUT_MS 20000

struct sc_p2p_session {
    uint32_t ipv4;       // host byte order (e.g. 192.168.49.1)
    uint16_t tls_port;
    uint8_t band;
    uint8_t last_error_code; // SC_P2P_ERR_* from verified phone response on failure
    bool associated_p2p;
    int64_t ble_discover_ms;
    int64_t ble_gatt_ms;
    int64_t wifi_scan_ms;
    int64_t wifi_join_ms;
    int64_t dhcp_ready_ms;
    int64_t total_ms;
};

/**
 * Routerless Wi-Fi P2P handoff on macOS:
 *  1. Scans BLE via CoreBluetooth for the paired phone's rotating RPI (0xF5C2).
 *  2. Connects GATT, reads single-use challenge + monotonic counter floor.
 *  3. Sends signed START_P2P command and verifies signed response MAC.
 *  4. Derives ephemeral 5 GHz SSID + WPA2 passphrase locally via HKDF-SHA256
 *     (never transmitted over BLE).
 *  5. Joins the phone's Wi-Fi Direct Soft-AP via CoreWLAN and waits for a
 *     local DHCP lease in the GO's /24 subnet (without probing TlsGate).
 */
bool
sc_p2p_macos_connect(const uint8_t ble_key[SC_P2P_KEY_LEN],
                     const char *counter_path,
                     int timeout_ms,
                     struct sc_p2p_session *out);

/**
 * Best-effort signed STOP_P2P command over BLE (used when mTLS fails to establish
 * after a P2P group was created, so the phone tears down immediately instead of
 * waiting for the 60s idle timeout).
 */
bool
sc_p2p_macos_stop_remote(const uint8_t ble_key[SC_P2P_KEY_LEN],
                         const char *counter_path,
                         int timeout_ms);

/**
 * Best-effort lookup of the default IPv4 gateway for the active macOS Wi-Fi
 * interface (e.g. phone's Personal Hotspot IP when tethered over Wi-Fi).
 * Pure BSD routing table read (zero subprocesses); host byte order.
 */
bool
sc_p2p_macos_wifi_gateway_ipv4(uint32_t *out_ipv4);

/**
 * Best-effort cleanup after mirroring ends (disassociates from ephemeral Wi-Fi
 * Direct Soft-AP so macOS airportd automatically rejoins preferred Wi-Fi).
 */
void
sc_p2p_macos_teardown(struct sc_p2p_session *session);

#endif
