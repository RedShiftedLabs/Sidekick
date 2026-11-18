#include "p2p_crypto.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <openssl/rand.h>

#include "util/log.h"
#include "util/tls.h"

static const char DOMAIN_RPI[] = "scrcpy-ble-rpi-v1";
static const char DOMAIN_CMD[] = "scrcpy-ble-cmd-v1";
static const char DOMAIN_RSP[] = "scrcpy-ble-rsp-v1";
static const char DOMAIN_CRED[] = "scrcpy-p2p-cred-v1";

static void
write_be64(uint8_t out[8], uint64_t v) {
    out[0] = (uint8_t) (v >> 56);
    out[1] = (uint8_t) (v >> 48);
    out[2] = (uint8_t) (v >> 40);
    out[3] = (uint8_t) (v >> 32);
    out[4] = (uint8_t) (v >> 24);
    out[5] = (uint8_t) (v >> 16);
    out[6] = (uint8_t) (v >> 8);
    out[7] = (uint8_t) v;
}

static uint64_t
read_be64(const uint8_t in[8]) {
    return ((uint64_t) in[0] << 56)
         | ((uint64_t) in[1] << 48)
         | ((uint64_t) in[2] << 40)
         | ((uint64_t) in[3] << 32)
         | ((uint64_t) in[4] << 24)
         | ((uint64_t) in[5] << 16)
         | ((uint64_t) in[6] << 8)
         | ((uint64_t) in[7]);
}

static uint32_t
read_be32(const uint8_t in[4]) {
    return ((uint32_t) in[0] << 24)
         | ((uint32_t) in[1] << 16)
         | ((uint32_t) in[2] << 8)
         | ((uint32_t) in[3]);
}

static uint16_t
read_be16(const uint8_t in[2]) {
    return (uint16_t) (((uint16_t) in[0] << 8) | (uint16_t) in[1]);
}

static bool
hmac_sha256(const uint8_t *key, size_t key_len,
            const uint8_t *data, size_t data_len,
            uint8_t out[32]) {
    unsigned int out_len = 0;
    uint8_t *res = HMAC(EVP_sha256(), key, (int) key_len,
                        data, data_len, out, &out_len);
    return res != NULL && out_len == 32;
}

static void
base64url_encode_18(const uint8_t in[18], char out[25]) {
    static const char table[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    size_t j = 0;
    for (size_t i = 0; i < 18; i += 3) {
        uint32_t v = ((uint32_t) in[i] << 16)
                   | ((uint32_t) in[i + 1] << 8)
                   | ((uint32_t) in[i + 2]);
        out[j++] = table[(v >> 18) & 0x3F];
        out[j++] = table[(v >> 12) & 0x3F];
        out[j++] = table[(v >> 6) & 0x3F];
        out[j++] = table[v & 0x3F];
    }
    out[j] = '\0';
}

int64_t
sc_p2p_current_epoch(int64_t unix_sec) {
    int64_t q = unix_sec / SC_P2P_RPI_ROTATION_SECONDS;
    int64_t r = unix_sec % SC_P2P_RPI_ROTATION_SECONDS;
    return r < 0 ? q - 1 : q;
}

bool
sc_p2p_compute_rpi(const uint8_t ble_key[SC_P2P_KEY_LEN], int64_t epoch,
                   uint8_t out_rpi[SC_P2P_RPI_LEN]) {
    if (!ble_key || !out_rpi) {
        return false;
    }
    uint8_t msg[sizeof(DOMAIN_RPI) - 1 + 8];
    size_t dom_len = sizeof(DOMAIN_RPI) - 1;
    memcpy(msg, DOMAIN_RPI, dom_len);
    write_be64(msg + dom_len, (uint64_t) epoch);

    uint8_t mac[32];
    bool ok = hmac_sha256(ble_key, SC_P2P_KEY_LEN, msg, sizeof(msg), mac);
    OPENSSL_cleanse(msg, sizeof(msg));
    if (!ok) {
        return false;
    }
    memcpy(out_rpi, mac, SC_P2P_RPI_LEN);
    OPENSSL_cleanse(mac, sizeof(mac));
    return true;
}

bool
sc_p2p_match_rpi(const uint8_t ble_key[SC_P2P_KEY_LEN],
                 const uint8_t rpi[SC_P2P_RPI_LEN], int64_t unix_sec) {
    if (!ble_key || !rpi) {
        return false;
    }
    int64_t epoch = sc_p2p_current_epoch(unix_sec);
    bool matched = false;
    uint8_t candidate[SC_P2P_RPI_LEN];
    for (int64_t delta = -1; delta <= 1; ++delta) {
        if (sc_p2p_compute_rpi(ble_key, epoch + delta, candidate)
                && CRYPTO_memcmp(candidate, rpi, SC_P2P_RPI_LEN) == 0) {
            matched = true;
        }
    }
    OPENSSL_cleanse(candidate, sizeof(candidate));
    return matched;
}

bool
sc_p2p_parse_challenge(const uint8_t payload[SC_P2P_CHALLENGE_PAYLOAD_LEN],
                       uint8_t out_challenge[SC_P2P_CHALLENGE_LEN],
                       uint64_t *out_last_counter) {
    if (!payload || !out_challenge || !out_last_counter) {
        return false;
    }
    memcpy(out_challenge, payload, SC_P2P_CHALLENGE_LEN);
    *out_last_counter = read_be64(payload + SC_P2P_CHALLENGE_LEN);
    return true;
}

bool
sc_p2p_sign_command(const uint8_t ble_key[SC_P2P_KEY_LEN],
                    uint8_t opcode, uint64_t counter,
                    const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                    const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                    uint8_t out_cmd[SC_P2P_COMMAND_PAYLOAD_LEN]) {
    if (!ble_key || !challenge || !client_nonce || !out_cmd
            || counter == 0 || counter > (uint64_t) INT64_MAX) {
        return false;
    }
    size_t dom_len = sizeof(DOMAIN_CMD) - 1;
    uint8_t mac_input[sizeof(DOMAIN_CMD) - 1 + 1 + 1 + 8
                      + SC_P2P_CHALLENGE_LEN + SC_P2P_NONCE_LEN];
    uint8_t *p = mac_input;
    memcpy(p, DOMAIN_CMD, dom_len);
    p += dom_len;
    *p++ = SC_P2P_PROTOCOL_VERSION;
    *p++ = opcode;
    write_be64(p, counter);
    p += 8;
    memcpy(p, challenge, SC_P2P_CHALLENGE_LEN);
    p += SC_P2P_CHALLENGE_LEN;
    memcpy(p, client_nonce, SC_P2P_NONCE_LEN);

    uint8_t mac[32];
    bool ok = hmac_sha256(ble_key, SC_P2P_KEY_LEN,
                          mac_input, sizeof(mac_input), mac);
    OPENSSL_cleanse(mac_input, sizeof(mac_input));
    if (!ok) {
        return false;
    }

    uint8_t *q = out_cmd;
    *q++ = SC_P2P_PROTOCOL_VERSION;
    *q++ = opcode;
    write_be64(q, counter);
    q += 8;
    memcpy(q, client_nonce, SC_P2P_NONCE_LEN);
    q += SC_P2P_NONCE_LEN;
    memcpy(q, mac, 32);
    OPENSSL_cleanse(mac, sizeof(mac));
    return true;
}

bool
sc_p2p_verify_response(const uint8_t ble_key[SC_P2P_KEY_LEN],
                       const uint8_t payload[SC_P2P_RESPONSE_PAYLOAD_LEN],
                       const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                       const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                       struct sc_p2p_response *out) {
    if (!ble_key || !payload || !challenge || !client_nonce || !out) {
        return false;
    }
    size_t dom_len = sizeof(DOMAIN_RSP) - 1;
    uint8_t mac_input[sizeof(DOMAIN_RSP) - 1 + SC_P2P_RESPONSE_HEADER_LEN
                      + SC_P2P_CHALLENGE_LEN + SC_P2P_NONCE_LEN];
    uint8_t *p = mac_input;
    memcpy(p, DOMAIN_RSP, dom_len);
    p += dom_len;
    memcpy(p, payload, SC_P2P_RESPONSE_HEADER_LEN);
    p += SC_P2P_RESPONSE_HEADER_LEN;
    memcpy(p, challenge, SC_P2P_CHALLENGE_LEN);
    p += SC_P2P_CHALLENGE_LEN;
    memcpy(p, client_nonce, SC_P2P_NONCE_LEN);

    uint8_t expected[32];
    bool ok = hmac_sha256(ble_key, SC_P2P_KEY_LEN,
                          mac_input, sizeof(mac_input), expected);
    OPENSSL_cleanse(mac_input, sizeof(mac_input));
    if (!ok) {
        return false;
    }

    int eq = CRYPTO_memcmp(expected, payload + SC_P2P_RESPONSE_HEADER_LEN, 32);
    OPENSSL_cleanse(expected, sizeof(expected));
    if (eq != 0) {
        return false;
    }

    if (payload[0] != SC_P2P_PROTOCOL_VERSION) {
        return false;
    }
    out->status = payload[1];
    out->ipv4 = read_be32(payload + 2);
    out->tls_port = read_be16(payload + 6);
    out->band = payload[8];
    out->error_code = payload[9];
    return true;
}

const char *
sc_p2p_error_string(uint8_t error_code) {
    switch (error_code) {
        case SC_P2P_ERR_NONE:
            return "none";
        case SC_P2P_ERR_WIFI_DISABLED:
            return "Wi-Fi is turned off on phone";
        case SC_P2P_ERR_P2P_UNSUPPORTED:
            return "Wi-Fi Direct unsupported on phone";
        case SC_P2P_ERR_P2P_BUSY:
            return "Wi-Fi Direct subsystem busy on phone";
        case SC_P2P_ERR_P2P_DRIVER:
            return "Android Wi-Fi Direct driver rejected group creation";
        case SC_P2P_ERR_NO_PERMISSION:
            return "Missing Nearby Wi-Fi / Location permission on phone";
        case SC_P2P_ERR_INVALID_CONFIG:
            return "Android rejected WifiP2pConfig parameters";
        case SC_P2P_ERR_TIMEOUT:
            return "Android WifiP2pManager.createGroup timed out";
        case SC_P2P_ERR_NO_CHANNEL:
            return "Android WifiP2pManager channel unavailable";
        case SC_P2P_ERR_GROUP_NOT_FORMED:
            return "Wi-Fi Direct group did not finish forming";
        case SC_P2P_ERR_HOTSPOT_ACTIVE:
            return "Wi-Fi Hotspot is active on phone (turn off Hotspot for Wi-Fi Direct, or use --tls over Hotspot)";
        default:
            return "unknown P2P error";
    }
}

bool
sc_p2p_derive_credentials(const uint8_t ble_key[SC_P2P_KEY_LEN],
                          const uint8_t challenge[SC_P2P_CHALLENGE_LEN],
                          const uint8_t client_nonce[SC_P2P_NONCE_LEN],
                          uint64_t counter,
                          struct sc_p2p_credentials *out) {
    if (!ble_key || !challenge || !client_nonce || !out
            || counter == 0 || counter > (uint64_t) INT64_MAX) {
        return false;
    }
    uint8_t salt[SC_P2P_CHALLENGE_LEN + SC_P2P_NONCE_LEN];
    memcpy(salt, challenge, SC_P2P_CHALLENGE_LEN);
    memcpy(salt + SC_P2P_CHALLENGE_LEN, client_nonce, SC_P2P_NONCE_LEN);

    uint8_t prk[32];
    if (!hmac_sha256(salt, sizeof(salt), ble_key, SC_P2P_KEY_LEN, prk)) {
        OPENSSL_cleanse(salt, sizeof(salt));
        return false;
    }
    OPENSSL_cleanse(salt, sizeof(salt));

    size_t dom_len = sizeof(DOMAIN_CRED) - 1;
    uint8_t info[sizeof(DOMAIN_CRED) - 1 + 8 + 1];
    memcpy(info, DOMAIN_CRED, dom_len);
    write_be64(info + dom_len, counter);
    info[dom_len + 8] = 0x01;

    uint8_t okm[32];
    bool ok = hmac_sha256(prk, sizeof(prk), info, sizeof(info), okm);
    OPENSSL_cleanse(prk, sizeof(prk));
    OPENSSL_cleanse(info, sizeof(info));
    if (!ok) {
        return false;
    }

    static const char digits[] = "0123456789abcdef";
    memcpy(out->ssid, "DIRECT-SM-", 10);
    for (size_t i = 0; i < 6; ++i) {
        out->ssid[10 + i * 2] = digits[okm[i] >> 4];
        out->ssid[10 + i * 2 + 1] = digits[okm[i] & 0x0F];
    }
    out->ssid[SC_P2P_SSID_LEN] = '\0';

    base64url_encode_18(okm + 6, out->passphrase);
    OPENSSL_cleanse(okm, sizeof(okm));
    return true;
}

bool
sc_p2p_load_ble_key(const char *path, uint8_t out_key[SC_P2P_KEY_LEN]) {
    if (!path || !out_key) {
        return false;
    }
    FILE *f = fopen(path, "r");
    if (!f) {
        return false;
    }
    char buf[128];
    char *line = fgets(buf, sizeof(buf), f);
    fclose(f);
    if (!line) {
        return false;
    }
    bool ok = sc_tls_parse_fingerprint(line, out_key);
    OPENSSL_cleanse(buf, sizeof(buf));
    return ok;
}

uint64_t
sc_p2p_next_counter(const char *counter_path, uint64_t server_floor) {
    uint64_t local = 0;
    if (counter_path) {
        FILE *f = fopen(counter_path, "r");
        if (f) {
            char buf[64];
            if (fgets(buf, sizeof(buf), f)) {
                const char *p = buf;
                while (*p && isspace((unsigned char) *p)) {
                    ++p;
                }
                if (isdigit((unsigned char) *p)) {
                    errno = 0;
                    char *end = NULL;
                    unsigned long long v = strtoull(p, &end, 10);
                    if (errno == 0 && end != p
                            && (*end == '\0' || isspace((unsigned char) *end))
                            && v <= (unsigned long long) INT64_MAX) {
                        local = (uint64_t) v;
                    }
                }
            }
            fclose(f);
        }
    }

    uint64_t base = local > server_floor ? local : server_floor;
    // Signed 64-bit counter on Android (Java Long) must remain <= INT64_MAX
    if (base >= (uint64_t) INT64_MAX) {
        return 0;
    }
    uint64_t next = base + 1;
    if (counter_path) {
        char out[32];
        int n = snprintf(out, sizeof(out), "%" PRIu64 "\n", next);
        if (n > 0) {
            size_t tmp_cap = strlen(counter_path) + 32;
            char *tmp_path = malloc(tmp_cap);
            bool written = false;
            if (tmp_path) {
                int tn = snprintf(tmp_path, tmp_cap, "%s.%d.tmp",
                                  counter_path, (int) getpid());
                if (tn > 0 && (size_t) tn < tmp_cap) {
                    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
                    if (fd >= 0) {
                        ssize_t w = write(fd, out, (size_t) n);
                        fsync(fd);
                        close(fd);
                        if (w == n && rename(tmp_path, counter_path) == 0) {
                            written = true;
                        } else {
                            unlink(tmp_path);
                        }
                    }
                }
                free(tmp_path);
            }
            if (!written) {
                int fd = open(counter_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
                if (fd >= 0) {
                    ssize_t w = write(fd, out, (size_t) n);
                    (void) w;
                    close(fd);
                }
            }
        }
    }
    return next;
}

bool
sc_p2p_random_nonce(uint8_t out_nonce[SC_P2P_NONCE_LEN]) {
    if (!out_nonce) {
        return false;
    }
    return RAND_bytes(out_nonce, SC_P2P_NONCE_LEN) == 1;
}
