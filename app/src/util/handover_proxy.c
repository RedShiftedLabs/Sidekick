#include "handover_proxy.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdatomic.h>
#include <unistd.h>
#include <arpa/inet.h>

#include "util/log.h"
#include "util/net_intr.h"
#include "util/p2p_macos.h"
#include "util/thread.h"
#include "util/tick.h"
#include "util/tls.h"
#include "util/webrtc_bridge.h"

#define SC_HANDOVER_PROBE_TIMEOUT_MS 300
#define SC_HANDOVER_CONNECT_TIMEOUT_MS 2500
#define SC_HANDOVER_WATCHER_INTERVAL_MS 1000

struct sc_handover_proxy {
    struct sc_handover_params params;

    // Sockets exposed to scrcpy (local client ends of socketpairs)
    sc_socket local_client_video;
    sc_socket local_client_audio;
    sc_socket local_client_control;

    // Local server ends held by the proxy forwarders
    sc_socket local_server_video;
    sc_socket local_server_audio;
    sc_socket local_server_control;

    // Active upstream mTLS sockets connected to Android
    sc_socket upstream_video;
    sc_socket upstream_audio;
    sc_socket upstream_control;

    // WebRTC bridge instance for Tier 3
    struct sc_webrtc_bridge *webrtc_bridge;
    uint16_t webrtc_port;

    // State & synchronization
    atomic_int current_tier; // enum sc_handover_tier
    atomic_bool stopped;
    atomic_bool in_handover;
    atomic_bool upstream_eof_flag;
    bool initial_connected;

    sc_mutex mutex;
    sc_cond cond_upstream_ready;
    sc_cond cond_watcher;

    // Threads
    sc_thread thread_video;
    sc_thread thread_audio;
    sc_thread thread_control_in;
    sc_thread thread_control_out;
    sc_thread thread_watcher;

    bool thread_video_started;
    bool thread_audio_started;
    bool thread_control_in_started;
    bool thread_control_out_started;
    bool thread_watcher_started;
};

static void
sc_handover_proxy_on_upstream_eof(struct sc_handover_proxy *hp, sc_socket sock) {
    sc_mutex_lock(&hp->mutex);
    if (!atomic_load(&hp->stopped) && !atomic_load(&hp->in_handover)) {
        if (sock == hp->upstream_video || sock == hp->upstream_audio || sock == hp->upstream_control) {
            atomic_store(&hp->upstream_eof_flag, true);
            sc_cond_signal(&hp->cond_watcher);
        }
    }
    sc_mutex_unlock(&hp->mutex);
}

static int
run_forwarder_video(void *data) {
    struct sc_handover_proxy *hp = data;
    uint8_t buf[65536];

    while (!atomic_load(&hp->stopped)) {
        sc_socket upstream = SC_SOCKET_NONE;

        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) &&
               (hp->upstream_video == SC_SOCKET_NONE || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        upstream = hp->upstream_video;
        sc_mutex_unlock(&hp->mutex);

        ssize_t r = net_recv(upstream, buf, sizeof(buf));
        if (r <= 0) {
            sc_handover_proxy_on_upstream_eof(hp, upstream);
            continue;
        }

        if (hp->local_server_video != SC_SOCKET_NONE) {
            ssize_t w = net_send_all(hp->local_server_video, buf, (size_t) r);
            if (w < 0) {
                // Client closed local socket (scrcpy is terminating)
                break;
            }
        }
    }
    return 0;
}

static int
run_forwarder_audio(void *data) {
    struct sc_handover_proxy *hp = data;
    uint8_t buf[65536];

    while (!atomic_load(&hp->stopped)) {
        sc_socket upstream = SC_SOCKET_NONE;

        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) &&
               (hp->upstream_audio == SC_SOCKET_NONE || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        upstream = hp->upstream_audio;
        sc_mutex_unlock(&hp->mutex);

        ssize_t r = net_recv(upstream, buf, sizeof(buf));
        if (r <= 0) {
            sc_handover_proxy_on_upstream_eof(hp, upstream);
            continue;
        }

        if (hp->local_server_audio != SC_SOCKET_NONE) {
            ssize_t w = net_send_all(hp->local_server_audio, buf, (size_t) r);
            if (w < 0) {
                break;
            }
        }
    }
    return 0;
}

static int
run_forwarder_control_in(void *data) {
    struct sc_handover_proxy *hp = data;
    uint8_t buf[4096];

    while (!atomic_load(&hp->stopped)) {
        sc_socket upstream = SC_SOCKET_NONE;

        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) &&
               (hp->upstream_control == SC_SOCKET_NONE || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        upstream = hp->upstream_control;
        sc_mutex_unlock(&hp->mutex);

        ssize_t r = net_recv(upstream, buf, sizeof(buf));
        if (r <= 0) {
            sc_handover_proxy_on_upstream_eof(hp, upstream);
            continue;
        }

        if (hp->local_server_control != SC_SOCKET_NONE) {
            ssize_t w = net_send_all(hp->local_server_control, buf, (size_t) r);
            if (w < 0) {
                break;
            }
        }
    }
    return 0;
}

static int
run_forwarder_control_out(void *data) {
    struct sc_handover_proxy *hp = data;
    uint8_t buf[4096];

    while (!atomic_load(&hp->stopped)) {
        if (hp->local_server_control == SC_SOCKET_NONE) {
            break;
        }
        ssize_t r = net_recv(hp->local_server_control, buf, sizeof(buf));
        if (r <= 0) {
            break;
        }

        sc_mutex_lock(&hp->mutex);
        sc_socket upstream = hp->upstream_control;
        if (upstream != SC_SOCKET_NONE && !atomic_load(&hp->upstream_eof_flag)) {
            net_send_all(upstream, buf, (size_t) r);
        }
        sc_mutex_unlock(&hp->mutex);
    }
    return 0;
}

static bool
probe_tier_1(struct sc_handover_proxy *hp) {
    uint32_t loopback_ip = 0x7F000001;
    sc_socket s = net_socket();
    if (s == SC_SOCKET_NONE) {
        return false;
    }
    bool ok = net_connect_timeout(s, loopback_ip, hp->params.port, SC_HANDOVER_PROBE_TIMEOUT_MS);
    net_close(s);
    if (ok) {
        return true;
    }

    int ret = system("/opt/homebrew/bin/adb forward tcp:27183 tcp:27183 >/dev/null 2>&1 || adb forward tcp:27183 tcp:27183 >/dev/null 2>&1");
    (void) ret;

    s = net_socket();
    if (s == SC_SOCKET_NONE) {
        return false;
    }
    ok = net_connect_timeout(s, loopback_ip, hp->params.port, SC_HANDOVER_PROBE_TIMEOUT_MS);
    net_close(s);
    return ok;
}

static bool
probe_tier_2(struct sc_handover_proxy *hp, uint32_t *out_addr) {
    uint32_t gw_ip = 0;
    if (sc_p2p_macos_wifi_gateway_ipv4(&gw_ip) && gw_ip != 0 && gw_ip != 0x7F000001) {
        sc_socket s = net_socket();
        if (s != SC_SOCKET_NONE) {
            bool ok = net_connect_timeout(s, gw_ip, hp->params.port, SC_HANDOVER_PROBE_TIMEOUT_MS);
            net_close(s);
            if (ok) {
                if (out_addr) *out_addr = gw_ip;
                return true;
            }
        }
    }
    if (hp->params.configured_addr != 0 && hp->params.configured_addr != 0x7F000001) {
        sc_socket s = net_socket();
        if (s != SC_SOCKET_NONE) {
            bool ok = net_connect_timeout(s, hp->params.configured_addr, hp->params.port, SC_HANDOVER_PROBE_TIMEOUT_MS);
            net_close(s);
            if (ok) {
                if (out_addr) *out_addr = hp->params.configured_addr;
                return true;
            }
        }
    }
    return false;
}

static bool
connect_tier_mTLS(struct sc_handover_proxy *hp,
                  enum sc_handover_tier tier,
                  sc_socket *out_v,
                  sc_socket *out_a,
                  sc_socket *out_c) {
    uint32_t addr = 0;
    uint16_t port = hp->params.port;

    if (tier == SC_HANDOVER_TIER_1_USB) {
        addr = 0x7F000001;
        port = hp->params.port;
        int r = system("/opt/homebrew/bin/adb forward tcp:27183 tcp:27183 >/dev/null 2>&1 || adb forward tcp:27183 tcp:27183 >/dev/null 2>&1");
        (void) r;
    } else if (tier == SC_HANDOVER_TIER_2_HOTSPOT) {
        if (!probe_tier_2(hp, &addr)) {
            return false;
        }
        port = hp->params.port;
    } else if (tier == SC_HANDOVER_TIER_3_WEBRTC) {
        if (!hp->webrtc_bridge) {
            struct sc_webrtc_config wcfg = {
                .stun_server = SC_WEBRTC_DEFAULT_STUN,
                .cloud_backend = hp->params.cloud_backend ? hp->params.cloud_backend : "",
                .user_id = hp->params.cloud_user_id ? hp->params.cloud_user_id : "",
                .peer_device_id = hp->params.peer_device_id ? hp->params.peer_device_id : "android_peer",
                .ble_key_path = hp->params.ble_key_path ? hp->params.ble_key_path : "",
                .ble_counter_path = hp->params.ble_counter_path ? hp->params.ble_counter_path : "",
                .timeout_ms = SC_WEBRTC_DEFAULT_TIMEOUT_MS,
            };
            hp->webrtc_bridge = sc_webrtc_bridge_create(&wcfg);
            if (!hp->webrtc_bridge || !sc_webrtc_bridge_start(hp->webrtc_bridge, &hp->webrtc_port)) {
                if (hp->webrtc_bridge) {
                    sc_webrtc_bridge_destroy(hp->webrtc_bridge);
                    hp->webrtc_bridge = NULL;
                }
                return false;
            }
        }
        addr = 0x7F000001;
        port = hp->webrtc_port;
    } else {
        return false;
    }

    sc_socket v = SC_SOCKET_NONE;
    sc_socket a = SC_SOCKET_NONE;
    sc_socket c = SC_SOCKET_NONE;

    if (hp->params.video) {
        v = sc_tls_connect_stream(hp->params.intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_VIDEO, SC_HANDOVER_CONNECT_TIMEOUT_MS);
        if (v == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    if (hp->params.audio) {
        a = sc_tls_connect_stream(hp->params.intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_AUDIO, SC_HANDOVER_CONNECT_TIMEOUT_MS);
        if (a == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    if (hp->params.control) {
        c = sc_tls_connect_stream(hp->params.intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_CONTROL, SC_HANDOVER_CONNECT_TIMEOUT_MS);
        if (c == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    *out_v = v;
    *out_a = a;
    *out_c = c;
    return true;

fail:
    if (v != SC_SOCKET_NONE) { net_interrupt(v); net_close(v); }
    if (a != SC_SOCKET_NONE) { net_interrupt(a); net_close(a); }
    if (c != SC_SOCKET_NONE) { net_interrupt(c); net_close(c); }
    return false;
}

bool
sc_handover_proxy_trigger_handover(struct sc_handover_proxy *hp,
                                   enum sc_handover_tier target_tier) {
    if (atomic_load(&hp->stopped)) {
        return false;
    }

    bool expected = false;
    if (!atomic_compare_exchange_strong(&hp->in_handover, &expected, true)) {
        return false;
    }

    enum sc_handover_tier old_tier = atomic_load(&hp->current_tier);
    if (target_tier == old_tier && !atomic_load(&hp->upstream_eof_flag)) {
        atomic_store(&hp->in_handover, false);
        return true;
    }

    LOGI("[Handover Proxy] Connecting new upstream streams on Tier %d (%s)...",
         (int) target_tier,
         target_tier == SC_HANDOVER_TIER_1_USB ? "Wired USB" :
         target_tier == SC_HANDOVER_TIER_2_HOTSPOT ? "5 GHz Hotspot" : "WebRTC");

    sc_socket new_v = SC_SOCKET_NONE;
    sc_socket new_a = SC_SOCKET_NONE;
    sc_socket new_c = SC_SOCKET_NONE;

    if (!connect_tier_mTLS(hp, target_tier, &new_v, &new_a, &new_c)) {
        LOGW("[Handover Proxy] Failed to connect streams on Tier %d", (int) target_tier);
        atomic_store(&hp->in_handover, false);
        return false;
    }

    // Request immediate IDR keyframe from Android encoder via control stream
    uint8_t reset_cmd = 17; // SC_CONTROL_MSG_TYPE_RESET_VIDEO
    if (new_c != SC_SOCKET_NONE) {
        net_send_all(new_c, &reset_cmd, 1);
    }
    if (hp->upstream_control != SC_SOCKET_NONE) {
        net_send_all(hp->upstream_control, &reset_cmd, 1);
    }

    // Drain initial session preamble if Android started a new session
    if (new_v != SC_SOCKET_NONE) {
        uint8_t first_byte = 0;
        ssize_t r = net_recv_all(new_v, &first_byte, 1);
        if (r == 1) {
            if (first_byte == 0x00) {
                // Dummy byte received; drain 64-byte device name and 4-byte codec id
                uint8_t drain[68];
                net_recv_all(new_v, drain, sizeof(drain));
            } else {
                // Direct packet byte (e.g. 0x80 session header); push to local_server_video
                if (hp->local_server_video != SC_SOCKET_NONE) {
                    net_send_all(hp->local_server_video, &first_byte, 1);
                }
            }
        }
    }

    if (new_a != SC_SOCKET_NONE) {
        uint8_t audio_header[4];
        ssize_t r = net_recv_all(new_a, audio_header, 4);
        if (r == 4) {
            uint32_t id = ((uint32_t)audio_header[0] << 24) |
                          ((uint32_t)audio_header[1] << 16) |
                          ((uint32_t)audio_header[2] << 8)  |
                          (uint32_t)audio_header[3];
            if (id != 0x6f707573 && id != 0x666c6163 && id != 0x00726177 && id != 0x00616163) {
                if (hp->local_server_audio != SC_SOCKET_NONE) {
                    net_send_all(hp->local_server_audio, audio_header, 4);
                }
            }
        }
    }

    // Atomically swap upstream sockets
    sc_mutex_lock(&hp->mutex);
    sc_socket old_v = hp->upstream_video;
    sc_socket old_a = hp->upstream_audio;
    sc_socket old_c = hp->upstream_control;

    hp->upstream_video = new_v;
    hp->upstream_audio = new_a;
    hp->upstream_control = new_c;
    atomic_store(&hp->current_tier, target_tier);
    atomic_store(&hp->upstream_eof_flag, false);

    sc_cond_broadcast(&hp->cond_upstream_ready);
    sc_mutex_unlock(&hp->mutex);

    // Gracefully interrupt and close old sockets
    if (old_v != SC_SOCKET_NONE) { net_interrupt(old_v); net_close(old_v); }
    if (old_a != SC_SOCKET_NONE) { net_interrupt(old_a); net_close(old_a); }
    if (old_c != SC_SOCKET_NONE) { net_interrupt(old_c); net_close(old_c); }

    // If leaving Tier 3, tear down WebRTC bridge to conserve power
    if (target_tier != SC_HANDOVER_TIER_3_WEBRTC && hp->webrtc_bridge) {
        sc_webrtc_bridge_destroy(hp->webrtc_bridge);
        hp->webrtc_bridge = NULL;
        hp->webrtc_port = 0;
    }

    // Show native macOS HUD pill
    sc_ui_macos_show_handover_hud(target_tier);
    LOGI("[Handover Proxy] Handover complete! Switched from Tier %d -> Tier %d",
         (int) old_tier, (int) target_tier);

    atomic_store(&hp->in_handover, false);
    return true;
}

static int
run_watcher(void *data) {
    struct sc_handover_proxy *hp = data;

    while (!atomic_load(&hp->stopped)) {
        sc_mutex_lock(&hp->mutex);
        sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(SC_HANDOVER_WATCHER_INTERVAL_MS);
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->upstream_eof_flag)) {
            if (!sc_cond_timedwait(&hp->cond_watcher, &hp->mutex, deadline)) {
                break; // timeout reached
            }
        }
        sc_mutex_unlock(&hp->mutex);

        if (atomic_load(&hp->stopped)) {
            break;
        }

        enum sc_handover_tier cur = atomic_load(&hp->current_tier);
        bool upstream_dead = atomic_load(&hp->upstream_eof_flag);

        // Priority 1: Check Tier 1 promote
        if (cur != SC_HANDOVER_TIER_1_USB) {
            if (probe_tier_1(hp)) {
                LOGI("[Handover Watcher] Tier 1 (USB) detected; promoting from Tier %d -> Tier 1", (int) cur);
                if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_1_USB)) {
                    continue;
                }
            }
        }

        // Priority 2: If on Tier 3, check Tier 2 promote
        if (cur == SC_HANDOVER_TIER_3_WEBRTC) {
            uint32_t gw_ip = 0;
            if (probe_tier_2(hp, &gw_ip)) {
                LOGI("[Handover Watcher] Tier 2 (Hotspot) detected; promoting from Tier 3 -> Tier 2");
                if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_2_HOTSPOT)) {
                    continue;
                }
            }
        }

        // Demote on dead upstream
        if (upstream_dead) {
            LOGW("[Handover Watcher] Active upstream link on Tier %d failed; attempting demotion...", (int) cur);
            bool recovered = false;

            if (cur != SC_HANDOVER_TIER_1_USB && probe_tier_1(hp)) {
                if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_1_USB)) {
                    recovered = true;
                }
            }

            if (!recovered && cur != SC_HANDOVER_TIER_2_HOTSPOT) {
                uint32_t gw_ip = 0;
                if (probe_tier_2(hp, &gw_ip)) {
                    if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_2_HOTSPOT)) {
                        recovered = true;
                    }
                }
            }

            if (!recovered && cur != SC_HANDOVER_TIER_3_WEBRTC) {
                LOGI("[Handover Watcher] Demoting to Tier 3 (WebRTC DataChannel)...");
                if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_3_WEBRTC)) {
                    recovered = true;
                }
            }

            if (!recovered) {
                int retries = 5;
                while (retries-- > 0 && !atomic_load(&hp->stopped) && !recovered) {
                    sc_tick retry_deadline = sc_tick_now() + SC_TICK_FROM_MS(1000);
                    sc_mutex_lock(&hp->mutex);
                    sc_cond_timedwait(&hp->cond_watcher, &hp->mutex, retry_deadline);
                    sc_mutex_unlock(&hp->mutex);

                    if (probe_tier_1(hp) && sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_1_USB)) {
                        recovered = true;
                        break;
                    }
                    uint32_t gw = 0;
                    if (probe_tier_2(hp, &gw) && sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_2_HOTSPOT)) {
                        recovered = true;
                        break;
                    }
                    if (sc_handover_proxy_trigger_handover(hp, SC_HANDOVER_TIER_3_WEBRTC)) {
                        recovered = true;
                        break;
                    }
                }
            }

            if (!recovered) {
                LOGE("[Handover Watcher] All tiers unavailable (i ∉ {1, 2, 3}); triggering disconnection");
                sc_mutex_lock(&hp->mutex);
                if (hp->local_server_video != SC_SOCKET_NONE) {
                    net_interrupt(hp->local_server_video);
                    net_close(hp->local_server_video);
                    hp->local_server_video = SC_SOCKET_NONE;
                }
                if (hp->local_server_audio != SC_SOCKET_NONE) {
                    net_interrupt(hp->local_server_audio);
                    net_close(hp->local_server_audio);
                    hp->local_server_audio = SC_SOCKET_NONE;
                }
                if (hp->local_server_control != SC_SOCKET_NONE) {
                    net_interrupt(hp->local_server_control);
                    net_close(hp->local_server_control);
                    hp->local_server_control = SC_SOCKET_NONE;
                }
                sc_mutex_unlock(&hp->mutex);
                break;
            }
        }
    }
    return 0;
}

struct sc_handover_proxy *
sc_handover_proxy_create(const struct sc_handover_params *params) {
    assert(params);
    assert(params->tls_ctx);

    struct sc_handover_proxy *hp = calloc(1, sizeof(*hp));
    if (!hp) {
        LOG_OOM();
        return NULL;
    }

    hp->params = *params;
    hp->params.peer_device_id = params->peer_device_id ? strdup(params->peer_device_id) : NULL;
    hp->params.cloud_backend = params->cloud_backend ? strdup(params->cloud_backend) : NULL;
    hp->params.cloud_user_id = params->cloud_user_id ? strdup(params->cloud_user_id) : NULL;
    hp->params.ble_key_path = params->ble_key_path ? strdup(params->ble_key_path) : NULL;
    hp->params.ble_counter_path = params->ble_counter_path ? strdup(params->ble_counter_path) : NULL;

    hp->local_client_video = SC_SOCKET_NONE;
    hp->local_server_video = SC_SOCKET_NONE;
    hp->local_client_audio = SC_SOCKET_NONE;
    hp->local_server_audio = SC_SOCKET_NONE;
    hp->local_client_control = SC_SOCKET_NONE;
    hp->local_server_control = SC_SOCKET_NONE;

    hp->upstream_video = SC_SOCKET_NONE;
    hp->upstream_audio = SC_SOCKET_NONE;
    hp->upstream_control = SC_SOCKET_NONE;

    atomic_init(&hp->current_tier, SC_HANDOVER_TIER_NONE);
    atomic_init(&hp->stopped, false);
    atomic_init(&hp->in_handover, false);
    atomic_init(&hp->upstream_eof_flag, false);

    if (!sc_mutex_init(&hp->mutex)) {
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.cloud_backend);
        free((void *) hp->params.cloud_user_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    if (!sc_cond_init(&hp->cond_upstream_ready)) {
        sc_mutex_destroy(&hp->mutex);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.cloud_backend);
        free((void *) hp->params.cloud_user_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    if (!sc_cond_init(&hp->cond_watcher)) {
        sc_cond_destroy(&hp->cond_upstream_ready);
        sc_mutex_destroy(&hp->mutex);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.cloud_backend);
        free((void *) hp->params.cloud_user_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    return hp;
}

bool
sc_handover_proxy_start(struct sc_handover_proxy *hp,
                        sc_socket *out_video,
                        sc_socket *out_audio,
                        sc_socket *out_control,
                        enum sc_handover_tier *out_initial_tier) {
    assert(hp);

    if (hp->params.video) {
        if (!net_socketpair(&hp->local_client_video, &hp->local_server_video)) {
            LOGE("Failed to create video socketpair");
            return false;
        }
    }
    if (hp->params.audio) {
        if (!net_socketpair(&hp->local_client_audio, &hp->local_server_audio)) {
            LOGE("Failed to create audio socketpair");
            return false;
        }
    }
    if (hp->params.control) {
        if (!net_socketpair(&hp->local_client_control, &hp->local_server_control)) {
            LOGE("Failed to create control socketpair");
            return false;
        }
    }

    enum sc_handover_tier established_tier = SC_HANDOVER_TIER_NONE;
    sc_socket v = SC_SOCKET_NONE, a = SC_SOCKET_NONE, c = SC_SOCKET_NONE;

    if (probe_tier_1(hp)) {
        LOGI("[Handover Proxy] Attempting initial connection on Tier 1 (USB)...");
        if (connect_tier_mTLS(hp, SC_HANDOVER_TIER_1_USB, &v, &a, &c)) {
            established_tier = SC_HANDOVER_TIER_1_USB;
            LOGI("[Handover Proxy] Connected initial streams on Tier 1 (USB)");
        }
    }

    if (established_tier == SC_HANDOVER_TIER_NONE) {
        uint32_t addr = 0;
        if (probe_tier_2(hp, &addr)) {
            LOGI("[Handover Proxy] Attempting initial connection on Tier 2 (Hotspot)...");
            if (connect_tier_mTLS(hp, SC_HANDOVER_TIER_2_HOTSPOT, &v, &a, &c)) {
                established_tier = SC_HANDOVER_TIER_2_HOTSPOT;
                LOGI("[Handover Proxy] Connected initial streams on Tier 2 (Hotspot)");
            }
        }
    }

    if (established_tier == SC_HANDOVER_TIER_NONE) {
        LOGI("[Handover Proxy] Attempting initial connection on Tier 3 (WebRTC DataChannel)...");
        if (connect_tier_mTLS(hp, SC_HANDOVER_TIER_3_WEBRTC, &v, &a, &c)) {
            established_tier = SC_HANDOVER_TIER_3_WEBRTC;
            LOGI("[Handover Proxy] Connected initial streams on Tier 3 (WebRTC DataChannel)");
        }
    }

    if (established_tier == SC_HANDOVER_TIER_NONE) {
        LOGE("[Handover Proxy] Could not connect on any tier (Tier 1 USB, Tier 2 Hotspot, Tier 3 WebRTC)");
        return false;
    }

    hp->upstream_video = v;
    hp->upstream_audio = a;
    hp->upstream_control = c;
    atomic_store(&hp->current_tier, established_tier);
    hp->initial_connected = true;

    if (hp->params.video) {
        if (!sc_thread_create(&hp->thread_video, run_forwarder_video, "sc-proxy-vid", hp)) {
            LOGE("Failed to spawn video forwarder thread");
            return false;
        }
        hp->thread_video_started = true;
    }

    if (hp->params.audio) {
        if (!sc_thread_create(&hp->thread_audio, run_forwarder_audio, "sc-proxy-aud", hp)) {
            LOGE("Failed to spawn audio forwarder thread");
            return false;
        }
        hp->thread_audio_started = true;
    }

    if (hp->params.control) {
        if (!sc_thread_create(&hp->thread_control_in, run_forwarder_control_in, "sc-proxy-ctlin", hp)) {
            LOGE("Failed to spawn control-in forwarder thread");
            return false;
        }
        hp->thread_control_in_started = true;

        if (!sc_thread_create(&hp->thread_control_out, run_forwarder_control_out, "sc-proxy-ctlout", hp)) {
            LOGE("Failed to spawn control-out forwarder thread");
            return false;
        }
        hp->thread_control_out_started = true;
    }

    if (!sc_thread_create(&hp->thread_watcher, run_watcher, "sc-proxy-watch", hp)) {
        LOGE("Failed to spawn handover watcher thread");
        return false;
    }
    hp->thread_watcher_started = true;

    if (out_video) *out_video = hp->local_client_video;
    if (out_audio) *out_audio = hp->local_client_audio;
    if (out_control) *out_control = hp->local_client_control;
    if (out_initial_tier) *out_initial_tier = established_tier;

    sc_ui_macos_show_handover_hud(established_tier);

    return true;
}

enum sc_handover_tier
sc_handover_proxy_get_current_tier(struct sc_handover_proxy *hp) {
    assert(hp);
    return atomic_load(&hp->current_tier);
}

void
sc_handover_proxy_stop(struct sc_handover_proxy *hp) {
    if (!hp || atomic_load(&hp->stopped)) {
        return;
    }

    atomic_store(&hp->stopped, true);

    sc_mutex_lock(&hp->mutex);
    sc_cond_broadcast(&hp->cond_upstream_ready);
    sc_cond_signal(&hp->cond_watcher);
    sc_mutex_unlock(&hp->mutex);

    if (hp->local_server_video != SC_SOCKET_NONE) {
        net_interrupt(hp->local_server_video);
    }
    if (hp->local_server_audio != SC_SOCKET_NONE) {
        net_interrupt(hp->local_server_audio);
    }
    if (hp->local_server_control != SC_SOCKET_NONE) {
        net_interrupt(hp->local_server_control);
    }

    sc_mutex_lock(&hp->mutex);
    if (hp->upstream_video != SC_SOCKET_NONE) {
        net_interrupt(hp->upstream_video);
    }
    if (hp->upstream_audio != SC_SOCKET_NONE) {
        net_interrupt(hp->upstream_audio);
    }
    if (hp->upstream_control != SC_SOCKET_NONE) {
        net_interrupt(hp->upstream_control);
    }
    sc_mutex_unlock(&hp->mutex);

    if (hp->thread_video_started) {
        sc_thread_join(&hp->thread_video, NULL);
        hp->thread_video_started = false;
    }
    if (hp->thread_audio_started) {
        sc_thread_join(&hp->thread_audio, NULL);
        hp->thread_audio_started = false;
    }
    if (hp->thread_control_in_started) {
        sc_thread_join(&hp->thread_control_in, NULL);
        hp->thread_control_in_started = false;
    }
    if (hp->thread_control_out_started) {
        sc_thread_join(&hp->thread_control_out, NULL);
        hp->thread_control_out_started = false;
    }
    if (hp->thread_watcher_started) {
        sc_thread_join(&hp->thread_watcher, NULL);
        hp->thread_watcher_started = false;
    }
}

void
sc_handover_proxy_destroy(struct sc_handover_proxy *hp) {
    if (!hp) {
        return;
    }

    sc_handover_proxy_stop(hp);

    if (hp->local_server_video != SC_SOCKET_NONE) {
        net_close(hp->local_server_video);
        hp->local_server_video = SC_SOCKET_NONE;
    }
    if (hp->local_server_audio != SC_SOCKET_NONE) {
        net_close(hp->local_server_audio);
        hp->local_server_audio = SC_SOCKET_NONE;
    }
    if (hp->local_server_control != SC_SOCKET_NONE) {
        net_close(hp->local_server_control);
        hp->local_server_control = SC_SOCKET_NONE;
    }

    if (hp->upstream_video != SC_SOCKET_NONE) {
        net_close(hp->upstream_video);
        hp->upstream_video = SC_SOCKET_NONE;
    }
    if (hp->upstream_audio != SC_SOCKET_NONE) {
        net_close(hp->upstream_audio);
        hp->upstream_audio = SC_SOCKET_NONE;
    }
    if (hp->upstream_control != SC_SOCKET_NONE) {
        net_close(hp->upstream_control);
        hp->upstream_control = SC_SOCKET_NONE;
    }

    if (hp->webrtc_bridge) {
        sc_webrtc_bridge_destroy(hp->webrtc_bridge);
        hp->webrtc_bridge = NULL;
    }

    free((void *) hp->params.peer_device_id);
    free((void *) hp->params.cloud_backend);
    free((void *) hp->params.cloud_user_id);
    free((void *) hp->params.ble_key_path);
    free((void *) hp->params.ble_counter_path);

    sc_mutex_destroy(&hp->mutex);
    sc_cond_destroy(&hp->cond_upstream_ready);
    sc_cond_destroy(&hp->cond_watcher);

    free(hp);
}
