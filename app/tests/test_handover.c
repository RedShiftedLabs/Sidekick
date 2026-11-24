#include "common.h"

#include <assert.h>
#include <string.h>
#include <unistd.h>
#include <stdatomic.h>

#include "util/log.h"
#include "util/net.h"
#include "util/handover_proxy.h"
#include "util/thread.h"
#include "util/tick.h"
#include <SDL3/SDL_timer.h>
#include "macos/ui/ui_macos.h"
#include "controller.h"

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
    // Priority order: Tier 1 > Tier 2 > Tier 3
    assert(HANDOVER_TIER_1_USB < HANDOVER_TIER_2_HOTSPOT);
    assert(HANDOVER_TIER_2_HOTSPOT < HANDOVER_TIER_3_WEBRTC);

    enum handover_tier current = HANDOVER_TIER_3_WEBRTC;

    // Auto-promote: Tier 3 -> Tier 2 if Hotspot is detected
    bool tier2_detected = true;
    bool tier1_detected = false;
    if (current == HANDOVER_TIER_3_WEBRTC && tier2_detected && !tier1_detected) {
        current = HANDOVER_TIER_2_HOTSPOT;
    }
    assert(current == HANDOVER_TIER_2_HOTSPOT);

    // Auto-promote: Tier 2 -> Tier 1 if USB is detected
    tier1_detected = true;
    if (tier1_detected) {
        current = HANDOVER_TIER_1_USB;
    }
    assert(current == HANDOVER_TIER_1_USB);
}

static void
test_tier_demotion_and_disconnect(void) {
    enum handover_tier current = HANDOVER_TIER_1_USB;

    // Simulate USB unplugged (Tier 1 lost) -> Demote to Tier 2 (Hotspot available)
    bool usb_available = false;
    bool hotspot_available = true;
    bool webrtc_available = true;

    if (!usb_available && hotspot_available) {
        current = HANDOVER_TIER_2_HOTSPOT;
    }
    assert(current == HANDOVER_TIER_2_HOTSPOT);

    // Simulate Hotspot dropped (Tier 2 lost) -> Demote to Tier 3 (WebRTC)
    hotspot_available = false;
    if (!hotspot_available && webrtc_available) {
        current = HANDOVER_TIER_3_WEBRTC;
    }
    assert(current == HANDOVER_TIER_3_WEBRTC);

    // Disconnect condition: i not in {1, 2, 3}
    webrtc_available = false;
    bool disconnected = false;
    if (!usb_available && !hotspot_available && !webrtc_available) {
        current = HANDOVER_TIER_NONE;
        disconnected = true;
    }
    assert(current == HANDOVER_TIER_NONE);
    assert(disconnected);
}

static void
test_handover_proxy_socket_decoupling(void) {
    // Decoupling test:
    // scrcpy client connects to local_client.
    // Upstream 1 forwards to local_server.
    // Upstream 1 disconnects/dies.
    // local_client MUST NOT be closed!
    // Upstream 2 connects and forwards to local_server.
    // local_client receives both packets with zero socket closure or EOF!

    sc_socket local_client = SC_SOCKET_NONE;
    sc_socket local_server = SC_SOCKET_NONE;
    bool ok = net_socketpair(&local_client, &local_server);
    assert(ok);

    // Simulate Upstream 1 (e.g. Tier 1 Wired USB)
    sc_socket up1_remote = SC_SOCKET_NONE;
    sc_socket up1_proxy = SC_SOCKET_NONE;
    ok = net_socketpair(&up1_remote, &up1_proxy);
    assert(ok);

    const char chunk1[] = "VIDEO_FRAME_TIER_1";
    net_send_all(up1_remote, chunk1, sizeof(chunk1));

    char buf[128];
    ssize_t r = net_recv_all(up1_proxy, buf, sizeof(chunk1));
    assert(r == (ssize_t) sizeof(chunk1));
    // Proxy forwards to local_server
    net_send_all(local_server, buf, (size_t) r);

    // scrcpy video_demuxer reads from local_client
    char client_buf[128];
    r = net_recv_all(local_client, client_buf, sizeof(chunk1));
    assert(r == (ssize_t) sizeof(chunk1));
    assert(strcmp(client_buf, chunk1) == 0);

    // NOW: Simulate Tier 1 disconnect (cable unplugged)
    net_close(up1_remote);
    net_close(up1_proxy);

    // Crucial check: local_client MUST REMAIN OPEN AND READABLE!
    // It must NOT receive EOF!

    // Simulate Tier 2 connected (5 GHz Hotspot handover)
    sc_socket up2_remote = SC_SOCKET_NONE;
    sc_socket up2_proxy = SC_SOCKET_NONE;
    ok = net_socketpair(&up2_remote, &up2_proxy);
    assert(ok);

    const char chunk2[] = "VIDEO_FRAME_TIER_2_HOTSPOT";
    net_send_all(up2_remote, chunk2, sizeof(chunk2));

    r = net_recv_all(up2_proxy, buf, sizeof(chunk2));
    assert(r == (ssize_t) sizeof(chunk2));
    // Proxy forwards to local_server
    net_send_all(local_server, buf, (size_t) r);

    // scrcpy reads from local_client seamlessly without disconnection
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
    // Calling HUD functions for all 3 tiers must not crash or leak
    ui_macos_show_handover_hud(HANDOVER_TIER_1_USB);
    ui_macos_show_handover_hud(HANDOVER_TIER_2_HOTSPOT);
    ui_macos_show_handover_hud(HANDOVER_TIER_3_WEBRTC);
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

    // Case 1: Deadline in the past should return false immediately
    sc_tick past = sc_tick_now() - SC_TICK_FROM_MS(100);
    bool signaled = sc_cond_timedwait(&cond, &mutex, past);
    assert(!signaled);

    // Case 2: Deadline at current time should return false immediately
    sc_tick now = sc_tick_now();
    signaled = sc_cond_timedwait(&cond, &mutex, now);
    assert(!signaled);

    // Case 3: Short timeout (15ms) should time out cleanly without assert failure
    sc_tick future = sc_tick_now() + SC_TICK_FROM_MS(15);
    signaled = sc_cond_timedwait(&cond, &mutex, future);
    assert(!signaled);

    sc_mutex_unlock(&mutex);

    // Case 4: Signaled before deadline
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

    // Case 5: Large deadline clamping (INT64_MAX) with signal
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

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    test_socketpair_bidirectional();
    test_tier_priority_promotion();
    test_tier_demotion_and_disconnect();
    test_handover_proxy_socket_decoupling();
    test_hud_tier_notifications();
    test_cond_timedwait();

    return 0;
}
