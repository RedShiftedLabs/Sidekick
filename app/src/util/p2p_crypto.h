#ifndef SC_P2P_CRYPTO_H
#define SC_P2P_CRYPTO_H

#include "common.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define SC_P2P_PROTOCOL_VERSION       0x01
#define SC_P2P_RPI_ROTATION_SECONDS   600
#define SC_P2P_KEY_LEN                32
#define SC_P2P_RPI_LEN                8
#define SC_P2P_CHALLENGE_LEN          16
#define SC_P2P_NONCE_LEN              16
#define SC_P2P_CHALLENGE_PAYLOAD_LEN  24
#define SC_P2P_COMMAND_PAYLOAD_LEN    58
#define SC_P2P_RESPONSE_HEADER_LEN    16
#define SC_P2P_RESPONSE_PAYLOAD_LEN   48

#define SC_P2P_OPCODE_START_P2P       0x01
#define SC_P2P_OPCODE_STOP_P2P        0x02
#define SC_P2P_OPCODE_STATUS          0x03

#define SC_P2P_STATUS_OK              0x00
#define SC_P2P_STATUS_ERR_AUTH        0x01
#define SC_P2P_STATUS_ERR_DISARMED    0x02
#define SC_P2P_STATUS_ERR_P2P_FAILED  0x03
#define SC_P2P_STATUS_ERR_BUSY        0x04

#define SC_P2P_ERR_NONE               0x00
#define SC_P2P_ERR_WIFI_DISABLED      0x01
#define SC_P2P_ERR_P2P_UNSUPPORTED    0x02
#define SC_P2P_ERR_P2P_BUSY           0x03
#define SC_P2P_ERR_P2P_DRIVER         0x04
#define SC_P2P_ERR_NO_PERMISSION      0x05
#define SC_P2P_ERR_INVALID_CONFIG     0x06
#define SC_P2P_ERR_TIMEOUT            0x07
#define SC_P2P_ERR_NO_CHANNEL         0x08
#define SC_P2P_ERR_GROUP_NOT_FORMED   0x09
#define SC_P2P_ERR_HOTSPOT_ACTIVE     0x0A

#define SC_P2P_BAND_UNKNOWN           0
#define SC_P2P_BAND_2GHZ              2
#define SC_P2P_BAND_5GHZ              5

#define SC_P2P_SSID_LEN               22
#define SC_P2P_PASSPHRASE_LEN         24

#define SC_P2P_ADV_UUID_16            "F5C2"
#define SC_P2P_GATT_SERVICE_UUID      "7F2D0001-4C9A-4B6E-9E21-8C1A5F4D0001"
#define SC_P2P_GATT_CHALLENGE_UUID    "7F2D0002-4C9A-4B6E-9E21-8C1A5F4D0001"
#define SC_P2P_GATT_COMMAND_UUID      "7F2D0003-4C9A-4B6E-9E21-8C1A5F4D0001"

struct sc_p2p_credentials {
    char ssid[SC_P2P_SSID_LEN + 1];
    char passphrase[SC_P2P_PASSPHRASE_LEN + 1];
};

struct sc_p2p_response {
    uint8_t status;
    uint32_t ipv4; // host byte order (matching scrcpy net.h convention)
    uint16_t tls_port;
    uint8_t band;
    uint8_t error_code;
};

const char *
sc_p2p_error_string(uint8_t error_code);

int64_t
sc_p2p_current_epoch(int64_t unix_sec);

bool
sc_p2p_compute_rpi(const uint8_t ble_key[SC_P2P_KEY_LEN], int64_t epoch,
                   uint8_t out_rpi[SC_P2P_RPI_LEN]);

bool
sc_p2p_match_rpi(const uint8_t ble_key[SC_P2P_KEY_LEN],
                 const uint8_t rpi[SC_P2P_RPI_LEN], int64_t unix_sec);

bool
sc_p2p_parse_challenge(const uint8_t payload[SC_P2P_CHALLENGE_PAYLOAD_LEN],
                       uint8_t out_challenge[SC_P2P_CHALLENGE_LEN],
                       uint64_t *out_last_counter);

bool
sc_p2p_sign_command(const uint8_t ble_key[SC_P2P_KEY_LEN],
                    uint8_t opcode, uint64_t counter,
                    const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                    const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                    uint8_t out_cmd[SC_P2P_COMMAND_PAYLOAD_LEN]);

bool
sc_p2p_verify_response(const uint8_t ble_key[SC_P2P_KEY_LEN],
                       const uint8_t payload[SC_P2P_RESPONSE_PAYLOAD_LEN],
                       const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                       const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                       struct sc_p2p_response *out);

bool
sc_p2p_derive_credentials(const uint8_t ble_key[SC_P2P_KEY_LEN],
                          const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                          const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                          uint64_t counter,
                          struct sc_p2p_credentials *out);

bool
sc_p2p_load_ble_key(const char *path, uint8_t out_key[SC_P2P_KEY_LEN]);

uint64_t
sc_p2p_next_counter(const char *counter_path, uint64_t server_floor);

bool
sc_p2p_random_nonce(uint8_t out_nonce[SC_P2P_NONCE_LEN]);

#endif
