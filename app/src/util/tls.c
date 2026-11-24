#include "tls.h"

#include <assert.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <openssl/crypto.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

#include "util/log.h"
#include "util/net.h"
#include "util/net_intr.h"

struct sc_tls_ctx {
    SSL_CTX *ssl_ctx;
    uint8_t server_pin[SC_TLS_FINGERPRINT_LEN];
};

struct sc_tls_conn {
    SSL *ssl;
    SSL_CTX *ssl_ctx; // held reference
    int fd;
    int wake_pipe[2];
    pthread_mutex_t mutex;
    atomic_bool interrupted;
};

static int
hex_digit(char c) {
    if (c >= '0' && c <= '9') {
        return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
        return 10 + (c - 'a');
    }
    if (c >= 'A' && c <= 'F') {
        return 10 + (c - 'A');
    }
    return -1;
}

bool
sc_tls_parse_fingerprint(const char *hex, uint8_t out[SC_TLS_FINGERPRINT_LEN]) {
    if (!hex) {
        return false;
    }

    size_t nibbles = 0;
    uint8_t cur = 0;
    for (const char *p = hex; *p != '\0'; ++p) {
        if (*p == ':' || isspace((unsigned char) *p)) {
            continue;
        }
        int d = hex_digit(*p);
        if (d < 0) {
            return false;
        }
        if (nibbles >= SC_TLS_FINGERPRINT_LEN * 2) {
            return false;
        }
        if ((nibbles & 1) == 0) {
            cur = (uint8_t) (d << 4);
        } else {
            out[nibbles >> 1] = (uint8_t) (cur | d);
        }
        ++nibbles;
    }

    return nibbles == SC_TLS_FINGERPRINT_LEN * 2;
}

void
sc_tls_format_fingerprint(const uint8_t fp[SC_TLS_FINGERPRINT_LEN],
                          char out[SC_TLS_FINGERPRINT_LEN * 2 + 1]) {
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < SC_TLS_FINGERPRINT_LEN; ++i) {
        out[i * 2] = digits[fp[i] >> 4];
        out[i * 2 + 1] = digits[fp[i] & 0x0F];
    }
    out[SC_TLS_FINGERPRINT_LEN * 2] = '\0';
}

static char *
trim_inplace(char *s) {
    while (*s && isspace((unsigned char) *s)) {
        ++s;
    }
    size_t n = strlen(s);
    while (n > 0 && isspace((unsigned char) s[n - 1])) {
        s[--n] = '\0';
    }
    return s;
}

static char *
expand_tilde(const char *path) {
    if (!path) {
        return NULL;
    }
    if (path[0] == '~' && (path[1] == '/' || path[1] == '\0')) {
        const char *home = getenv("HOME");
        if (home) {
            char *out = NULL;
            if (asprintf(&out, "%s%s", home, path + 1) != -1) {
                return out;
            }
        }
    }
    return strdup(path);
}

bool
sc_tls_config_load(const char *path, struct sc_tls_config *out) {
    memset(out, 0, sizeof(*out));
    out->port = SC_TLS_DEFAULT_PORT;

    char *owned_path = NULL;
    if (!path) {
        const char *home = getenv("HOME");
        if (!home) {
            return false;
        }
        if (asprintf(&owned_path, "%s/.config/scrcpy-tls/config", home) == -1) {
            return false;
        }
        path = owned_path;
    }

    FILE *f = fopen(path, "r");
    free(owned_path);
    if (!f) {
        return false;
    }

    char line[1024];
    while (fgets(line, sizeof(line), f)) {
        char *s = trim_inplace(line);
        if (*s == '\0' || *s == '#') {
            continue;
        }
        char *eq = strchr(s, '=');
        if (!eq) {
            continue;
        }
        *eq = '\0';
        char *key = trim_inplace(s);
        char *val = trim_inplace(eq + 1);
        if (*val == '\0') {
            continue;
        }

        if (!strcmp(key, "host")) {
            free(out->host);
            out->host = strdup(val);
        } else if (!strcmp(key, "mdns_name")) {
            free(out->mdns_name);
            out->mdns_name = strdup(val);
        } else if (!strcmp(key, "port")) {
            char *end = NULL;
            long p = strtol(val, &end, 10);
            if (end && *end == '\0' && p >= 1 && p <= 65535) {
                out->port = (uint16_t) p;
            }
        } else if (!strcmp(key, "pin") || !strcmp(key, "server_pin")) {
            free(out->pin);
            out->pin = strdup(val);
        } else if (!strcmp(key, "cert")) {
            free(out->cert_path);
            out->cert_path = expand_tilde(val);
        } else if (!strcmp(key, "key")) {
            free(out->key_path);
            out->key_path = expand_tilde(val);
        } else if (!strcmp(key, "keychain_service")) {
            free(out->keychain_service);
            out->keychain_service = strdup(val);
        } else if (!strcmp(key, "keychain_account")) {
            free(out->keychain_account);
            out->keychain_account = strdup(val);
        } else if (!strcmp(key, "ble_key")) {
            free(out->ble_key_path);
            out->ble_key_path = expand_tilde(val);
        } else if (!strcmp(key, "cloud_backend")) {
            free(out->cloud_backend);
            out->cloud_backend = strdup(val);
        } else if (!strcmp(key, "cloud_user_id") || !strcmp(key, "user_id")) {
            free(out->cloud_user_id);
            out->cloud_user_id = strdup(val);
        }
    }

    fclose(f);
    return true;
}

void
sc_tls_config_destroy(struct sc_tls_config *cfg) {
    free(cfg->host);
    free(cfg->mdns_name);
    free(cfg->pin);
    free(cfg->cert_path);
    free(cfg->key_path);
    free(cfg->keychain_service);
    free(cfg->keychain_account);
    free(cfg->ble_key_path);
    free(cfg->cloud_backend);
    free(cfg->cloud_user_id);
    memset(cfg, 0, sizeof(*cfg));
}

static void
log_openssl_errors(const char *prefix) {
    unsigned long err;
    bool printed = false;
    while ((err = ERR_get_error()) != 0) {
        char buf[256];
        ERR_error_string_n(err, buf, sizeof(buf));
        LOGE("%s: %s", prefix, buf);
        printed = true;
    }
    if (!printed) {
        LOGE("%s", prefix);
    }
}

static int
key_password_cb(char *buf, int size, int rwflag, void *userdata) {
    (void) rwflag;
    const char *pass = userdata;
    if (!pass) {
        return 0;
    }
    size_t len = strlen(pass);
    if (len >= (size_t) size) {
        return 0;
    }
    memcpy(buf, pass, len);
    return (int) len;
}

struct sc_tls_ctx *
sc_tls_ctx_create(const char *cert_path, const char *key_path,
                  const char *key_passphrase,
                  const uint8_t server_pin[SC_TLS_FINGERPRINT_LEN]) {
    if (!cert_path || !key_path || !server_pin) {
        LOGE("TLS context requires cert, key, and pinned server fingerprint");
        return NULL;
    }

    struct sc_tls_ctx *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) {
        LOG_OOM();
        return NULL;
    }
    memcpy(ctx->server_pin, server_pin, SC_TLS_FINGERPRINT_LEN);

    SSL_CTX *ssl_ctx = SSL_CTX_new(TLS_client_method());
    if (!ssl_ctx) {
        log_openssl_errors("SSL_CTX_new failed");
        free(ctx);
        return NULL;
    }

    if (SSL_CTX_set_min_proto_version(ssl_ctx, TLS1_3_VERSION) != 1 ||
        SSL_CTX_set_max_proto_version(ssl_ctx, TLS1_3_VERSION) != 1) {
        log_openssl_errors("Failed to require TLS 1.3");
        SSL_CTX_free(ssl_ctx);
        free(ctx);
        return NULL;
    }

    // We verify the server strictly by SPKI SHA-256 pin immediately after
    // SSL_connect() completes, ignoring CA chains completely.
    SSL_CTX_set_verify(ssl_ctx, SSL_VERIFY_NONE, NULL);
    SSL_CTX_set_mode(ssl_ctx,
                     SSL_MODE_ENABLE_PARTIAL_WRITE
                     | SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER
                     | SSL_MODE_AUTO_RETRY);

    if (SSL_CTX_use_certificate_file(ssl_ctx, cert_path,
                                     SSL_FILETYPE_PEM) != 1) {
        log_openssl_errors("Failed to load TLS client certificate");
        SSL_CTX_free(ssl_ctx);
        free(ctx);
        return NULL;
    }

    if (key_passphrase && key_passphrase[0] != '\0') {
        SSL_CTX_set_default_passwd_cb(ssl_ctx, key_password_cb);
        SSL_CTX_set_default_passwd_cb_userdata(ssl_ctx, (void *) key_passphrase);
    }

    int key_ok = SSL_CTX_use_PrivateKey_file(ssl_ctx, key_path,
                                             SSL_FILETYPE_PEM);
    SSL_CTX_set_default_passwd_cb(ssl_ctx, NULL);
    SSL_CTX_set_default_passwd_cb_userdata(ssl_ctx, NULL);

    if (key_ok != 1) {
        log_openssl_errors("Failed to load TLS client private key");
        SSL_CTX_free(ssl_ctx);
        free(ctx);
        return NULL;
    }

    if (SSL_CTX_check_private_key(ssl_ctx) != 1) {
        log_openssl_errors("TLS client private key does not match certificate");
        SSL_CTX_free(ssl_ctx);
        free(ctx);
        return NULL;
    }

    ctx->ssl_ctx = ssl_ctx;
    return ctx;
}

void
sc_tls_ctx_destroy(struct sc_tls_ctx *ctx) {
    if (!ctx) {
        return;
    }
    SSL_CTX_free(ctx->ssl_ctx);
    OPENSSL_cleanse(ctx->server_pin, sizeof(ctx->server_pin));
    free(ctx);
}

static int64_t
now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static bool
set_nonblock_cloexec(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags == -1 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) == -1) {
        return false;
    }
    int fdflags = fcntl(fd, F_GETFD, 0);
    if (fdflags == -1 || fcntl(fd, F_SETFD, fdflags | FD_CLOEXEC) == -1) {
        return false;
    }
    return true;
}

static int
wait_io(struct sc_tls_conn *conn, short events, int timeout_ms) {
    struct pollfd pfds[2];
    pfds[0].fd = conn->fd;
    pfds[0].events = events;
    pfds[0].revents = 0;
    pfds[1].fd = conn->wake_pipe[0];
    pfds[1].events = POLLIN;
    pfds[1].revents = 0;

    int ret;
    do {
        ret = poll(pfds, 2, timeout_ms);
    } while (ret == -1 && errno == EINTR);

    if (ret <= 0) {
        return ret; // 0 = timeout, -1 = error
    }
    if ((pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) ||
        atomic_load(&conn->interrupted)) {
        return -2; // interrupted
    }
    return 1;
}

static bool
verify_server_spki_pin(SSL *ssl,
                       const uint8_t expected_pin[SC_TLS_FINGERPRINT_LEN]) {
    if (SSL_version(ssl) != TLS1_3_VERSION) {
        LOGE("TLS peer did not negotiate TLS 1.3");
        return false;
    }

    X509 *cert = SSL_get1_peer_certificate(ssl);
    if (!cert) {
        LOGE("TLS server presented no certificate");
        return false;
    }

    const X509_PUBKEY *pubkey = X509_get_X509_PUBKEY(cert);
    if (!pubkey) {
        X509_free(cert);
        LOGE("TLS server certificate has no public key");
        return false;
    }

    unsigned char *der = NULL;
    int der_len = i2d_X509_PUBKEY(pubkey, &der);
    if (der_len <= 0 || !der) {
        X509_free(cert);
        LOGE("Failed to encode server SPKI");
        return false;
    }

    uint8_t actual[SC_TLS_FINGERPRINT_LEN];
    unsigned int actual_len = 0;
    int ok = EVP_Digest(der, (size_t) der_len, actual, &actual_len,
                        EVP_sha256(), NULL);
    OPENSSL_free(der);
    X509_free(cert);

    if (ok != 1 || actual_len != SC_TLS_FINGERPRINT_LEN) {
        LOGE("Failed to compute SHA-256 of server SPKI");
        return false;
    }

    if (CRYPTO_memcmp(actual, expected_pin, SC_TLS_FINGERPRINT_LEN) != 0) {
        char expected_hex[SC_TLS_FINGERPRINT_LEN * 2 + 1];
        char actual_hex[SC_TLS_FINGERPRINT_LEN * 2 + 1];
        sc_tls_format_fingerprint(expected_pin, expected_hex);
        sc_tls_format_fingerprint(actual, actual_hex);
        LOGE("TLS server pin mismatch! expected=%s actual=%s",
             expected_hex, actual_hex);
        return false;
    }

    return true;
}

struct sc_tls_conn *
sc_tls_conn_create(int raw_fd, struct sc_tls_ctx *ctx) {
    assert(raw_fd >= 0);
    assert(ctx && ctx->ssl_ctx);

    int nosigpipe = 1;
    setsockopt(raw_fd, SOL_SOCKET, SO_NOSIGPIPE, &nosigpipe, sizeof(nosigpipe));

    int flags = fcntl(raw_fd, F_GETFL, 0);
    if (flags == -1 || fcntl(raw_fd, F_SETFL, flags | O_NONBLOCK) == -1) {
        LOGE("Failed to set TLS socket non-blocking");
        return NULL;
    }

    struct sc_tls_conn *conn = calloc(1, sizeof(*conn));
    if (!conn) {
        LOG_OOM();
        return NULL;
    }
    conn->fd = raw_fd;
    conn->wake_pipe[0] = -1;
    conn->wake_pipe[1] = -1;
    atomic_init(&conn->interrupted, false);

    if (pipe(conn->wake_pipe) != 0 ||
        !set_nonblock_cloexec(conn->wake_pipe[0]) ||
        !set_nonblock_cloexec(conn->wake_pipe[1])) {
        LOGE("Failed to create TLS wake pipe");
        if (conn->wake_pipe[0] >= 0) {
            close(conn->wake_pipe[0]);
        }
        if (conn->wake_pipe[1] >= 0) {
            close(conn->wake_pipe[1]);
        }
        free(conn);
        return NULL;
    }

    if (pthread_mutex_init(&conn->mutex, NULL) != 0) {
        close(conn->wake_pipe[0]);
        close(conn->wake_pipe[1]);
        free(conn);
        return NULL;
    }

    SSL_CTX_up_ref(ctx->ssl_ctx);
    conn->ssl_ctx = ctx->ssl_ctx;
    conn->ssl = SSL_new(ctx->ssl_ctx);
    if (!conn->ssl) {
        log_openssl_errors("SSL_new failed");
        sc_tls_destroy(conn);
        return NULL;
    }

    if (SSL_set_fd(conn->ssl, raw_fd) != 1) {
        log_openssl_errors("SSL_set_fd failed");
        sc_tls_destroy(conn);
        return NULL;
    }

    return conn;
}

bool
sc_tls_conn_handshake(struct sc_tls_conn *conn, struct sc_tls_ctx *ctx,
                      int timeout_ms) {
    assert(conn && conn->ssl && ctx);

    int64_t deadline = timeout_ms > 0 ? now_ms() + timeout_ms : 0;
    for (;;) {
        if (atomic_load(&conn->interrupted)) {
            return false;
        }

        ERR_clear_error();
        int r = SSL_connect(conn->ssl);
        if (r == 1) {
            break;
        }

        int err = SSL_get_error(conn->ssl, r);
        short ev = 0;
        if (err == SSL_ERROR_WANT_READ) {
            ev = POLLIN;
        } else if (err == SSL_ERROR_WANT_WRITE) {
            ev = POLLOUT;
        } else {
            log_openssl_errors("TLS 1.3 handshake failed");
            return false;
        }

        int wait_ms = -1;
        if (deadline > 0) {
            int64_t left = deadline - now_ms();
            if (left <= 0) {
                LOGE("TLS 1.3 handshake timed out");
                return false;
            }
            wait_ms = left > INT_MAX ? INT_MAX : (int) left;
        }

        int w = wait_io(conn, ev, wait_ms);
        if (w == 0) {
            LOGE("TLS 1.3 handshake timed out");
            return false;
        }
        if (w < 0) {
            return false;
        }
    }

    // Verify pinned SPKI SHA-256 BEFORE exchanging any application bytes
    return verify_server_spki_pin(conn->ssl, ctx->server_pin);
}

struct sc_tls_conn *
sc_tls_connect(int raw_fd, struct sc_tls_ctx *ctx, int timeout_ms) {
    struct sc_tls_conn *conn = sc_tls_conn_create(raw_fd, ctx);
    if (!conn) {
        return NULL;
    }
    if (!sc_tls_conn_handshake(conn, ctx, timeout_ms)) {
        sc_tls_destroy(conn);
        return NULL;
    }
    return conn;
}

ssize_t
sc_tls_recv(struct sc_tls_conn *conn, void *buf, size_t len) {
    if (len == 0) {
        return 0;
    }
    int to_read = len > INT_MAX ? INT_MAX : (int) len;

    for (;;) {
        if (atomic_load(&conn->interrupted)) {
            return -1;
        }

        pthread_mutex_lock(&conn->mutex);
        ERR_clear_error();
        int r = SSL_read(conn->ssl, buf, to_read);
        int err = r > 0 ? SSL_ERROR_NONE : SSL_get_error(conn->ssl, r);
        pthread_mutex_unlock(&conn->mutex);

        if (r > 0) {
            return r;
        }
        if (err == SSL_ERROR_ZERO_RETURN) {
            return 0;
        }
        if (err == SSL_ERROR_WANT_READ || err == SSL_ERROR_WANT_WRITE) {
            short ev = (err == SSL_ERROR_WANT_READ) ? POLLIN : POLLOUT;
            int w = wait_io(conn, ev, -1);
            if (w <= 0) {
                return -1;
            }
            continue;
        }
        return -1;
    }
}

ssize_t
sc_tls_recv_all(struct sc_tls_conn *conn, void *buf, size_t len) {
    size_t received = 0;
    uint8_t *p = buf;
    while (received < len) {
        ssize_t r = sc_tls_recv(conn, p + received, len - received);
        if (r < 0) {
            return received ? (ssize_t) received : -1;
        }
        if (r == 0) {
            return (ssize_t) received;
        }
        received += (size_t) r;
    }
    return (ssize_t) received;
}

ssize_t
sc_tls_send(struct sc_tls_conn *conn, const void *buf, size_t len) {
    if (len == 0) {
        return 0;
    }
    int to_write = len > INT_MAX ? INT_MAX : (int) len;

    for (;;) {
        if (atomic_load(&conn->interrupted)) {
            return -1;
        }

        pthread_mutex_lock(&conn->mutex);
        ERR_clear_error();
        int w = SSL_write(conn->ssl, buf, to_write);
        int err = w > 0 ? SSL_ERROR_NONE : SSL_get_error(conn->ssl, w);
        pthread_mutex_unlock(&conn->mutex);

        if (w > 0) {
            return w;
        }
        if (err == SSL_ERROR_WANT_READ || err == SSL_ERROR_WANT_WRITE) {
            short ev = (err == SSL_ERROR_WANT_READ) ? POLLIN : POLLOUT;
            int pr = wait_io(conn, ev, -1);
            if (pr <= 0) {
                return -1;
            }
            continue;
        }
        return -1;
    }
}

void
sc_tls_interrupt(struct sc_tls_conn *conn) {
    if (!conn) {
        return;
    }
    atomic_store(&conn->interrupted, true);
    uint8_t b = 1;
    ssize_t ignored = write(conn->wake_pipe[1], &b, 1);
    (void) ignored;
}

void
sc_tls_destroy(struct sc_tls_conn *conn) {
    if (!conn) {
        return;
    }
    if (conn->ssl) {
        // Best-effort non-blocking close_notify
        SSL_shutdown(conn->ssl);
        SSL_free(conn->ssl);
    }
    if (conn->ssl_ctx) {
        SSL_CTX_free(conn->ssl_ctx);
    }
    if (conn->wake_pipe[0] >= 0) {
        close(conn->wake_pipe[0]);
    }
    if (conn->wake_pipe[1] >= 0) {
        close(conn->wake_pipe[1]);
    }
    pthread_mutex_destroy(&conn->mutex);
    free(conn);
}

sc_socket
sc_tls_connect_stream(struct sc_intr *intr, uint32_t addr, uint16_t port,
                      struct sc_tls_ctx *ctx, uint8_t role, int timeout_ms) {
    sc_socket sock = net_socket();
    if (sock == SC_SOCKET_NONE) {
        return SC_SOCKET_NONE;
    }

    net_set_tcp_nodelay(sock, true);

    int conn_timeout = timeout_ms > 0 ? timeout_ms : 1500;
    if (!net_connect_intr_timeout(intr, sock, addr, port, conn_timeout)) {
        net_close(sock);
        return SC_SOCKET_NONE;
    }

    if (!net_upgrade_tls_intr(intr, sock, ctx, SC_TLS_HANDSHAKE_TIMEOUT_MS)) {
        net_close(sock);
        return SC_SOCKET_NONE;
    }

    if (net_send_all_intr(intr, sock, &role, 1) != 1) {
        LOGE("Failed to send TLS stream role %u", (unsigned) role);
        net_close(sock);
        return SC_SOCKET_NONE;
    }

    return sock;
}
