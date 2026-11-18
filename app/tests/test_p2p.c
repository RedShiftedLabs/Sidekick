#include "common.h"

#include <assert.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include <openssl/evp.h>
#include <openssl/hmac.h>

#include "util/p2p_crypto.h"
#include "util/tls.h"

static const char TEST_KEY_HEX[] =
    "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";

static void
fill_test_vectors(uint8_t key[SC_P2P_KEY_LEN],
                  uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                  uint8_t nonce[SC_P2P_NONCE_LEN]) {
    assert(sc_tls_parse_fingerprint(TEST_KEY_HEX, key));
    for (size_t i = 0; i < SC_P2P_CHALLENGE_LEN; ++i) {
        challenge[i] = (uint8_t) (0x10 + i);
    }
    for (size_t i = 0; i < SC_P2P_NONCE_LEN; ++i) {
        nonce[i] = (uint8_t) (0xA0 + i);
    }
}

static void
test_rpi_rotation_and_skew(void) {
    uint8_t key[SC_P2P_KEY_LEN];
    uint8_t ch[SC_P2P_CHALLENGE_LEN];
    uint8_t nonce[SC_P2P_NONCE_LEN];
    fill_test_vectors(key, ch, nonce);

    int64_t now = 1700000000;
    int64_t epoch = sc_p2p_current_epoch(now);
    uint8_t rpi_cur[SC_P2P_RPI_LEN];
    uint8_t rpi_prev[SC_P2P_RPI_LEN];
    uint8_t rpi_next[SC_P2P_RPI_LEN];
    uint8_t rpi_old[SC_P2P_RPI_LEN];
    uint8_t rpi_future[SC_P2P_RPI_LEN];

    assert(sc_p2p_compute_rpi(key, epoch, rpi_cur));
    assert(sc_p2p_compute_rpi(key, epoch - 1, rpi_prev));
    assert(sc_p2p_compute_rpi(key, epoch + 1, rpi_next));
    assert(sc_p2p_compute_rpi(key, epoch - 2, rpi_old));
    assert(sc_p2p_compute_rpi(key, epoch + 2, rpi_future));

    // Golden cross-platform vector shared with Kotlin BleP2pCryptoTest
    static const uint8_t golden_rpi[SC_P2P_RPI_LEN] = {
        0xd0, 0xa0, 0x09, 0xff, 0x58, 0x58, 0xe8, 0xb9,
    };
    assert(memcmp(rpi_cur, golden_rpi, SC_P2P_RPI_LEN) == 0);

    assert(memcmp(rpi_cur, rpi_next, SC_P2P_RPI_LEN) != 0);
    assert(sc_p2p_match_rpi(key, rpi_cur, now));
    assert(sc_p2p_match_rpi(key, rpi_prev, now));
    assert(sc_p2p_match_rpi(key, rpi_next, now));
    assert(!sc_p2p_match_rpi(key, rpi_old, now));
    assert(!sc_p2p_match_rpi(key, rpi_future, now));
    assert(!sc_p2p_match_rpi(NULL, rpi_cur, now));
    assert(!sc_p2p_match_rpi(key, NULL, now));
    // Negative and INT64_MIN epochs must floor-divide cleanly without signed UB
    assert(sc_p2p_current_epoch(-1) == -1);
    assert(sc_p2p_current_epoch(-600) == -1);
    assert(sc_p2p_current_epoch(-601) == -2);
    assert(sc_p2p_current_epoch(INT64_MIN) < 0);
}

static void
test_hkdf_credentials_format_and_uniqueness(void) {
    uint8_t key[SC_P2P_KEY_LEN];
    uint8_t ch[SC_P2P_CHALLENGE_LEN];
    uint8_t nonce[SC_P2P_NONCE_LEN];
    fill_test_vectors(key, ch, nonce);

    struct sc_p2p_credentials c1;
    struct sc_p2p_credentials c2;
    assert(sc_p2p_derive_credentials(key, ch, nonce, 42, &c1));
    assert(sc_p2p_derive_credentials(key, ch, nonce, 43, &c2));

    assert(strlen(c1.ssid) == SC_P2P_SSID_LEN);
    assert(strcmp(c1.ssid, "DIRECT-SM-76048c4050d4") == 0);
    assert(strlen(c1.passphrase) == SC_P2P_PASSPHRASE_LEN);
    assert(strcmp(c1.passphrase, "wObN_49tpDRj7OCHqvH7gP3p") == 0);
    assert(strcmp(c1.ssid, c2.ssid) != 0);
    assert(strcmp(c1.passphrase, c2.passphrase) != 0);

    // Zero counter, > INT64_MAX counter, or NULL pointers must fail
    assert(!sc_p2p_derive_credentials(key, ch, nonce, 0, &c1));
    assert(!sc_p2p_derive_credentials(key, ch, nonce, (uint64_t) INT64_MAX + 1, &c1));
    assert(!sc_p2p_derive_credentials(NULL, ch, nonce, 1, &c1));
}

static void
test_command_and_response_auth(void) {
    uint8_t key[SC_P2P_KEY_LEN];
    uint8_t ch[SC_P2P_CHALLENGE_LEN];
    uint8_t nonce[SC_P2P_NONCE_LEN];
    fill_test_vectors(key, ch, nonce);

    uint8_t cmd[SC_P2P_COMMAND_PAYLOAD_LEN];
    assert(sc_p2p_sign_command(key, SC_P2P_OPCODE_START_P2P, 7, ch, nonce, cmd));
    assert(cmd[0] == SC_P2P_PROTOCOL_VERSION);
    assert(cmd[1] == SC_P2P_OPCODE_START_P2P);
    assert(cmd[9] == 7);
    assert(!sc_p2p_sign_command(key, SC_P2P_OPCODE_START_P2P, 0, ch, nonce, cmd));
    assert(!sc_p2p_sign_command(key, SC_P2P_OPCODE_START_P2P,
                                (uint64_t) INT64_MAX + 1, ch, nonce, cmd));

    // Construct a signed response matching Kotlin BleP2pCrypto.signResponse
    uint8_t rsp_payload[SC_P2P_RESPONSE_PAYLOAD_LEN];
    memset(rsp_payload, 0, sizeof(rsp_payload));
    rsp_payload[0] = SC_P2P_PROTOCOL_VERSION;
    rsp_payload[1] = SC_P2P_STATUS_OK;
    rsp_payload[2] = 192;
    rsp_payload[3] = 168;
    rsp_payload[4] = 49;
    rsp_payload[5] = 1;
    rsp_payload[6] = (uint8_t) (27183 >> 8);
    rsp_payload[7] = (uint8_t) (27183 & 0xFF);
    rsp_payload[8] = SC_P2P_BAND_5GHZ;

    static const char dom_rsp[] = "scrcpy-ble-rsp-v1";
    uint8_t mac_in[sizeof(dom_rsp) - 1 + SC_P2P_RESPONSE_HEADER_LEN
                   + SC_P2P_CHALLENGE_LEN + SC_P2P_NONCE_LEN];
    uint8_t *p = mac_in;
    memcpy(p, dom_rsp, sizeof(dom_rsp) - 1);
    p += sizeof(dom_rsp) - 1;
    memcpy(p, rsp_payload, SC_P2P_RESPONSE_HEADER_LEN);
    p += SC_P2P_RESPONSE_HEADER_LEN;
    memcpy(p, ch, SC_P2P_CHALLENGE_LEN);
    p += SC_P2P_CHALLENGE_LEN;
    memcpy(p, nonce, SC_P2P_NONCE_LEN);

    unsigned int mac_len = 0;
    assert(HMAC(EVP_sha256(), key, SC_P2P_KEY_LEN, mac_in, sizeof(mac_in),
                rsp_payload + SC_P2P_RESPONSE_HEADER_LEN, &mac_len) != NULL);
    assert(mac_len == 32);

    struct sc_p2p_response parsed;
    assert(sc_p2p_verify_response(key, rsp_payload, ch, nonce, &parsed));
    assert(parsed.status == SC_P2P_STATUS_OK);
    assert(parsed.ipv4 == 0xC0A83101u);
    assert(parsed.tls_port == 27183);
    assert(parsed.band == SC_P2P_BAND_5GHZ);
    assert(parsed.error_code == SC_P2P_ERR_NONE);
    assert(strcmp(sc_p2p_error_string(SC_P2P_ERR_WIFI_DISABLED),
                  "Wi-Fi is turned off on phone") == 0);
    assert(strcmp(sc_p2p_error_string(SC_P2P_ERR_NO_PERMISSION),
                  "Missing Nearby Wi-Fi / Location permission on phone") == 0);
    assert(strstr(sc_p2p_error_string(SC_P2P_ERR_HOTSPOT_ACTIVE),
                  "Hotspot") != NULL);

    // Sanitized error_code byte in header[9] round-trip & tamper rejection
    uint8_t err_rsp[SC_P2P_RESPONSE_PAYLOAD_LEN];
    memset(err_rsp, 0, sizeof(err_rsp));
    err_rsp[0] = SC_P2P_PROTOCOL_VERSION;
    err_rsp[1] = SC_P2P_STATUS_ERR_P2P_FAILED;
    err_rsp[9] = SC_P2P_ERR_WIFI_DISABLED;
    p = mac_in;
    memcpy(p, dom_rsp, sizeof(dom_rsp) - 1);
    p += sizeof(dom_rsp) - 1;
    memcpy(p, err_rsp, SC_P2P_RESPONSE_HEADER_LEN);
    p += SC_P2P_RESPONSE_HEADER_LEN;
    memcpy(p, ch, SC_P2P_CHALLENGE_LEN);
    p += SC_P2P_CHALLENGE_LEN;
    memcpy(p, nonce, SC_P2P_NONCE_LEN);
    assert(HMAC(EVP_sha256(), key, SC_P2P_KEY_LEN, mac_in, sizeof(mac_in),
                err_rsp + SC_P2P_RESPONSE_HEADER_LEN, &mac_len) != NULL);
    assert(sc_p2p_verify_response(key, err_rsp, ch, nonce, &parsed));
    assert(parsed.status == SC_P2P_STATUS_ERR_P2P_FAILED);
    assert(parsed.error_code == SC_P2P_ERR_WIFI_DISABLED);
    assert(strstr(sc_p2p_error_string(parsed.error_code), "Wi-Fi") != NULL);
    err_rsp[9] = SC_P2P_ERR_TIMEOUT;
    assert(!sc_p2p_verify_response(key, err_rsp, ch, nonce, &parsed));

    // Tampered response MAC must be rejected
    uint8_t bad_rsp[SC_P2P_RESPONSE_PAYLOAD_LEN];
    memcpy(bad_rsp, rsp_payload, sizeof(bad_rsp));
    bad_rsp[SC_P2P_RESPONSE_PAYLOAD_LEN - 1] ^= 0x01;
    assert(!sc_p2p_verify_response(key, bad_rsp, ch, nonce, &parsed));

    // Wrong client nonce must be rejected
    uint8_t bad_nonce[SC_P2P_NONCE_LEN];
    memcpy(bad_nonce, nonce, sizeof(bad_nonce));
    bad_nonce[0] ^= 0xFF;
    assert(!sc_p2p_verify_response(key, rsp_payload, ch, bad_nonce, &parsed));

    // Challenge payload parse round-trip
    uint8_t ch_payload[SC_P2P_CHALLENGE_PAYLOAD_LEN];
    memcpy(ch_payload, ch, SC_P2P_CHALLENGE_LEN);
    memset(ch_payload + 16, 0, 8);
    ch_payload[23] = 99;
    uint8_t parsed_ch[SC_P2P_CHALLENGE_LEN];
    uint64_t floor_cnt = 0;
    assert(sc_p2p_parse_challenge(ch_payload, parsed_ch, &floor_cnt));
    assert(memcmp(parsed_ch, ch, SC_P2P_CHALLENGE_LEN) == 0);
    assert(floor_cnt == 99);

    // Counter persistence, monotonic increment, and INT64_MAX overflow guard
    char tmp_path[] = "/tmp/scrcpy_test_p2p_cnt_XXXXXX";
    int fd = mkstemp(tmp_path);
    assert(fd >= 0);
    close(fd);
    unlink(tmp_path);

    uint64_t c1 = sc_p2p_next_counter(tmp_path, 10);
    assert(c1 == 11);
    uint64_t c2 = sc_p2p_next_counter(tmp_path, 5);
    assert(c2 == 12);
    uint64_t c3 = sc_p2p_next_counter(tmp_path, 50);
    assert(c3 == 51);
    assert(sc_p2p_next_counter(tmp_path, (uint64_t) INT64_MAX) == 0);

    // Corrupt negative counter file must NOT wrap to ULLONG_MAX and brick the counter
    FILE *corrupt = fopen(tmp_path, "w");
    assert(corrupt != NULL);
    fputs("-5\n", corrupt);
    fclose(corrupt);
    assert(sc_p2p_next_counter(tmp_path, 7) == 8);
    unlink(tmp_path);

    // Key & nonce loading validation
    uint8_t loaded[SC_P2P_KEY_LEN];
    assert(!sc_p2p_load_ble_key(NULL, loaded));
    assert(!sc_p2p_load_ble_key("/tmp/definitely_nonexistent_ble_key_file", loaded));
    assert(!sc_p2p_load_ble_key("/tmp/definitely_nonexistent_ble_key_file", NULL));
    assert(!sc_p2p_random_nonce(NULL));
}

int
main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;
    test_rpi_rotation_and_skew();
    test_hkdf_credentials_format_and_uniqueness();
    test_command_and_response_auth();
    return 0;
}
