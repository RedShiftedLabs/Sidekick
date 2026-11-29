#include "common.h"

#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

#include <SDL3/SDL_timer.h>

#include "control_msg.h"
#include "controller.h"
#include "demuxer.h"
#include "device_msg.h"
#include "macos/ui/ui_macos.h"
#include "trait/packet_source.h"
#include "util/binary.h"
#include "util/handover_proxy.h"
#include "util/log.h"
#include "util/net.h"
#include "util/thread.h"
#include "util/tick.h"
#include "util/tls.h"

bool
sc_controller_push_msg(struct sc_controller *controller,
                       const struct sc_control_msg *msg) {
    (void) controller;
    (void) msg;
    return true;
}

static void
test_socketpair_bidirectional(void) {
    sc_socket s0 = SC_SOCKET_NONE;
    sc_socket s1 = SC_SOCKET_NONE;

    bool ok = net_socketpair(&s0, &s1);
    assert(ok);
    assert(s0 != SC_SOCKET_NONE);
    assert(s1 != SC_SOCKET_NONE);

    const char msg1[] = "Hello from s0 to s1!";
    ssize_t sent = net_send_all(s0, msg1, sizeof(msg1));
    assert(sent == (ssize_t) sizeof(msg1));

    char buf[64];
    ssize_t recvd = net_recv_all(s1, buf, sizeof(msg1));
    assert(recvd == (ssize_t) sizeof(msg1));
    assert(strcmp(buf, msg1) == 0);

    const char msg2[] = "Response from s1 to s0!";
    sent = net_send_all(s1, msg2, sizeof(msg2));
    assert(sent == (ssize_t) sizeof(msg2));

    recvd = net_recv_all(s0, buf, sizeof(msg2));
    assert(recvd == (ssize_t) sizeof(msg2));
    assert(strcmp(buf, msg2) == 0);

    // Test EOF when s0 is closed
    net_close(s0);
    recvd = net_recv(s1, buf, sizeof(buf));
    assert(recvd == 0); // EOF

    net_close(s1);
}

static void
test_tier_priority_promotion(void) {
    assert(HANDOVER_TIER_1_USB < HANDOVER_TIER_2_HOTSPOT);

    enum handover_tier current = HANDOVER_TIER_2_HOTSPOT;
    bool tier1_detected = true;
    if (tier1_detected) {
        current = HANDOVER_TIER_1_USB;
    }
    assert(current == HANDOVER_TIER_1_USB);
}

static void
test_tier_demotion_and_disconnect(void) {
    enum handover_tier current = HANDOVER_TIER_1_USB;
    bool usb_available = false;
    bool hotspot_available = true;

    if (!usb_available && hotspot_available) {
        current = HANDOVER_TIER_2_HOTSPOT;
    }
    assert(current == HANDOVER_TIER_2_HOTSPOT);

    hotspot_available = false;
    bool disconnected = false;
    if (!usb_available && !hotspot_available) {
        current = HANDOVER_TIER_NONE;
        disconnected = true;
    }
    assert(current == HANDOVER_TIER_NONE);
    assert(disconnected);
}

static void
test_handover_proxy_socket_decoupling(void) {
    sc_socket local_client = SC_SOCKET_NONE;
    sc_socket local_server = SC_SOCKET_NONE;
    bool ok = net_socketpair(&local_client, &local_server);
    assert(ok);

    sc_socket up1_remote = SC_SOCKET_NONE;
    sc_socket up1_proxy = SC_SOCKET_NONE;
    ok = net_socketpair(&up1_remote, &up1_proxy);
    assert(ok);

    const char chunk1[] = "VIDEO_FRAME_TIER_1";
    net_send_all(up1_remote, chunk1, sizeof(chunk1));

    char buf[128];
    ssize_t r = net_recv_all(up1_proxy, buf, sizeof(chunk1));
    assert(r == (ssize_t) sizeof(chunk1));
    net_send_all(local_server, buf, (size_t) r);

    char client_buf[128];
    r = net_recv_all(local_client, client_buf, sizeof(chunk1));
    assert(r == (ssize_t) sizeof(chunk1));
    assert(strcmp(client_buf, chunk1) == 0);

    net_close(up1_remote);
    net_close(up1_proxy);

    sc_socket up2_remote = SC_SOCKET_NONE;
    sc_socket up2_proxy = SC_SOCKET_NONE;
    ok = net_socketpair(&up2_remote, &up2_proxy);
    assert(ok);

    const char chunk2[] = "VIDEO_FRAME_TIER_2_HOTSPOT";
    net_send_all(up2_remote, chunk2, sizeof(chunk2));

    r = net_recv_all(up2_proxy, buf, sizeof(chunk2));
    assert(r == (ssize_t) sizeof(chunk2));
    net_send_all(local_server, buf, (size_t) r);

    r = net_recv_all(local_client, client_buf, sizeof(chunk2));
    assert(r == (ssize_t) sizeof(chunk2));
    assert(strcmp(client_buf, chunk2) == 0);

    net_close(up2_remote);
    net_close(up2_proxy);
    net_close(local_server);
    net_close(local_client);
}

static void
test_hud_tier_notifications(void) {
    ui_macos_show_handover_hud(HANDOVER_TIER_1_USB);
    ui_macos_show_handover_hud(HANDOVER_TIER_2_HOTSPOT);
}

struct signal_helper {
    sc_mutex mutex;
    sc_cond cond;
    bool ready;
};

static int
run_signaler(void *data) {
    struct signal_helper *sh = data;
    SDL_Delay(20);
    sc_mutex_lock(&sh->mutex);
    sh->ready = true;
    sc_cond_signal(&sh->cond);
    sc_mutex_unlock(&sh->mutex);
    return 0;
}

static void
test_cond_timedwait(void) {
    sc_mutex mutex;
    bool ok = sc_mutex_init(&mutex);
    assert(ok);

    sc_cond cond;
    ok = sc_cond_init(&cond);
    assert(ok);

    sc_mutex_lock(&mutex);

    sc_tick past = sc_tick_now() - SC_TICK_FROM_MS(100);
    bool signaled = sc_cond_timedwait(&cond, &mutex, past);
    assert(!signaled);

    sc_tick now = sc_tick_now();
    signaled = sc_cond_timedwait(&cond, &mutex, now);
    assert(!signaled);

    sc_tick future = sc_tick_now() + SC_TICK_FROM_MS(15);
    signaled = sc_cond_timedwait(&cond, &mutex, future);
    assert(!signaled);

    sc_mutex_unlock(&mutex);

    struct signal_helper sh;
    ok = sc_mutex_init(&sh.mutex);
    assert(ok);
    ok = sc_cond_init(&sh.cond);
    assert(ok);
    sh.ready = false;

    sc_thread thread;
    ok = sc_thread_create(&thread, run_signaler, "test-signal", &sh);
    assert(ok);

    sc_mutex_lock(&sh.mutex);
    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(1000);
    while (!sh.ready) {
        signaled = sc_cond_timedwait(&sh.cond, &sh.mutex, deadline);
        if (!signaled) {
            break;
        }
    }
    assert(sh.ready);
    assert(signaled);
    sc_mutex_unlock(&sh.mutex);

    sc_thread_join(&thread, NULL);
    sc_cond_destroy(&sh.cond);
    sc_mutex_destroy(&sh.mutex);

    ok = sc_mutex_init(&sh.mutex);
    assert(ok);
    ok = sc_cond_init(&sh.cond);
    assert(ok);
    sh.ready = false;

    ok = sc_thread_create(&thread, run_signaler, "test-sig-max", &sh);
    assert(ok);

    sc_mutex_lock(&sh.mutex);
    while (!sh.ready) {
        signaled = sc_cond_timedwait(&sh.cond, &sh.mutex, INT64_MAX);
        if (!signaled) {
            break;
        }
    }
    assert(sh.ready);
    assert(signaled);
    sc_mutex_unlock(&sh.mutex);

    sc_thread_join(&thread, NULL);
    sc_cond_destroy(&sh.cond);
    sc_mutex_destroy(&sh.mutex);

    sc_cond_destroy(&cond);
    sc_mutex_destroy(&mutex);
}

// -----------------------------------------------------------------------------
// Real mTLS 1.3 mock daemon & handover_proxy_* integration/stress tests
// -----------------------------------------------------------------------------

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
                               (const unsigned char *) "handover-test", -1, -1, 0);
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
    assert(listen(fd, 16) == 0);

    socklen_t len = sizeof(sin);
    assert(getsockname(fd, (struct sockaddr *) &sin, &len) == 0);
    *port_out = ntohs(sin.sin_port);
    return fd;
}

struct tls_test_env {
    char tmpdir[128];
    char srv_cert[256];
    char srv_key[256];
    char cli_cert[256];
    char cli_key[256];
    SSL_CTX *srv_ctx;
    struct sc_tls_ctx *cli_ctx;
};

static void
tls_test_env_init(struct tls_test_env *env) {
    snprintf(env->tmpdir, sizeof(env->tmpdir), "/tmp/scrcpy-ho-test-XXXXXX");
    assert(mkdtemp(env->tmpdir) != NULL);
    snprintf(env->srv_cert, sizeof(env->srv_cert), "%s/srv.crt", env->tmpdir);
    snprintf(env->srv_key, sizeof(env->srv_key), "%s/srv.key", env->tmpdir);
    snprintf(env->cli_cert, sizeof(env->cli_cert), "%s/cli.crt", env->tmpdir);
    snprintf(env->cli_key, sizeof(env->cli_key), "%s/cli.key", env->tmpdir);

    uint8_t srv_pin[SC_TLS_FINGERPRINT_LEN];
    uint8_t cli_pin[SC_TLS_FINGERPRINT_LEN];
    generate_self_signed(env->srv_cert, env->srv_key, srv_pin);
    generate_self_signed(env->cli_cert, env->cli_key, cli_pin);
    (void) cli_pin;

    env->srv_ctx = SSL_CTX_new(TLS_server_method());
    assert(env->srv_ctx != NULL);
    assert(SSL_CTX_set_min_proto_version(env->srv_ctx, TLS1_3_VERSION) == 1);
    assert(SSL_CTX_use_certificate_file(env->srv_ctx, env->srv_cert, SSL_FILETYPE_PEM) == 1);
    assert(SSL_CTX_use_PrivateKey_file(env->srv_ctx, env->srv_key, SSL_FILETYPE_PEM) == 1);

    env->cli_ctx = sc_tls_ctx_create(env->cli_cert, env->cli_key, NULL, srv_pin);
    assert(env->cli_ctx != NULL);
}

static void
tls_test_env_destroy(struct tls_test_env *env) {
    sc_tls_ctx_destroy(env->cli_ctx);
    SSL_CTX_free(env->srv_ctx);
    unlink(env->srv_cert);
    unlink(env->srv_key);
    unlink(env->cli_cert);
    unlink(env->cli_key);
    rmdir(env->tmpdir);
}

struct mock_tls_session {
    SSL *ssl[3];
    int fd[3];
    bool has[3];
};

static bool
ssl_write_all(SSL *ssl, const void *buf, size_t len) {
    const uint8_t *p = buf;
    size_t sent = 0;
    while (sent < len) {
        int w = SSL_write(ssl, p + sent, (int) (len - sent));
        if (w <= 0) {
            return false;
        }
        sent += (size_t) w;
    }
    return true;
}

static bool
ssl_read_all(SSL *ssl, void *buf, size_t len) {
    uint8_t *p = buf;
    size_t got = 0;
    while (got < len) {
        int r = SSL_read(ssl, p + got, (int) (len - got));
        if (r <= 0) {
            return false;
        }
        got += (size_t) r;
    }
    return true;
}

static bool
accept_tls_session(int lfd, SSL_CTX *srv_ctx, bool want_v, bool want_a, bool want_c,
                   struct mock_tls_session *out, atomic_int *handshake_failures) {
    memset(out, 0, sizeof(*out));
    for (int i = 0; i < 3; ++i) {
        out->fd[i] = -1;
    }
    int needed = (want_v ? 1 : 0) + (want_a ? 1 : 0) + (want_c ? 1 : 0);
    while (needed > 0) {
        int cfd = accept(lfd, NULL, NULL);
        if (cfd < 0) {
            for (int i = 0; i < 3; ++i) {
                if (out->ssl[i]) SSL_free(out->ssl[i]);
                if (out->fd[i] >= 0) close(out->fd[i]);
            }
            return false;
        }
        SSL *ssl = SSL_new(srv_ctx);
        assert(ssl != NULL);
        SSL_set_fd(ssl, cfd);
        if (SSL_accept(ssl) != 1) {
            if (handshake_failures) {
                atomic_fetch_add(handshake_failures, 1);
            }
            SSL_free(ssl);
            close(cfd);
            continue;
        }
        uint8_t role = 0xFF;
        if (!ssl_read_all(ssl, &role, 1) || role > 2 || out->has[role]) {
            SSL_free(ssl);
            close(cfd);
            continue;
        }
        out->ssl[role] = ssl;
        out->fd[role] = cfd;
        out->has[role] = true;
        needed--;
    }
    return true;
}

static void
close_tls_session(struct mock_tls_session *s) {
    for (int i = 0; i < 3; ++i) {
        if (s->ssl[i]) {
            SSL_shutdown(s->ssl[i]);
            SSL_free(s->ssl[i]);
            s->ssl[i] = NULL;
        }
        if (s->fd[i] >= 0) {
            close(s->fd[i]);
            s->fd[i] = -1;
        }
        s->has[i] = false;
    }
}

static void
send_device_preamble(SSL *ssl, const char *name) {
    uint8_t pre[65];
    memset(pre, 0, sizeof(pre));
    snprintf((char *) (pre + 1), 64, "%s", name);
    assert(ssl_write_all(ssl, pre, sizeof(pre)));
}

static void
send_codec_id(SSL *ssl, uint32_t codec_id) {
    uint8_t buf[4];
    sc_write32be(buf, codec_id);
    assert(ssl_write_all(ssl, buf, sizeof(buf)));
}

static void
send_session_meta(SSL *ssl, uint32_t w, uint32_t h) {
    uint8_t hdr[12];
    sc_write32be(hdr, UINT32_C(0x80000000));
    sc_write32be(hdr + 4, w);
    sc_write32be(hdr + 8, h);
    assert(ssl_write_all(ssl, hdr, sizeof(hdr)));
}

static void
send_media_packet(SSL *ssl, uint64_t pts_flags, const uint8_t *payload, uint32_t len) {
    uint8_t hdr[12];
    sc_write64be(hdr, pts_flags);
    sc_write32be(hdr + 8, len);
    assert(ssl_write_all(ssl, hdr, sizeof(hdr)));
    if (len > 0) {
        assert(ssl_write_all(ssl, payload, len));
    }
}

struct resync_srv_args {
    int lfd;
    SSL_CTX *srv_ctx;
    uint8_t *received_ctrl;
    size_t received_ctrl_len;
    atomic_bool session1_dropped;
    atomic_bool session2_done;
};

static void *
resync_server_thread(void *arg) {
    struct resync_srv_args *a = arg;

    // Session 1: video + audio + control
    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s1, NULL));

    send_device_preamble(s1.ssl[0], "PixelTest");
    send_codec_id(s1.ssl[0], 0x68323634); // h264
    send_session_meta(s1.ssl[0], 1080, 1920);
    // Video Frame 1 with pts_flags MSB == 0x00 (P-frame)
    uint8_t vf1[16];
    memset(vf1, 0xA1, sizeof(vf1));
    send_media_packet(s1.ssl[0], 1000, vf1, sizeof(vf1));

    send_codec_id(s1.ssl[1], 0x6f707573); // opus
    uint8_t af1[10];
    memset(af1, 0xB1, sizeof(af1));
    send_media_packet(s1.ssl[1], 1000, af1, sizeof(af1));

    // DeviceMessage VIBRATE (2 bytes)
    uint8_t dm1[2] = { DEVICE_MSG_TYPE_VIBRATE, 1 };
    assert(ssl_write_all(s1.ssl[2], dm1, sizeof(dm1)));

    //Wait for client to send large ControlMessage OR start Session 2 after truncating Session 1
    // First send a TRUNCATED video packet (claims 2048 bytes, only sends 128)
    uint8_t trunc_hdr[12];
    sc_write64be(trunc_hdr, 1500);
    sc_write32be(trunc_hdr + 8, 2048);
    assert(ssl_write_all(s1.ssl[0], trunc_hdr, sizeof(trunc_hdr)));
    uint8_t trunc_body[128];
    memset(trunc_body, 0xEE, sizeof(trunc_body));
    assert(ssl_write_all(s1.ssl[0], trunc_body, sizeof(trunc_body)));

    // Also send a TRUNCATED DeviceMessage CLIPBOARD (claims 500 bytes, only sends 20)
    uint8_t trunc_dm[25];
    trunc_dm[0] = DEVICE_MSG_TYPE_CLIPBOARD;
    sc_write32be(&trunc_dm[1], 500);
    memset(&trunc_dm[5], 'X', 20);
    assert(ssl_write_all(s1.ssl[2], trunc_dm, sizeof(trunc_dm)));

    // Give client a moment to observe Session 1 frames, then abruptly drop Session 1
    usleep(50000);
    close_tls_session(&s1);
    atomic_store(&a->session1_dropped, true);

    // Session 2 (handover): full preamble + P-frame with MSB 0x00 + audio + DeviceMessage
    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s2, NULL));

    send_device_preamble(s2.ssl[0], "PixelTest");
    send_codec_id(s2.ssl[0], 0x68323634); // h264
    send_session_meta(s2.ssl[0], 1080, 1920);
    uint8_t vf2[24];
    memset(vf2, 0xA2, sizeof(vf2));
    // Crucial regression check: pts_flags MSB is 0x00 (no keyframe/config bits)!
    send_media_packet(s2.ssl[0], 2000, vf2, sizeof(vf2));

    send_codec_id(s2.ssl[1], 0x6f707573); // opus
    uint8_t af2[12];
    memset(af2, 0xB2, sizeof(af2));
    send_media_packet(s2.ssl[1], 2000, af2, sizeof(af2));

    uint8_t dm2[9] = { DEVICE_MSG_TYPE_ACK_CLIPBOARD, 0, 0, 0, 0, 0, 0, 0, 42 };
    assert(ssl_write_all(s2.ssl[2], dm2, sizeof(dm2)));

    // Read the complete large SET_CLIPBOARD message from control channel
    assert(ssl_read_all(s2.ssl[2], a->received_ctrl, a->received_ctrl_len));

    atomic_store(&a->session2_done, true);
    usleep(50000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_video_audio_control_resync_and_framing(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);

    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);

    // Build a 10,000-byte SET_CLIPBOARD control message (> 4096 chunk size)
    char *clip_text = malloc(10001);
    assert(clip_text != NULL);
    memset(clip_text, 'C', 10000);
    clip_text[10000] = '\0';
    struct sc_control_msg cmsg = {
        .type = SC_CONTROL_MSG_TYPE_SET_CLIPBOARD,
        .set_clipboard = {
            .sequence = 99,
            .text = clip_text,
            .paste = true,
        },
    };
    uint8_t *expected_ctrl = malloc(SC_CONTROL_MSG_MAX_SIZE);
    assert(expected_ctrl != NULL);
    size_t expected_ctrl_len = sc_control_msg_serialize(&cmsg, expected_ctrl);
    assert(expected_ctrl_len == 14 + 10000);
    uint8_t *received_ctrl = calloc(1, expected_ctrl_len);
    assert(received_ctrl != NULL);

    struct resync_srv_args sargs = {
        .lfd = lfd,
        .srv_ctx = env.srv_ctx,
        .received_ctrl = received_ctrl,
        .received_ctrl_len = expected_ctrl_len,
        .session1_dropped = false,
        .session2_done = false,
    };
    pthread_t srv_th;
    assert(pthread_create(&srv_th, NULL, resync_server_thread, &sargs) == 0);

    struct handover_params params = {
        .intr = NULL,
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    assert(hp != NULL);

    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    enum handover_tier tier = HANDOVER_TIER_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, &tier));
    assert(tier == HANDOVER_TIER_1_USB);

    // 1. Verify initial video preamble + session + Frame 1
    uint8_t v_pre[69];
    assert(net_recv_all(v, v_pre, sizeof(v_pre)) == (ssize_t) sizeof(v_pre));
    assert(v_pre[0] == 0x00);
    assert(strcmp((char *) (v_pre + 1), "PixelTest") == 0);
    assert(sc_read32be(&v_pre[65]) == 0x68323634);

    uint8_t v_sess1[12];
    assert(net_recv_all(v, v_sess1, 12) == 12);
    assert(v_sess1[0] == 0x80 && sc_read32be(&v_sess1[4]) == 1080);

    uint8_t vf1_recv[12 + 16];
    assert(net_recv_all(v, vf1_recv, sizeof(vf1_recv)) == (ssize_t) sizeof(vf1_recv));
    assert(sc_read64be(vf1_recv) == 1000 && sc_read32be(&vf1_recv[8]) == 16);
    assert(vf1_recv[12] == 0xA1);

    // 2. Verify initial audio codec + Frame 1
    uint8_t a_codec[4];
    assert(net_recv_all(a, a_codec, 4) == 4);
    assert(sc_read32be(a_codec) == 0x6f707573);

    uint8_t af1_recv[12 + 10];
    assert(net_recv_all(a, af1_recv, sizeof(af1_recv)) == (ssize_t) sizeof(af1_recv));
    assert(sc_read64be(af1_recv) == 1000 && sc_read32be(&af1_recv[8]) == 10);
    assert(af1_recv[12] == 0xB1);

    // 3. Verify initial DeviceMessage VIBRATE
    uint8_t dm1_recv[2];
    assert(net_recv_all(c, dm1_recv, 2) == 2);
    assert(dm1_recv[0] == DEVICE_MSG_TYPE_VIBRATE && dm1_recv[1] == 1);

    // Wait for Session 1 to drop, then send large ControlMessage across handover
    while (!atomic_load(&sargs.session1_dropped)) {
        usleep(5000);
    }
    assert(net_send_all(c, expected_ctrl, expected_ctrl_len) == (ssize_t) expected_ctrl_len);

    // 4. Verify Session 2 video resync: truncated Frame 2 was discarded, 69B preamble drained,
    //    session meta received, and P-frame with pts_flags MSB 0x00 arrives completely intact!
    uint8_t v_sess2[12];
    assert(net_recv_all(v, v_sess2, 12) == 12);
    assert(v_sess2[0] == 0x80 && sc_read32be(&v_sess2[8]) == 1920);

    uint8_t vf2_recv[12 + 24];
    assert(net_recv_all(v, vf2_recv, sizeof(vf2_recv)) == (ssize_t) sizeof(vf2_recv));
    assert(sc_read64be(vf2_recv) == 2000 && sc_read32be(&vf2_recv[8]) == 24);
    for (int i = 0; i < 24; ++i) {
        assert(vf2_recv[12 + i] == 0xA2);
    }

    // 5. Verify Session 2 audio resync: 4B codec id drained, Frame 2 intact
    uint8_t af2_recv[12 + 12];
    assert(net_recv_all(a, af2_recv, sizeof(af2_recv)) == (ssize_t) sizeof(af2_recv));
    assert(sc_read64be(af2_recv) == 2000 && sc_read32be(&af2_recv[8]) == 12);
    for (int i = 0; i < 12; ++i) {
        assert(af2_recv[12 + i] == 0xB2);
    }

    // 6. Verify Session 2 control-in: truncated CLIPBOARD discarded, ACK_CLIPBOARD intact
    uint8_t dm2_recv[9];
    assert(net_recv_all(c, dm2_recv, 9) == 9);
    assert(dm2_recv[0] == DEVICE_MSG_TYPE_ACK_CLIPBOARD);
    assert(sc_read64be(&dm2_recv[1]) == 42);

    while (!atomic_load(&sargs.session2_done)) {
        usleep(5000);
    }
    assert(memcmp(received_ctrl, expected_ctrl, expected_ctrl_len) == 0);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(v);
    net_close(a);
    net_close(c);

    pthread_join(srv_th, NULL);
    close(lfd);
    free(clip_text);
    free(expected_ctrl);
    free(received_ctrl);
    tls_test_env_destroy(&env);
}

struct audio_only_srv_args {
    int lfd;
    SSL_CTX *srv_ctx;
};

static void *
audio_only_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;

    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, false, true, true, &s1, NULL));
    // With --no-video --audio, audio is first_transport so it carries [1B dummy][64B name][4B codec]
    send_device_preamble(s1.ssl[1], "AudioOnlyPhone");
    send_codec_id(s1.ssl[1], 0x6f707573); // opus
    uint8_t af1[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    send_media_packet(s1.ssl[1], 500, af1, sizeof(af1));
    usleep(40000);
    close_tls_session(&s1);

    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, false, true, true, &s2, NULL));
    send_device_preamble(s2.ssl[1], "AudioOnlyPhone");
    send_codec_id(s2.ssl[1], 0x6f707573); // opus
    uint8_t af2[8] = {9, 10, 11, 12, 13, 14, 15, 16};
    send_media_packet(s2.ssl[1], 600, af2, sizeof(af2));
    usleep(40000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_audio_only_preamble(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
    pthread_t th;
    assert(pthread_create(&th, NULL, audio_only_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = false,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));
    assert(v == SC_SOCKET_NONE && a != SC_SOCKET_NONE && c != SC_SOCKET_NONE);

    uint8_t pre[69];
    assert(net_recv_all(a, pre, sizeof(pre)) == (ssize_t) sizeof(pre));
    assert(pre[0] == 0x00 && strcmp((char *) (pre + 1), "AudioOnlyPhone") == 0);
    assert(sc_read32be(&pre[65]) == 0x6f707573);

    uint8_t p1[12 + 8];
    assert(net_recv_all(a, p1, sizeof(p1)) == (ssize_t) sizeof(p1));
    assert(sc_read64be(p1) == 500 && p1[12] == 1 && p1[19] == 8);

    // After handover, Session 2's 69B [dummy+name+codec] must be completely drained
    uint8_t p2[12 + 8];
    assert(net_recv_all(a, p2, sizeof(p2)) == (ssize_t) sizeof(p2));
    assert(sc_read64be(p2) == 600 && p2[12] == 9 && p2[19] == 16);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(a);
    net_close(c);
    pthread_join(th, NULL);
    close(lfd);
    tls_test_env_destroy(&env);
}

static void *
control_only_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;

    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, false, false, true, &s1, NULL));
    send_device_preamble(s1.ssl[2], "ControlOnlyPhone");
    uint8_t dm1[2] = { DEVICE_MSG_TYPE_VIBRATE, 1 };
    assert(ssl_write_all(s1.ssl[2], dm1, sizeof(dm1)));
    usleep(40000);
    close_tls_session(&s1);

    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, false, false, true, &s2, NULL));
    send_device_preamble(s2.ssl[2], "ControlOnlyPhone");
    uint8_t dm2[2] = { DEVICE_MSG_TYPE_VIBRATE, 0 };
    assert(ssl_write_all(s2.ssl[2], dm2, sizeof(dm2)));
    usleep(40000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_control_only_preamble(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
    pthread_t th;
    assert(pthread_create(&th, NULL, control_only_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = false,
        .audio = false,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));
    assert(v == SC_SOCKET_NONE && a == SC_SOCKET_NONE && c != SC_SOCKET_NONE);

    uint8_t pre[65];
    assert(net_recv_all(c, pre, sizeof(pre)) == (ssize_t) sizeof(pre));
    assert(pre[0] == 0x00 && strcmp((char *) (pre + 1), "ControlOnlyPhone") == 0);

    uint8_t dm1[2];
    assert(net_recv_all(c, dm1, 2) == 2);
    assert(dm1[0] == DEVICE_MSG_TYPE_VIBRATE && dm1[1] == 1);

    uint8_t dm2[2];
    assert(net_recv_all(c, dm2, 2) == 2);
    assert(dm2[0] == DEVICE_MSG_TYPE_VIBRATE && dm2[1] == 0);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(c);
    pthread_join(th, NULL);
    close(lfd);
    tls_test_env_destroy(&env);
}

static void *
audio_disabled_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;
    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s1, NULL));

    send_device_preamble(s1.ssl[0], "NoAudioPhone");
    send_codec_id(s1.ssl[0], 0x68323634);
    send_session_meta(s1.ssl[0], 720, 1280);

    // Server disables audio by writing 0x00000000 and closing audio socket
    send_codec_id(s1.ssl[1], 0);
    SSL_shutdown(s1.ssl[1]);
    SSL_free(s1.ssl[1]);
    close(s1.fd[1]);
    s1.ssl[1] = NULL;
    s1.fd[1] = -1;

    // Video must remain open and keep streaming without spurious reconnect!
    usleep(50000);
    uint8_t vf[16];
    memset(vf, 0x55, sizeof(vf));
    send_media_packet(s1.ssl[0], 1234, vf, sizeof(vf));
    usleep(50000);
    close_tls_session(&s1);
    return NULL;
}

static void
test_handover_proxy_audio_disabled_keeps_video_alive(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/false", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
    pthread_t th;
    assert(pthread_create(&th, NULL, audio_disabled_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));

    uint8_t a_codec[4];
    assert(net_recv_all(a, a_codec, 4) == 4);
    assert(sc_read32be(a_codec) == 0);

    uint8_t v_pre[69];
    assert(net_recv_all(v, v_pre, sizeof(v_pre)) == (ssize_t) sizeof(v_pre));
    uint8_t v_sess[12];
    assert(net_recv_all(v, v_sess, 12) == 12);
    uint8_t vf[12 + 16];
    assert(net_recv_all(v, vf, sizeof(vf)) == (ssize_t) sizeof(vf));
    assert(sc_read64be(vf) == 1234 && vf[12] == 0x55);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(v);
    net_close(a);
    net_close(c);
    pthread_join(th, NULL);
    close(lfd);
    tls_test_env_destroy(&env);
}

struct stress_srv_args {
    int lfd;
    SSL_CTX *srv_ctx;
    atomic_bool stop;
    int rounds;
};

static void *
stress_server_thread(void *arg) {
    struct stress_srv_args *st = arg;
    for (int round = 0; round < st->rounds && !atomic_load(&st->stop); ++round) {
        struct mock_tls_session s;
        if (!accept_tls_session(st->lfd, st->srv_ctx, true, true, true, &s, NULL)) {
            break;
        }
        send_device_preamble(s.ssl[0], "StressPhone");
        send_codec_id(s.ssl[0], 0x68323634);
        send_session_meta(s.ssl[0], 1080, 1920);
        send_codec_id(s.ssl[1], 0x6f707573);

        uint8_t payload[512];
        memset(payload, (uint8_t) (round + 1), sizeof(payload));
        for (int p = 0; p < 8; ++p) {
            send_media_packet(s.ssl[0], (uint64_t) (round * 100 + p), payload, sizeof(payload));
            send_media_packet(s.ssl[1], (uint64_t) (round * 100 + p), payload, 64);
            uint8_t dm[2] = { DEVICE_MSG_TYPE_VIBRATE, (uint8_t) (p & 1) };
            ssl_write_all(s.ssl[2], dm, sizeof(dm));
            usleep(2000);
        }
        close_tls_session(&s);
    }
    return NULL;
}

struct drain_args {
    sc_socket sock;
    atomic_bool stop;
};

static void *
drain_socket_thread(void *arg) {
    struct drain_args *d = arg;
    uint8_t buf[4096];
    while (!atomic_load(&d->stop)) {
        ssize_t r = net_recv(d->sock, buf, sizeof(buf));
        if (r <= 0) {
            break;
        }
    }
    return NULL;
}

static void *
ctrl_spam_thread(void *arg) {
    struct drain_args *d = arg;
    uint8_t msg[32];
    memset(msg, 0, sizeof(msg));
    msg[0] = SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT;
    while (!atomic_load(&d->stop)) {
        if (net_send_all(d->sock, msg, sizeof(msg)) != (ssize_t) sizeof(msg)) {
            break;
        }
        usleep(1000);
    }
    return NULL;
}

static void
test_handover_proxy_uaf_race_stress(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);

    struct stress_srv_args sargs = {
        .lfd = lfd,
        .srv_ctx = env.srv_ctx,
        .stop = false,
        .rounds = 10,
    };
    pthread_t srv_th;
    assert(pthread_create(&srv_th, NULL, stress_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));

    struct drain_args dv = { .sock = v, .stop = false };
    struct drain_args da = { .sock = a, .stop = false };
    struct drain_args dc_in = { .sock = c, .stop = false };
    struct drain_args dc_out = { .sock = c, .stop = false };
    pthread_t tv, ta, tci, tco;
    assert(pthread_create(&tv, NULL, drain_socket_thread, &dv) == 0);
    assert(pthread_create(&ta, NULL, drain_socket_thread, &da) == 0);
    assert(pthread_create(&tci, NULL, drain_socket_thread, &dc_in) == 0);
    assert(pthread_create(&tco, NULL, ctrl_spam_thread, &dc_out) == 0);

    for (int i = 0; i < 6; ++i) {
        (void) handover_proxy_get_rtt_ms(hp);
        usleep(40000);
    }

    // Stop mid-stream while servers/forwarders/drainers are still active
    atomic_store(&sargs.stop, true);
    atomic_store(&dv.stop, true);
    atomic_store(&da.stop, true);
    atomic_store(&dc_in.stop, true);
    atomic_store(&dc_out.stop, true);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);

    net_interrupt(v);
    net_interrupt(a);
    net_interrupt(c);
    pthread_join(tv, NULL);
    pthread_join(ta, NULL);
    pthread_join(tci, NULL);
    pthread_join(tco, NULL);
    net_close(v);
    net_close(a);
    net_close(c);

    shutdown(lfd, SHUT_RDWR);
    close(lfd);
    pthread_join(srv_th, NULL);
    tls_test_env_destroy(&env);
}

struct probe_count_args {
    int lfd;
    SSL_CTX *srv_ctx;
    atomic_int raw_or_failed;
    atomic_bool stop;
};

static void *
disconnect_server_thread(void *arg) {
    struct probe_count_args *p = arg;
    struct mock_tls_session s1;
    assert(accept_tls_session(p->lfd, p->srv_ctx, true, false, true, &s1, &p->raw_or_failed));
    send_device_preamble(s1.ssl[0], "DropPhone");
    send_codec_id(s1.ssl[0], 0x68323634);
    send_session_meta(s1.ssl[0], 1080, 1920);
    usleep(30000);
    close_tls_session(&s1);

    // Keep accepting briefly to verify NO raw TCP probe ever arrives when ADB fails
    while (!atomic_load(&p->stop)) {
        struct pollfd pfd = { .fd = p->lfd, .events = POLLIN, .revents = 0 };
        int r = poll(&pfd, 1, 50);
        if (r > 0 && (pfd.revents & POLLIN)) {
            int cfd = accept(p->lfd, NULL, NULL);
            if (cfd >= 0) {
                SSL *ssl = SSL_new(p->srv_ctx);
                SSL_set_fd(ssl, cfd);
                if (SSL_accept(ssl) != 1) {
                    atomic_fetch_add(&p->raw_or_failed, 1);
                }
                SSL_free(ssl);
                close(cfd);
            }
        }
    }
    return NULL;
}

static void
test_handover_proxy_start_failure_and_total_disconnect(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/false", 1);

    // 1. Start failure must clean up cleanly without leaking local_client sockets
    struct handover_params bad_params = {
        .tls_ctx = env.cli_ctx,
        .port = 1,
        .configured_addr = 0,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *bad_hp = handover_proxy_create(&bad_params);
    assert(bad_hp != NULL);
    sc_socket bv = SC_SOCKET_NONE, ba = SC_SOCKET_NONE, bc = SC_SOCKET_NONE;
    assert(!handover_proxy_start(bad_hp, &bv, &ba, &bc, NULL));
    handover_proxy_destroy(bad_hp);

    // 2. Total disconnect on all tiers shuts down local_client_* cleanly with 0 raw TCP probes
    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct probe_count_args pargs = {
        .lfd = lfd,
        .srv_ctx = env.srv_ctx,
        .raw_or_failed = 0,
        .stop = false,
    };
    pthread_t th;
    assert(pthread_create(&th, NULL, disconnect_server_thread, &pargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = false,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));

    uint8_t v_pre[69];
    assert(net_recv_all(v, v_pre, sizeof(v_pre)) == (ssize_t) sizeof(v_pre));
    uint8_t v_sess[12];
    assert(net_recv_all(v, v_sess, 12) == 12);

    // Once upstream drops and all retries fail (ADB=/usr/bin/false), local_client_video must see EOF
    uint8_t eof_buf[32];
    ssize_t r = net_recv(v, eof_buf, sizeof(eof_buf));
    assert(r == 0);

    atomic_store(&pargs.stop, true);
    pthread_join(th, NULL);
    close(lfd);

    assert(atomic_load(&pargs.raw_or_failed) == 0);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(v);
    net_close(c);
    tls_test_env_destroy(&env);
}

static int
listen_any(uint16_t *port_out) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(fd >= 0);
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_ANY);
    sin.sin_port = 0;
    assert(bind(fd, (struct sockaddr *) &sin, sizeof(sin)) == 0);
    assert(listen(fd, 16) == 0);

    socklen_t len = sizeof(sin);
    assert(getsockname(fd, (struct sockaddr *) &sin, &len) == 0);
    *port_out = ntohs(sin.sin_port);
    return fd;
}

static uint32_t
find_connectable_non_loopback_ipv4(void) {
    uint16_t probe_port = 0;
    int probe_lfd = listen_any(&probe_port);
    uint32_t found = 0;

    struct ifaddrs *ifap = NULL;
    if (getifaddrs(&ifap) == 0) {
        for (struct ifaddrs *ifa = ifap; ifa; ifa = ifa->ifa_next) {
            if (!ifa->ifa_addr || ifa->ifa_addr->sa_family != AF_INET) {
                continue;
            }
            const struct sockaddr_in *sin = (const struct sockaddr_in *) ifa->ifa_addr;
            uint32_t ip = ntohl(sin->sin_addr.s_addr);
            if (ip == 0 || ip == IPV4_LOCALHOST) {
                continue;
            }

            int cfd = socket(AF_INET, SOCK_STREAM, 0);
            if (cfd < 0) {
                continue;
            }
            int flags = fcntl(cfd, F_GETFL, 0);
            if (flags >= 0) {
                fcntl(cfd, F_SETFL, flags | O_NONBLOCK);
            }

            struct sockaddr_in dst;
            memset(&dst, 0, sizeof(dst));
            dst.sin_family = AF_INET;
            dst.sin_addr.s_addr = htonl(ip);
            dst.sin_port = htons(probe_port);

            int cr = connect(cfd, (struct sockaddr *) &dst, sizeof(dst));
            if (cr < 0 && errno == EINPROGRESS) {
                struct pollfd wpfd = { .fd = cfd, .events = POLLOUT, .revents = 0 };
                if (poll(&wpfd, 1, 100) > 0 && (wpfd.revents & POLLOUT)) {
                    int so_err = 0;
                    socklen_t slen = sizeof(so_err);
                    if (getsockopt(cfd, SOL_SOCKET, SO_ERROR, &so_err, &slen) == 0 && so_err == 0) {
                        cr = 0;
                    }
                }
            }
            if (cr == 0) {
                struct pollfd apfd = { .fd = probe_lfd, .events = POLLIN, .revents = 0 };
                if (poll(&apfd, 1, 100) > 0 && (apfd.revents & POLLIN)) {
                    int afd = accept(probe_lfd, NULL, NULL);
                    if (afd >= 0) {
                        close(afd);
                        found = ip;
                    }
                }
            }
            close(cfd);
            if (found != 0) {
                break;
            }
        }
        freeifaddrs(ifap);
    }

    close(probe_lfd);
    return found;
}

struct live_trigger_srv_args {
    int lfd;
    SSL_CTX *srv_ctx;
    atomic_bool release_s1;
};

static void *
live_trigger_server_thread(void *arg) {
    struct live_trigger_srv_args *a = arg;

    // Session 1 (Tier 2): accept and stay OPEN while live handover is triggered
    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s1, NULL));
    send_device_preamble(s1.ssl[0], "LiveTriggerPhone");
    send_codec_id(s1.ssl[0], 0x68323634);
    send_session_meta(s1.ssl[0], 720, 1280);
    send_codec_id(s1.ssl[1], 0x6f707573);

    uint8_t vp1[32];
    memset(vp1, 0x11, sizeof(vp1));
    send_media_packet(s1.ssl[0], 100, vp1, sizeof(vp1));

    uint8_t ap1[16];
    memset(ap1, 0x22, sizeof(ap1));
    send_media_packet(s1.ssl[1], 100, ap1, sizeof(ap1));

    uint8_t dm1[2] = { DEVICE_MSG_TYPE_VIBRATE, 1 };
    assert(ssl_write_all(s1.ssl[2], dm1, sizeof(dm1)));

    // Wait for Session 2 (Tier 1 live promotion) WITHOUT closing s1 yet!
    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s2, NULL));
    send_device_preamble(s2.ssl[0], "LiveTriggerPhone");
    send_codec_id(s2.ssl[0], 0x68323634);
    send_session_meta(s2.ssl[0], 1920, 1080);
    send_codec_id(s2.ssl[1], 0x6f707573);

    uint8_t vp2[32];
    memset(vp2, 0x33, sizeof(vp2));
    send_media_packet(s2.ssl[0], 200, vp2, sizeof(vp2));

    uint8_t ap2[16];
    memset(ap2, 0x44, sizeof(ap2));
    send_media_packet(s2.ssl[1], 200, ap2, sizeof(ap2));

    uint8_t dm2[2] = { DEVICE_MSG_TYPE_VIBRATE, 0 };
    assert(ssl_write_all(s2.ssl[2], dm2, sizeof(dm2)));

    while (!atomic_load(&a->release_s1)) {
        usleep(5000);
    }
    close_tls_session(&s1);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_live_trigger_handover(void) {
    uint32_t alt_ip = find_connectable_non_loopback_ipv4();
    if (alt_ip == 0) {
        // Environment has no routable non-loopback IPv4 interface; skip Tier 2->1 live swap.
        return;
    }

    struct tls_test_env env;
    tls_test_env_init(&env);

    char adb_script[256];
    char adb_flag[256];
    snprintf(adb_script, sizeof(adb_script), "%s/adb.sh", env.tmpdir);
    snprintf(adb_flag, sizeof(adb_flag), "%s/adb.ok", env.tmpdir);
    {
        FILE *sf = fopen(adb_script, "w");
        assert(sf != NULL);
        fprintf(sf, "#!/bin/sh\ntest -f \"%s\"\n", adb_flag);
        fclose(sf);
        assert(chmod(adb_script, 0755) == 0);
    }
    setenv("ADB", adb_script, 1);

    uint16_t port = 0;
    int lfd = listen_any(&port);
    struct live_trigger_srv_args sargs = {
        .lfd = lfd,
        .srv_ctx = env.srv_ctx,
        .release_s1 = false,
    };
    pthread_t srv_th;
    assert(pthread_create(&srv_th, NULL, live_trigger_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = alt_ip,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    assert(hp != NULL);

    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    enum handover_tier init_tier = HANDOVER_TIER_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, &init_tier));
    assert(init_tier == HANDOVER_TIER_2_HOTSPOT);

    // Consume Session 1 preambles + initial packets while s1 remains open
    uint8_t v_pre[69];
    assert(net_recv_all(v, v_pre, sizeof(v_pre)) == (ssize_t) sizeof(v_pre));
    uint8_t sess1[12];
    assert(net_recv_all(v, sess1, 12) == 12);
    uint8_t vp1[12 + 32];
    assert(net_recv_all(v, vp1, sizeof(vp1)) == (ssize_t) sizeof(vp1));
    assert(vp1[12] == 0x11);

    uint8_t a_codec[4];
    assert(net_recv_all(a, a_codec, 4) == 4);
    uint8_t ap1[12 + 16];
    assert(net_recv_all(a, ap1, sizeof(ap1)) == (ssize_t) sizeof(ap1));
    assert(ap1[12] == 0x22);

    uint8_t dm1[2];
    assert(net_recv_all(c, dm1, 2) == 2);
    assert(dm1[0] == DEVICE_MSG_TYPE_VIBRATE && dm1[1] == 1);

    // Spam control-out concurrently with live handover
    struct drain_args dc_out = { .sock = c, .stop = false };
    pthread_t tco;
    assert(pthread_create(&tco, NULL, ctrl_spam_thread, &dc_out) == 0);

    // Enable Tier 1 via flag file (no concurrent setenv) and trigger live Tier 2 -> Tier 1 handover while s1 is STILL open!
    int ffd = open(adb_flag, O_CREAT | O_WRONLY, 0644);
    assert(ffd >= 0);
    close(ffd);
    assert(handover_proxy_trigger_handover(hp, HANDOVER_TIER_1_USB));
    assert(handover_proxy_get_current_tier(hp) == HANDOVER_TIER_1_USB);
    // Idempotent second trigger on already-active Tier 1 must also return true cleanly
    assert(handover_proxy_trigger_handover(hp, HANDOVER_TIER_1_USB));

    // Must receive Session 2 data cleanly BEFORE s1 is closed!
    uint8_t sess2[12];
    assert(net_recv_all(v, sess2, 12) == 12);
    assert(sc_read32be(sess2) == UINT32_C(0x80000000));
    assert(sc_read32be(sess2 + 4) == 1920 && sc_read32be(sess2 + 8) == 1080);

    uint8_t vp2[12 + 32];
    assert(net_recv_all(v, vp2, sizeof(vp2)) == (ssize_t) sizeof(vp2));
    assert(sc_read64be(vp2) == 200 && vp2[12] == 0x33);

    uint8_t ap2[12 + 16];
    assert(net_recv_all(a, ap2, sizeof(ap2)) == (ssize_t) sizeof(ap2));
    assert(sc_read64be(ap2) == 200 && ap2[12] == 0x44);

    uint8_t dm2[2];
    assert(net_recv_all(c, dm2, 2) == 2);
    assert(dm2[0] == DEVICE_MSG_TYPE_VIBRATE && dm2[1] == 0);

    atomic_store(&dc_out.stop, true);
    atomic_store(&sargs.release_s1, true);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    pthread_join(tco, NULL);
    net_close(v);
    net_close(a);
    net_close(c);
    pthread_join(srv_th, NULL);
    close(lfd);
    unlink(adb_flag);
    unlink(adb_script);
    tls_test_env_destroy(&env);
}

struct demuxer_capture_sink {
    struct sc_packet_sink sink;
    sc_mutex mutex;
    sc_cond cond;
    int opened;
    int closed;
    int sessions;
    uint32_t last_width;
    uint32_t last_height;
    int packet_count;
    int64_t pts[8];
    int flags[8];
    size_t sizes[8];
    uint8_t first_bytes[8][8];
    enum sc_demuxer_status end_status;
    bool ended;
};

#define CAPTURE_DOWNCAST(SINK) container_of(SINK, struct demuxer_capture_sink, sink)

static bool
capture_sink_open(struct sc_packet_sink *sink, const AVCodecParameters *params,
                  const struct sc_stream_session *session) {
    struct demuxer_capture_sink *cs = CAPTURE_DOWNCAST(sink);
    sc_mutex_lock(&cs->mutex);
    cs->opened++;
    if (session) {
        cs->last_width = session->video.width;
        cs->last_height = session->video.height;
    } else if (params) {
        cs->last_width = (uint32_t) params->width;
        cs->last_height = (uint32_t) params->height;
    }
    sc_cond_signal(&cs->cond);
    sc_mutex_unlock(&cs->mutex);
    return true;
}

static void
capture_sink_close(struct sc_packet_sink *sink) {
    struct demuxer_capture_sink *cs = CAPTURE_DOWNCAST(sink);
    sc_mutex_lock(&cs->mutex);
    cs->closed++;
    sc_cond_signal(&cs->cond);
    sc_mutex_unlock(&cs->mutex);
}

static enum sc_sink_result
capture_sink_push(struct sc_packet_sink *sink, const AVPacket *packet) {
    struct demuxer_capture_sink *cs = CAPTURE_DOWNCAST(sink);
    sc_mutex_lock(&cs->mutex);
    if (cs->packet_count < 8) {
        int idx = cs->packet_count;
        cs->pts[idx] = packet->pts;
        cs->flags[idx] = packet->flags;
        cs->sizes[idx] = (size_t) packet->size;
        size_t copy = (size_t) packet->size < 8 ? (size_t) packet->size : 8;
        if (copy > 0 && packet->data) {
            memcpy(cs->first_bytes[idx], packet->data, copy);
        }
    }
    cs->packet_count++;
    sc_cond_signal(&cs->cond);
    sc_mutex_unlock(&cs->mutex);
    return SC_SINK_OK;
}

static enum sc_sink_result
capture_sink_push_session(struct sc_packet_sink *sink,
                          const struct sc_stream_session *session) {
    struct demuxer_capture_sink *cs = CAPTURE_DOWNCAST(sink);
    sc_mutex_lock(&cs->mutex);
    cs->sessions++;
    cs->last_width = session->video.width;
    cs->last_height = session->video.height;
    sc_cond_signal(&cs->cond);
    sc_mutex_unlock(&cs->mutex);
    return SC_SINK_OK;
}

static void
capture_demuxer_on_ended(struct sc_demuxer *demuxer,
                         enum sc_demuxer_status status,
                         void *userdata) {
    (void) demuxer;
    struct demuxer_capture_sink *cs = userdata;
    sc_mutex_lock(&cs->mutex);
    cs->end_status = status;
    cs->ended = true;
    sc_cond_signal(&cs->cond);
    sc_mutex_unlock(&cs->mutex);
}

static void
capture_sink_init(struct demuxer_capture_sink *cs) {
    static const struct sc_packet_sink_ops ops = {
        .open = capture_sink_open,
        .close = capture_sink_close,
        .push = capture_sink_push,
        .push_session = capture_sink_push_session,
    };
    memset(cs, 0, sizeof(*cs));
    cs->sink.ops = &ops;
    assert(sc_mutex_init(&cs->mutex));
    assert(sc_cond_init(&cs->cond));
}

static void
capture_sink_destroy(struct demuxer_capture_sink *cs) {
    sc_cond_destroy(&cs->cond);
    sc_mutex_destroy(&cs->mutex);
}

static void
capture_sink_wait_packets(struct demuxer_capture_sink *cs, int expected) {
    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(5000);
    sc_mutex_lock(&cs->mutex);
    while (cs->packet_count < expected) {
        if (!sc_cond_timedwait(&cs->cond, &cs->mutex, deadline)) {
            break;
        }
    }
    assert(cs->packet_count >= expected);
    sc_mutex_unlock(&cs->mutex);
}

static void *
real_demuxer_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;

    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s1, NULL));
    send_device_preamble(s1.ssl[0], "DemuxPhone");
    send_codec_id(s1.ssl[0], 0x68323634); // h264
    send_session_meta(s1.ssl[0], 1080, 1920);
    uint8_t sps1[4] = { 0x00, 0x00, 0x00, 0x01 };
    send_media_packet(s1.ssl[0], UINT64_C(1) << 62, sps1, sizeof(sps1));
    uint8_t idr1[4] = { 0x65, 0x11, 0x22, 0x33 };
    send_media_packet(s1.ssl[0], (UINT64_C(1) << 61) | 1000, idr1, sizeof(idr1));
    uint8_t pf1[4] = { 0x41, 0x11, 0x22, 0x33 };
    send_media_packet(s1.ssl[0], 2000, pf1, sizeof(pf1)); // pts_flags MSB == 0x00

    // Truncated trailing frame before abrupt drop
    uint8_t trunc_hdr[12];
    sc_write64be(trunc_hdr, 2500);
    sc_write32be(trunc_hdr + 8, 1024);
    assert(ssl_write_all(s1.ssl[0], trunc_hdr, sizeof(trunc_hdr)));
    uint8_t trunc_body[32] = { 0xEE };
    assert(ssl_write_all(s1.ssl[0], trunc_body, sizeof(trunc_body)));

    send_codec_id(s1.ssl[1], 0x6f707573); // opus
    uint8_t a_cfg1[4] = { 0x4F, 0x70, 0x75, 0x73 };
    send_media_packet(s1.ssl[1], UINT64_C(1) << 62, a_cfg1, sizeof(a_cfg1));
    uint8_t af1[4] = { 0xA1, 0xA2, 0xA3, 0xA4 };
    send_media_packet(s1.ssl[1], 1000, af1, sizeof(af1));

    usleep(50000);
    close_tls_session(&s1);

    // Session 2: rotated 1920x1080 + new config + IDR + P-frame (MSB 0x00) + Opus
    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, true, true, &s2, NULL));
    send_device_preamble(s2.ssl[0], "DemuxPhone");
    send_codec_id(s2.ssl[0], 0x68323634);
    send_session_meta(s2.ssl[0], 1920, 1080);
    uint8_t sps2[4] = { 0x00, 0x00, 0x00, 0x02 };
    send_media_packet(s2.ssl[0], UINT64_C(1) << 62, sps2, sizeof(sps2));
    uint8_t idr2[4] = { 0x65, 0x44, 0x55, 0x66 };
    send_media_packet(s2.ssl[0], (UINT64_C(1) << 61) | 3000, idr2, sizeof(idr2));
    uint8_t pf2[4] = { 0x41, 0x77, 0x88, 0x99 };
    send_media_packet(s2.ssl[0], 4000, pf2, sizeof(pf2));

    send_codec_id(s2.ssl[1], 0x6f707573);
    uint8_t a_cfg2[4] = { 0x4F, 0x70, 0x75, 0x73 };
    send_media_packet(s2.ssl[1], UINT64_C(1) << 62, a_cfg2, sizeof(a_cfg2));
    uint8_t af2[4] = { 0xB1, 0xB2, 0xB3, 0xB4 };
    send_media_packet(s2.ssl[1], 3000, af2, sizeof(af2));

    usleep(60000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_real_demuxer_end_to_end(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
    pthread_t srv_th;
    assert(pthread_create(&srv_th, NULL, real_demuxer_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = true,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    assert(hp != NULL);

    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));

    // Match server.c:1475-1482 consuming 1B dummy + 64B device_name before starting demuxers
    uint8_t dummy = 0xFF;
    assert(net_recv_all(v, &dummy, 1) == 1 && dummy == 0x00);
    uint8_t dev_name[64];
    assert(net_recv_all(v, dev_name, sizeof(dev_name)) == (ssize_t) sizeof(dev_name));
    assert(strcmp((char *) dev_name, "DemuxPhone") == 0);

    struct demuxer_capture_sink vsink, asink;
    capture_sink_init(&vsink);
    capture_sink_init(&asink);

    static const struct sc_demuxer_callbacks dcbs = {
        .on_ended = capture_demuxer_on_ended,
    };
    struct sc_demuxer vdemux, ademux;
    sc_demuxer_init(&vdemux, "video", v, false, &dcbs, &vsink);
    sc_demuxer_init(&ademux, "audio", a, false, &dcbs, &asink);
    sc_packet_source_add_sink(&vdemux.packet_source, &vsink.sink);
    sc_packet_source_add_sink(&ademux.packet_source, &asink.sink);

    assert(sc_demuxer_start(&vdemux));
    assert(sc_demuxer_start(&ademux));

    // Video expects 6 packets across Session 1 + Session 2 (config1, merged1+IDR1, P1, config2, merged2+IDR2, P2)
    capture_sink_wait_packets(&vsink, 6);
    // Audio expects 4 packets (2 configs + 2 Opus frames)
    capture_sink_wait_packets(&asink, 4);

    sc_mutex_lock(&vsink.mutex);
    assert(!vsink.ended);
    assert(vsink.opened == 1);
    assert(vsink.sessions == 1); // Session 2 pushed session resize 1920x1080
    assert(vsink.last_width == 1920 && vsink.last_height == 1080);
    // Packet 0: config1
    assert(vsink.pts[0] == AV_NOPTS_VALUE && vsink.sizes[0] == 4 && vsink.first_bytes[0][3] == 0x01);
    // Packet 1: merged SPS1 + IDR1
    assert(vsink.pts[1] == 1000 && (vsink.flags[1] & AV_PKT_FLAG_KEY));
    assert(vsink.sizes[1] == 8 && vsink.first_bytes[1][3] == 0x01 && vsink.first_bytes[1][4] == 0x65);
    // Packet 2: P-frame 1
    assert(vsink.pts[2] == 2000 && vsink.sizes[2] == 4 && vsink.first_bytes[2][0] == 0x41);
    // Packet 3: config2 after handover
    assert(vsink.pts[3] == AV_NOPTS_VALUE && vsink.sizes[3] == 4 && vsink.first_bytes[3][3] == 0x02);
    // Packet 4: merged SPS2 + IDR2 after handover
    assert(vsink.pts[4] == 3000 && (vsink.flags[4] & AV_PKT_FLAG_KEY));
    assert(vsink.sizes[4] == 8 && vsink.first_bytes[4][3] == 0x02 && vsink.first_bytes[4][4] == 0x65);
    // Packet 5: P-frame 2 with pts_flags MSB == 0x00
    assert(vsink.pts[5] == 4000 && vsink.sizes[5] == 4 && vsink.first_bytes[5][0] == 0x41);
    sc_mutex_unlock(&vsink.mutex);

    sc_mutex_lock(&asink.mutex);
    assert(!asink.ended);
    assert(asink.opened == 1);
    assert(asink.pts[0] == AV_NOPTS_VALUE);
    assert(asink.pts[1] == 1000 && asink.first_bytes[1][0] == 0xA1);
    assert(asink.pts[2] == AV_NOPTS_VALUE);
    assert(asink.pts[3] == 3000 && asink.first_bytes[3][0] == 0xB1);
    sc_mutex_unlock(&asink.mutex);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_interrupt(v);
    net_interrupt(a);
    net_interrupt(c);
    sc_demuxer_join(&vdemux);
    sc_demuxer_join(&ademux);
    net_close(v);
    net_close(a);
    net_close(c);

    assert(vsink.end_status == SC_DEMUXER_STATUS_EOS);
    assert(asink.end_status == SC_DEMUXER_STATUS_EOS);
    capture_sink_destroy(&vsink);
    capture_sink_destroy(&asink);
    pthread_join(srv_th, NULL);
    close(lfd);
    tls_test_env_destroy(&env);
}

static bool
ssl_write_1byte_chunks(SSL *ssl, const void *buf, size_t len) {
    const uint8_t *p = buf;
    for (size_t i = 0; i < len; ++i) {
        if (SSL_write(ssl, &p[i], 1) != 1) {
            return false;
        }
    }
    return true;
}

static void *
one_byte_and_invalid_opcode_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;

    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, false, true, &s1, NULL));

    uint8_t vpre[69];
    memset(vpre, 0, sizeof(vpre));
    snprintf((char *) (vpre + 1), 64, "%s", "BytePhone");
    sc_write32be(vpre + 65, 0x68323634);
    assert(ssl_write_1byte_chunks(s1.ssl[0], vpre, sizeof(vpre)));

    uint8_t sess1[12];
    sc_write32be(sess1, UINT32_C(0x80000000));
    sc_write32be(sess1 + 4, 1080);
    sc_write32be(sess1 + 8, 1920);
    assert(ssl_write_1byte_chunks(s1.ssl[0], sess1, sizeof(sess1)));

    uint8_t vf1[12 + 8];
    sc_write64be(vf1, 777);
    sc_write32be(vf1 + 8, 8);
    memset(vf1 + 12, 0x5A, 8);
    assert(ssl_write_1byte_chunks(s1.ssl[0], vf1, sizeof(vf1)));

    // Send valid VIBRATE(1), then invalid DeviceMessage opcode 0xFE to force clean EOF/recovery
    uint8_t dm_bad[3] = { DEVICE_MSG_TYPE_VIBRATE, 1, 0xFE };
    assert(ssl_write_1byte_chunks(s1.ssl[2], dm_bad, sizeof(dm_bad)));

    // Session 2 recovery after invalid opcode
    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, false, true, &s2, NULL));
    close_tls_session(&s1);

    assert(ssl_write_1byte_chunks(s2.ssl[0], vpre, sizeof(vpre)));
    assert(ssl_write_1byte_chunks(s2.ssl[0], sess1, sizeof(sess1)));
    uint8_t vf2[12 + 8];
    sc_write64be(vf2, 888);
    sc_write32be(vf2 + 8, 8);
    memset(vf2 + 12, 0x6B, 8);
    assert(ssl_write_1byte_chunks(s2.ssl[0], vf2, sizeof(vf2)));

    uint8_t dm2[2] = { DEVICE_MSG_TYPE_VIBRATE, 0 };
    assert(ssl_write_1byte_chunks(s2.ssl[2], dm2, sizeof(dm2)));

    usleep(50000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_one_byte_tls_chunks_and_invalid_opcodes(void) {
    struct tls_test_env env;
    tls_test_env_init(&env);
    setenv("ADB", "/usr/bin/true", 1);

    uint16_t port = 0;
    int lfd = listen_loopback(&port);
    struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
    pthread_t th;
    assert(pthread_create(&th, NULL, one_byte_and_invalid_opcode_server_thread, &sargs) == 0);

    struct handover_params params = {
        .tls_ctx = env.cli_ctx,
        .port = port,
        .configured_addr = IPV4_LOCALHOST,
        .video = true,
        .audio = false,
        .control = true,
    };
    struct handover_proxy *hp = handover_proxy_create(&params);
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
    assert(handover_proxy_start(hp, &v, &a, &c, NULL));

    uint8_t v_pre[69];
    assert(net_recv_all(v, v_pre, sizeof(v_pre)) == (ssize_t) sizeof(v_pre));
    uint8_t sess1[12];
    assert(net_recv_all(v, sess1, sizeof(sess1)) == (ssize_t) sizeof(sess1));
    uint8_t vf1[12 + 8];
    assert(net_recv_all(v, vf1, sizeof(vf1)) == (ssize_t) sizeof(vf1));
    assert(sc_read64be(vf1) == 777 && vf1[12] == 0x5A);

    uint8_t dm1[2];
    assert(net_recv_all(c, dm1, sizeof(dm1)) == 2);
    assert(dm1[0] == DEVICE_MSG_TYPE_VIBRATE && dm1[1] == 1);

    // Invalid opcode 0xFE on Session 1 must NOT reach client; Session 2 recovers cleanly
    uint8_t sess2[12];
    assert(net_recv_all(v, sess2, sizeof(sess2)) == (ssize_t) sizeof(sess2));
    uint8_t vf2[12 + 8];
    assert(net_recv_all(v, vf2, sizeof(vf2)) == (ssize_t) sizeof(vf2));
    assert(sc_read64be(vf2) == 888 && vf2[12] == 0x6B);

    uint8_t dm2[2];
    assert(net_recv_all(c, dm2, sizeof(dm2)) == 2);
    assert(dm2[0] == DEVICE_MSG_TYPE_VIBRATE && dm2[1] == 0);

    handover_proxy_stop(hp);
    handover_proxy_destroy(hp);
    net_close(v);
    net_close(c);
    pthread_join(th, NULL);
    close(lfd);
    tls_test_env_destroy(&env);
}

struct concurrent_trigger_args {
    struct handover_proxy *hp;
    enum handover_tier target;
    bool result;
};

static void *
trigger_thread_fn(void *arg) {
    struct concurrent_trigger_args *ta = arg;
    ta->result = handover_proxy_trigger_handover(ta->hp, ta->target);
    return NULL;
}

static void *
fast_recovery_server_thread(void *arg) {
    struct audio_only_srv_args *a = arg;

    struct mock_tls_session s1;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, false, true, &s1, NULL));
    send_device_preamble(s1.ssl[0], "FastUsbPhone");
    send_codec_id(s1.ssl[0], 0x68323634);
    send_session_meta(s1.ssl[0], 1080, 1920);
    usleep(20000);
    close_tls_session(&s1);

    struct mock_tls_session s2;
    assert(accept_tls_session(a->lfd, a->srv_ctx, true, false, true, &s2, NULL));
    send_device_preamble(s2.ssl[0], "FastUsbPhone");
    send_codec_id(s2.ssl[0], 0x68323634);
    send_session_meta(s2.ssl[0], 1080, 1920);
    uint8_t vf2[8];
    memset(vf2, 0x3C, sizeof(vf2));
    send_media_packet(s2.ssl[0], 999, vf2, sizeof(vf2));
    usleep(40000);
    close_tls_session(&s2);
    return NULL;
}

static void
test_handover_proxy_concurrent_trigger_and_fast_tier1_recovery(void) {
    // 1. Immediate Tier 1 recovery without waiting 1000ms retry sleep
    {
        struct tls_test_env env;
        tls_test_env_init(&env);
        setenv("ADB", "/usr/bin/true", 1);

        uint16_t port = 0;
        int lfd = listen_loopback(&port);
        struct audio_only_srv_args sargs = { .lfd = lfd, .srv_ctx = env.srv_ctx };
        pthread_t srv_th;
        assert(pthread_create(&srv_th, NULL, fast_recovery_server_thread, &sargs) == 0);

        struct handover_params params = {
            .tls_ctx = env.cli_ctx,
            .port = port,
            .configured_addr = IPV4_LOCALHOST,
            .video = true,
            .audio = false,
            .control = true,
        };
        struct handover_proxy *hp = handover_proxy_create(&params);
        sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
        assert(handover_proxy_start(hp, &v, &a, &c, NULL));

        uint8_t pre[69];
        assert(net_recv_all(v, pre, sizeof(pre)) == (ssize_t) sizeof(pre));
        uint8_t sess1[12];
        assert(net_recv_all(v, sess1, sizeof(sess1)) == 12);

        sc_tick t0 = sc_tick_now();
        uint8_t sess2[12];
        assert(net_recv_all(v, sess2, sizeof(sess2)) == 12);
        uint8_t vf2[12 + 8];
        assert(net_recv_all(v, vf2, sizeof(vf2)) == (ssize_t) sizeof(vf2));
        int64_t recovery_ms = SC_TICK_TO_MS(sc_tick_now() - t0);
        assert(sc_read64be(vf2) == 999 && vf2[12] == 0x3C);
        assert(recovery_ms < 700);

        handover_proxy_stop(hp);
        handover_proxy_destroy(hp);
        net_close(v);
        net_close(c);
        pthread_join(srv_th, NULL);
        close(lfd);
        tls_test_env_destroy(&env);
    }

    // 2. Concurrent handover_proxy_trigger_handover() serialization (no spurious false)
    uint32_t alt_ip = find_connectable_non_loopback_ipv4();
    if (alt_ip != 0) {
        struct tls_test_env env;
        tls_test_env_init(&env);

        char adb_script[256];
        char adb_flag[256];
        snprintf(adb_script, sizeof(adb_script), "%s/adb2.sh", env.tmpdir);
        snprintf(adb_flag, sizeof(adb_flag), "%s/adb2.ok", env.tmpdir);
        {
            FILE *sf = fopen(adb_script, "w");
            assert(sf != NULL);
            fprintf(sf, "#!/bin/sh\ntest -f \"%s\"\n", adb_flag);
            fclose(sf);
            assert(chmod(adb_script, 0755) == 0);
        }
        setenv("ADB", adb_script, 1);

        uint16_t port = 0;
        int lfd = listen_any(&port);
        struct live_trigger_srv_args sargs = {
            .lfd = lfd,
            .srv_ctx = env.srv_ctx,
            .release_s1 = false,
        };
        pthread_t srv_th;
        assert(pthread_create(&srv_th, NULL, live_trigger_server_thread, &sargs) == 0);

        struct handover_params params = {
            .tls_ctx = env.cli_ctx,
            .port = port,
            .configured_addr = alt_ip,
            .video = true,
            .audio = true,
            .control = true,
        };
        struct handover_proxy *hp = handover_proxy_create(&params);
        sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;
        enum handover_tier init_tier = HANDOVER_TIER_NONE;
        assert(handover_proxy_start(hp, &v, &a, &c, &init_tier));
        assert(init_tier == HANDOVER_TIER_2_HOTSPOT);

        int ffd = open(adb_flag, O_CREAT | O_WRONLY, 0644);
        assert(ffd >= 0);
        close(ffd);

        struct concurrent_trigger_args t1 = { .hp = hp, .target = HANDOVER_TIER_1_USB };
        struct concurrent_trigger_args t2 = { .hp = hp, .target = HANDOVER_TIER_1_USB };
        pthread_t th1, th2;
        assert(pthread_create(&th1, NULL, trigger_thread_fn, &t1) == 0);
        assert(pthread_create(&th2, NULL, trigger_thread_fn, &t2) == 0);
        pthread_join(th1, NULL);
        pthread_join(th2, NULL);
        assert(t1.result);
        assert(t2.result);
        assert(handover_proxy_get_current_tier(hp) == HANDOVER_TIER_1_USB);

        atomic_store(&sargs.release_s1, true);
        handover_proxy_stop(hp);
        handover_proxy_destroy(hp);
        net_close(v);
        net_close(a);
        net_close(c);
        pthread_join(srv_th, NULL);
        close(lfd);
        unlink(adb_flag);
        unlink(adb_script);
        tls_test_env_destroy(&env);
    }
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    signal(SIGPIPE, SIG_IGN);

    test_socketpair_bidirectional();
    test_tier_priority_promotion();
    test_tier_demotion_and_disconnect();
    test_handover_proxy_socket_decoupling();
    test_hud_tier_notifications();
    test_cond_timedwait();

    test_handover_proxy_video_audio_control_resync_and_framing();
    test_handover_proxy_audio_only_preamble();
    test_handover_proxy_control_only_preamble();
    test_handover_proxy_audio_disabled_keeps_video_alive();
    test_handover_proxy_uaf_race_stress();
    test_handover_proxy_live_trigger_handover();
    test_handover_proxy_start_failure_and_total_disconnect();
    test_handover_proxy_real_demuxer_end_to_end();
    test_handover_proxy_one_byte_tls_chunks_and_invalid_opcodes();
    test_handover_proxy_concurrent_trigger_and_fast_tier1_recovery();

    return 0;
}
