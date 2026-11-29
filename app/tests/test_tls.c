#include "common.h"

#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

#include "util/net.h"
#include "util/tls.h"

static void
test_parse_fingerprint(void) {
    uint8_t out[SC_TLS_FINGERPRINT_LEN];
    const char *valid =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    assert(sc_tls_parse_fingerprint(valid, out));
    assert(out[0] == 0x01 && out[1] == 0x23 && out[31] == 0xef);

    char formatted[SC_TLS_FINGERPRINT_LEN * 2 + 1];
    sc_tls_format_fingerprint(out, formatted);
    assert(strcmp(formatted, valid) == 0);

    // Colon-separated uppercase
    const char *colons =
        "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:"
        "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF";
    uint8_t out2[SC_TLS_FINGERPRINT_LEN];
    assert(sc_tls_parse_fingerprint(colons, out2));
    assert(memcmp(out, out2, SC_TLS_FINGERPRINT_LEN) == 0);

    // Invalid cases
    assert(!sc_tls_parse_fingerprint(NULL, out));
    assert(!sc_tls_parse_fingerprint("", out));
    assert(!sc_tls_parse_fingerprint("0123", out));
    assert(!sc_tls_parse_fingerprint(
        "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
        out));
}

static void
generate_self_signed(const char *cert_path, const char *key_path,
                     uint8_t spki_out[SC_TLS_FINGERPRINT_LEN]) {
    EVP_PKEY *pkey = EVP_EC_gen("P-256");
    assert(pkey != NULL);

    X509 *x509 = X509_new();
    assert(x509 != NULL);
    assert(X509_set_version(x509, 2) == 1);
    assert(ASN1_INTEGER_set(X509_get_serialNumber(x509), 1) == 1);
    X509_gmtime_adj(X509_getm_notBefore(x509), 0);
    X509_gmtime_adj(X509_getm_notAfter(x509), 86400);
    assert(X509_set_pubkey(x509, pkey) == 1);

    X509_NAME *name = X509_NAME_new();
    assert(name != NULL);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC,
                               (const unsigned char *) "test", -1, -1, 0);
    assert(X509_set_subject_name(x509, name) == 1);
    assert(X509_set_issuer_name(x509, name) == 1);
    X509_NAME_free(name);
    assert(X509_sign(x509, pkey, EVP_sha256()) > 0);

    FILE *kf = fopen(key_path, "wb");
    assert(kf != NULL);
    assert(PEM_write_PrivateKey(kf, pkey, NULL, NULL, 0, NULL, NULL) == 1);
    fclose(kf);

    FILE *cf = fopen(cert_path, "wb");
    assert(cf != NULL);
    assert(PEM_write_X509(cf, x509) == 1);
    fclose(cf);

    unsigned char *der = NULL;
    int der_len = i2d_X509_PUBKEY(X509_get_X509_PUBKEY(x509), &der);
    assert(der_len > 0 && der != NULL);
    unsigned int md_len = 0;
    assert(EVP_Digest(der, (size_t) der_len, spki_out, &md_len,
                      EVP_sha256(), NULL) == 1);
    assert(md_len == SC_TLS_FINGERPRINT_LEN);
    OPENSSL_free(der);

    X509_free(x509);
    EVP_PKEY_free(pkey);
}

struct mock_server_args {
    int listen_fd;
    SSL_CTX *ctx;
    bool plaintext;
    bool hold_open;
    bool stall_handshake;
};

static void *
mock_server_thread(void *arg) {
    struct mock_server_args *a = arg;
    int client_fd = accept(a->listen_fd, NULL, NULL);
    if (client_fd < 0) {
        return NULL;
    }

    if (a->stall_handshake) {
        // Hold TCP socket open without speaking TLS until peer closes
        uint8_t drain[64];
        while (recv(client_fd, drain, sizeof(drain), 0) > 0) {
            // discard ClientHello
        }
        close(client_fd);
        return NULL;
    }

    if (a->plaintext) {
        const char *msg = "NOT TLS\r\n";
        ssize_t ignored = send(client_fd, msg, strlen(msg), 0);
        (void) ignored;
        close(client_fd);
        return NULL;
    }

    SSL *ssl = SSL_new(a->ctx);
    SSL_set_fd(ssl, client_fd);
    if (SSL_accept(ssl) == 1) {
        uint8_t buf[16];
        int r = SSL_read(ssl, buf, sizeof(buf));
        if (r > 0 && !a->hold_open) {
            SSL_write(ssl, buf, r);
        }
        SSL_shutdown(ssl);
    }
    SSL_free(ssl);
    close(client_fd);
    return NULL;
}

static void *
interrupt_later_thread(void *arg) {
    sc_socket sock = arg;
    usleep(80000);
    net_interrupt(sock);
    return NULL;
}

static int
listen_loopback(uint16_t *port_out) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(fd >= 0);
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sin.sin_port = 0;
    assert(bind(fd, (struct sockaddr *) &sin, sizeof(sin)) == 0);
    assert(listen(fd, 4) == 0);

    socklen_t len = sizeof(sin);
    assert(getsockname(fd, (struct sockaddr *) &sin, &len) == 0);
    *port_out = ntohs(sin.sin_port);
    return fd;
}

static void
test_tls_pinning_and_roundtrip(void) {
    char tmpdir[] = "/tmp/scrcpy-tls-test-XXXXXX";
    assert(mkdtemp(tmpdir) != NULL);

    char srv_cert[256], srv_key[256], cli_cert[256], cli_key[256];
    snprintf(srv_cert, sizeof(srv_cert), "%s/srv.crt", tmpdir);
    snprintf(srv_key, sizeof(srv_key), "%s/srv.key", tmpdir);
    snprintf(cli_cert, sizeof(cli_cert), "%s/cli.crt", tmpdir);
    snprintf(cli_key, sizeof(cli_key), "%s/cli.key", tmpdir);

    uint8_t srv_pin[SC_TLS_FINGERPRINT_LEN];
    uint8_t cli_pin[SC_TLS_FINGERPRINT_LEN];
    generate_self_signed(srv_cert, srv_key, srv_pin);
    generate_self_signed(cli_cert, cli_key, cli_pin);

    SSL_CTX *srv_ctx = SSL_CTX_new(TLS_server_method());
    assert(srv_ctx != NULL);
    assert(SSL_CTX_set_min_proto_version(srv_ctx, TLS1_3_VERSION) == 1);
    assert(SSL_CTX_use_certificate_file(srv_ctx, srv_cert, SSL_FILETYPE_PEM) == 1);
    assert(SSL_CTX_use_PrivateKey_file(srv_ctx, srv_key, SSL_FILETYPE_PEM) == 1);

    // 1. Valid server pin -> connects and echoes payload
    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct mock_server_args args = { .listen_fd = lfd, .ctx = srv_ctx, .plaintext = false };
    pthread_t th;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    struct sc_tls_ctx *good_ctx = sc_tls_ctx_create(cli_cert, cli_key, NULL, srv_pin);
    assert(good_ctx != NULL);

    sc_socket sock = net_socket();
    assert(sock != SC_SOCKET_NONE);
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    assert(net_upgrade_tls(sock, good_ctx, 3000));

    const char *ping = "hello-mtls";
    assert(net_send_all(sock, ping, strlen(ping)) == (ssize_t) strlen(ping));
    char pong[32] = {0};
    assert(net_recv_all(sock, pong, strlen(ping)) == (ssize_t) strlen(ping));
    assert(strcmp(pong, ping) == 0);

    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);
    sc_tls_ctx_destroy(good_ctx);

    // 2. Wrong server pin -> must be rejected immediately
    uint8_t bad_pin[SC_TLS_FINGERPRINT_LEN];
    memcpy(bad_pin, srv_pin, SC_TLS_FINGERPRINT_LEN);
    bad_pin[0] ^= 0xFF;

    lfd = listen_loopback(&port);
    args.listen_fd = lfd;
    args.plaintext = false;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    struct sc_tls_ctx *bad_ctx = sc_tls_ctx_create(cli_cert, cli_key, NULL, bad_pin);
    assert(bad_ctx != NULL);

    sock = net_socket();
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    assert(!net_upgrade_tls(sock, bad_ctx, 3000));
    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);
    sc_tls_ctx_destroy(bad_ctx);

    // 3. Plaintext server -> must be rejected
    lfd = listen_loopback(&port);
    args.listen_fd = lfd;
    args.plaintext = true;
    args.hold_open = false;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    good_ctx = sc_tls_ctx_create(cli_cert, cli_key, NULL, srv_pin);
    assert(good_ctx != NULL);
    sock = net_socket();
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    assert(!net_upgrade_tls(sock, good_ctx, 3000));
    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);

    // 4. net_interrupt() must unblock a blocking net_recv() on a TLS socket
    lfd = listen_loopback(&port);
    args.listen_fd = lfd;
    args.plaintext = false;
    args.hold_open = true;
    args.stall_handshake = false;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    sock = net_socket();
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    assert(net_upgrade_tls(sock, good_ctx, 3000));

    pthread_t intr_th;
    assert(pthread_create(&intr_th, NULL, interrupt_later_thread, sock) == 0);
    uint8_t dummy_buf[8];
    assert(net_recv(sock, dummy_buf, sizeof(dummy_buf)) == -1);
    pthread_join(intr_th, NULL);
    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);

    // 5. net_interrupt() during an in-flight TLS handshake must wake up
    //    quickly via wake_pipe without waiting for timeout_ms or closing fd
    //    underneath poll()
    lfd = listen_loopback(&port);
    args.listen_fd = lfd;
    args.plaintext = false;
    args.hold_open = false;
    args.stall_handshake = true;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    sock = net_socket();
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    assert(pthread_create(&intr_th, NULL, interrupt_later_thread, sock) == 0);
    assert(!net_upgrade_tls(sock, good_ctx, 5000));
    clock_gettime(CLOCK_MONOTONIC, &t1);
    long elapsed_ms = (t1.tv_sec - t0.tv_sec) * 1000
                    + (t1.tv_nsec - t0.tv_nsec) / 1000000;
    assert(elapsed_ms < 1000);
    pthread_join(intr_th, NULL);
    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);

    // 6. Stale OpenSSL error queue entry must NOT break healthy TLS I/O
    lfd = listen_loopback(&port);
    args.listen_fd = lfd;
    args.plaintext = false;
    args.hold_open = false;
    args.stall_handshake = false;
    assert(pthread_create(&th, NULL, mock_server_thread, &args) == 0);

    sock = net_socket();
    assert(net_connect(sock, IPV4_LOCALHOST, port));
    assert(net_upgrade_tls(sock, good_ctx, 3000));
    // Inject a synthetic stale error into this thread's OpenSSL error queue
    ERR_raise(ERR_LIB_USER, ERR_R_INTERNAL_ERROR);
    const char *msg2 = "stale-err";
    assert(net_send_all(sock, msg2, strlen(msg2)) == (ssize_t) strlen(msg2));
    ERR_raise(ERR_LIB_USER, ERR_R_INTERNAL_ERROR);
    char echo2[32] = {0};
    assert(net_recv_all(sock, echo2, strlen(msg2)) == (ssize_t) strlen(msg2));
    assert(strcmp(echo2, msg2) == 0);
    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);

    sc_tls_ctx_destroy(good_ctx);

    SSL_CTX_free(srv_ctx);
    unlink(srv_cert);
    unlink(srv_key);
    unlink(cli_cert);
    unlink(cli_key);
    rmdir(tmpdir);
}

static void
test_tls_config_mdns_load(void) {
    char tmpfile[] = "/tmp/scrcpy-tls-cfg-XXXXXX";
    int fd = mkstemp(tmpfile);
    assert(fd >= 0);
    FILE *f = fdopen(fd, "w");
    assert(f != NULL);
    fprintf(f, "# comment\n"
               "mdns_name=s-abcdef0123456789\n"
               "host=10.116.97.228\n"
               "port=27183\n"
               "pin=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n");
    fclose(f);

    struct sc_tls_config cfg;
    assert(sc_tls_config_load(tmpfile, &cfg));
    assert(cfg.mdns_name && strcmp(cfg.mdns_name, "s-abcdef0123456789") == 0);
    assert(cfg.host && strcmp(cfg.host, "10.116.97.228") == 0);
    assert(cfg.port == 27183);
    sc_tls_config_destroy(&cfg);
    unlink(tmpfile);
}

static void
test_net_interrupt_preserves_fd_on_closed_peer(void) {
    uint16_t port = 0;
    int lfd = listen_loopback(&port);

    sc_socket sock = net_socket();
    assert(sock != SC_SOCKET_NONE);
    assert(net_connect_timeout(sock, IPV4_LOCALHOST, port, 1000));

    int cfd = accept(lfd, NULL, NULL);
    assert(cfd >= 0);
    close(cfd); // Peer closed: shutdown(SHUT_RDWR) on macOS returns ENOTCONN
    usleep(20000);

    (void) net_interrupt(sock);

    // Underlying raw fd must STILL be open until net_close(sock) (not closed prematurely!)
    int fd = sock->socket;
    assert(fcntl(fd, F_GETFD) != -1);

    // Subsequent net_recv / net_connect_timeout must honor interrupted flag cleanly
    uint8_t b = 0;
    assert(net_recv(sock, &b, 1) == -1);
    assert(net_recv_all(sock, &b, 1) == -1);

    net_close(sock);
    close(lfd);
}

int
main(void) {
    signal(SIGPIPE, SIG_IGN);
    test_parse_fingerprint();
    test_tls_config_mdns_load();
    test_tls_pinning_and_roundtrip();
    test_net_interrupt_preserves_fd_on_closed_peer();
    return 0;
}
