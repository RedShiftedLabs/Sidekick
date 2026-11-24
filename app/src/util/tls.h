#ifndef SC_TLS_H
#define SC_TLS_H

#include "common.h"
#include "net.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#define SC_TLS_FINGERPRINT_LEN 32
#define SC_TLS_DEFAULT_PORT 27183
#define SC_TLS_HANDSHAKE_TIMEOUT_MS 5000

#define SC_TLS_ROLE_VIDEO   0
#define SC_TLS_ROLE_AUDIO   1
#define SC_TLS_ROLE_CONTROL 2

struct sc_tls_ctx;
struct sc_tls_conn;

struct sc_tls_config {
    char *host;
    uint16_t port;
    char *mdns_name;
    char *pin;
    char *cert_path;
    char *key_path;
    char *keychain_service;
    char *keychain_account;
    char *ble_key_path;
    char *cloud_backend;
    char *cloud_user_id;
};

/**
 * Parse a 64-character hex SHA-256 fingerprint (optional ':' separators) into
 * 32 raw bytes.
 */
bool
sc_tls_parse_fingerprint(const char *hex, uint8_t out[SC_TLS_FINGERPRINT_LEN]);

/**
 * Format 32 raw bytes into a 64-character lowercase hex string (null-terminated,
 * out must hold at least 65 bytes).
 */
void
sc_tls_format_fingerprint(const uint8_t fp[SC_TLS_FINGERPRINT_LEN],
                          char out[SC_TLS_FINGERPRINT_LEN * 2 + 1]);

/**
 * Load default TLS configuration from ~/.config/scrcpy-tls/config (or an
 * explicit path if non-NULL). Missing file returns false without error spam.
 */
bool
sc_tls_config_load(const char *path, struct sc_tls_config *out);

void
sc_tls_config_destroy(struct sc_tls_config *cfg);

/**
 * Create a TLS 1.3 client context with mutual authentication and pinned server
 * SPKI SHA-256 fingerprint.
 *
 * key_passphrase may be NULL for unencrypted private keys.
 */
struct sc_tls_ctx *
sc_tls_ctx_create(const char *cert_path, const char *key_path,
                  const char *key_passphrase,
                  const uint8_t server_pin[SC_TLS_FINGERPRINT_LEN]);

void
sc_tls_ctx_destroy(struct sc_tls_ctx *ctx);

/**
 * Allocate and attach a TLS 1.3 connection wrapper to an already-connected
 * TCP fd (before starting the handshake, so sc_tls_interrupt() can safely
 * interrupt an in-flight handshake).
 */
struct sc_tls_conn *
sc_tls_conn_create(int raw_fd, struct sc_tls_ctx *ctx);

/**
 * Perform the TLS 1.3 handshake on a connection created with
 * sc_tls_conn_create() and verify the server's SPKI SHA-256 pin before any
 * application data is exchanged.
 */
bool
sc_tls_conn_handshake(struct sc_tls_conn *conn, struct sc_tls_ctx *ctx,
                      int timeout_ms);

/**
 * Perform a TLS 1.3 handshake on an already-connected TCP fd, verify the
 * server's SPKI SHA-256 pin before any application data is exchanged, and
 * return a thread-safe TLS connection wrapper.
 */
struct sc_tls_conn *
sc_tls_connect(int raw_fd, struct sc_tls_ctx *ctx, int timeout_ms);

ssize_t
sc_tls_recv(struct sc_tls_conn *conn, void *buf, size_t len);

ssize_t
sc_tls_recv_all(struct sc_tls_conn *conn, void *buf, size_t len);

ssize_t
sc_tls_send(struct sc_tls_conn *conn, const void *buf, size_t len);

void
sc_tls_interrupt(struct sc_tls_conn *conn);

void
sc_tls_destroy(struct sc_tls_conn *conn);

struct sc_intr;

sc_socket
sc_tls_connect_stream(struct sc_intr *intr, uint32_t addr, uint16_t port,
                      struct sc_tls_ctx *ctx, uint8_t role, int timeout_ms);

#endif
