#include "handover_proxy.h"

#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>
#ifdef __APPLE__
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#endif

#include "control_msg.h"
#include "device_msg.h"
#include "macos/net/p2p_macos.h"
#include "util/binary.h"
#include "util/intr.h"
#include "util/log.h"
#include "util/net_intr.h"
#include "util/thread.h"
#include "util/tick.h"
#include "util/tls.h"

extern char **environ;

#define HANDOVER_CONNECT_TIMEOUT_MS 2500
#define HANDOVER_TIER2_GW_TIMEOUT_MS 800
#define HANDOVER_WATCHER_INTERVAL_MS 1000
#define HANDOVER_ADB_TIMEOUT_MS 1500
#define HANDOVER_TIER1_BACKOFF_MIN_MS 2000
#define HANDOVER_TIER1_BACKOFF_MAX_MS 30000
#define HANDOVER_MAX_PACKET_SIZE (16 * 1024 * 1024)
#define HANDOVER_VIDEO_BUF_INIT 65536
#define HANDOVER_DEVICE_META_SIZE 65 // 1B dummy + 64B device_name

struct hp_socket {
    sc_socket sock;
    atomic_int refs;
    bool preamble_done;
};

struct handover_proxy {
    struct handover_params params;

    // Sockets exposed to scrcpy (local client ends of socketpairs)
    sc_socket local_client_video;
    sc_socket local_client_audio;
    sc_socket local_client_control;

    // Local server ends held by the proxy forwarders (immutable while threads run)
    sc_socket local_server_video;
    sc_socket local_server_audio;
    sc_socket local_server_control;

    // Active upstream mTLS sockets connected to Android (refcounted, guarded by mutex)
    struct hp_socket *upstream_video;
    struct hp_socket *upstream_audio;
    struct hp_socket *upstream_control;

    // State & synchronization
    atomic_int current_tier; // enum handover_tier
    atomic_bool stopped;
    atomic_bool local_disconnected;
    atomic_bool upstream_eof_flag;
    atomic_uint_fast64_t upstream_gen;

    atomic_bool initial_video_preamble_sent;
    atomic_bool initial_audio_preamble_sent;
    atomic_bool initial_control_preamble_sent;
    atomic_bool audio_disabled;

    struct sc_intr connect_intr;
    bool connect_intr_initialized;

    sc_mutex mutex;
    sc_mutex handover_mutex;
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

static struct hp_socket *
hp_socket_create(sc_socket sock) {
    if (sock == SC_SOCKET_NONE) {
        return NULL;
    }
    struct hp_socket *hs = malloc(sizeof(*hs));
    if (!hs) {
        LOG_OOM();
        return NULL;
    }
    hs->sock = sock;
    atomic_init(&hs->refs, 1);
    hs->preamble_done = false;
    return hs;
}

static struct hp_socket *
hp_socket_retain_locked(struct hp_socket *hs) {
    if (hs) {
        atomic_fetch_add_explicit(&hs->refs, 1, memory_order_relaxed);
    }
    return hs;
}

static void
hp_socket_release(struct hp_socket *hs) {
    if (!hs) {
        return;
    }
    if (atomic_fetch_sub_explicit(&hs->refs, 1, memory_order_acq_rel) == 1) {
        if (hs->sock != SC_SOCKET_NONE) {
            net_close(hs->sock);
        }
        free(hs);
    }
}

static void
shutdown_local_sockets(struct handover_proxy *hp) {
    if (hp->local_server_video != SC_SOCKET_NONE) {
        net_shutdown(hp->local_server_video);
    }
    if (hp->local_server_audio != SC_SOCKET_NONE) {
        net_shutdown(hp->local_server_audio);
    }
    if (hp->local_server_control != SC_SOCKET_NONE) {
        net_shutdown(hp->local_server_control);
    }
}

static void
interrupt_all_upstreams(struct handover_proxy *hp) {
    sc_mutex_lock(&hp->mutex);
    struct hp_socket *v = hp_socket_retain_locked(hp->upstream_video);
    struct hp_socket *a = hp_socket_retain_locked(hp->upstream_audio);
    struct hp_socket *c = hp_socket_retain_locked(hp->upstream_control);
    sc_mutex_unlock(&hp->mutex);

    if (v) {
        net_interrupt(v->sock);
        hp_socket_release(v);
    }
    if (a) {
        net_interrupt(a->sock);
        hp_socket_release(a);
    }
    if (c) {
        net_interrupt(c->sock);
        hp_socket_release(c);
    }
}

static void
handover_proxy_on_upstream_eof(struct handover_proxy *hp, uint64_t gen) {
    sc_mutex_lock(&hp->mutex);
    if (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
            && atomic_load(&hp->upstream_gen) == gen) {
        atomic_store(&hp->upstream_eof_flag, true);
        sc_cond_signal(&hp->cond_watcher);
    }
    sc_mutex_unlock(&hp->mutex);
}

static void
mark_local_disconnected(struct handover_proxy *hp) {
    sc_mutex_lock(&hp->mutex);
    atomic_store(&hp->local_disconnected, true);
    sc_cond_broadcast(&hp->cond_upstream_ready);
    sc_cond_signal(&hp->cond_watcher);
    sc_mutex_unlock(&hp->mutex);
}

static bool
forward_or_drain_video_preamble(struct handover_proxy *hp,
                                struct hp_socket *hs,
                                bool *out_stop_stream) {
    *out_stop_stream = false;
    if (hs->preamble_done) {
        return true;
    }

    uint8_t prefix[HANDOVER_DEVICE_META_SIZE];
    if (net_recv_all(hs->sock, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)) {
        return false;
    }
    uint8_t codec_buf[4];
    if (net_recv_all(hs->sock, codec_buf, sizeof(codec_buf)) != (ssize_t) sizeof(codec_buf)) {
        return false;
    }

    uint32_t codec_id = sc_read32be(codec_buf);
    bool expected = false;
    if (atomic_compare_exchange_strong(&hp->initial_video_preamble_sent, &expected, true)) {
        if (net_send_all(hp->local_server_video, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)
                || net_send_all(hp->local_server_video, codec_buf, sizeof(codec_buf)) != (ssize_t) sizeof(codec_buf)) {
            mark_local_disconnected(hp);
            *out_stop_stream = true;
            return false;
        }
        if (codec_id == 0 || codec_id == 1) {
            *out_stop_stream = true;
            return false;
        }
    } else if (codec_id == 0 || codec_id == 1) {
        return false;
    }

    hs->preamble_done = true;
    return true;
}

static bool
forward_or_drain_audio_preamble(struct handover_proxy *hp,
                                struct hp_socket *hs,
                                bool *out_disable_audio) {
    *out_disable_audio = false;
    if (hs->preamble_done) {
        return true;
    }

    bool has_device_meta = !hp->params.video;
    uint8_t prefix[HANDOVER_DEVICE_META_SIZE];
    if (has_device_meta) {
        if (net_recv_all(hs->sock, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)) {
            return false;
        }
    }

    uint8_t codec_buf[4];
    if (net_recv_all(hs->sock, codec_buf, sizeof(codec_buf)) != (ssize_t) sizeof(codec_buf)) {
        return false;
    }

    uint32_t codec_id = sc_read32be(codec_buf);
    bool expected = false;
    if (atomic_compare_exchange_strong(&hp->initial_audio_preamble_sent, &expected, true)) {
        if (has_device_meta) {
            if (net_send_all(hp->local_server_audio, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)) {
                mark_local_disconnected(hp);
                *out_disable_audio = true;
                return false;
            }
        }
        if (net_send_all(hp->local_server_audio, codec_buf, sizeof(codec_buf)) != (ssize_t) sizeof(codec_buf)) {
            mark_local_disconnected(hp);
            *out_disable_audio = true;
            return false;
        }
        if (codec_id == 0 || codec_id == 1) {
            atomic_store(&hp->audio_disabled, true);
            *out_disable_audio = true;
            return false;
        }
    } else {
        if (codec_id == 0) {
            atomic_store(&hp->audio_disabled, true);
            *out_disable_audio = true;
            return false;
        }
        if (codec_id == 1) {
            return false;
        }
    }

    hs->preamble_done = true;
    return true;
}

static bool
forward_or_drain_control_preamble(struct handover_proxy *hp,
                                  struct hp_socket *hs,
                                  bool *out_local_error) {
    *out_local_error = false;
    if (hs->preamble_done) {
        return true;
    }

    if (!hp->params.video && !hp->params.audio) {
        uint8_t prefix[HANDOVER_DEVICE_META_SIZE];
        if (net_recv_all(hs->sock, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)) {
            return false;
        }
        bool expected = false;
        if (atomic_compare_exchange_strong(&hp->initial_control_preamble_sent, &expected, true)) {
            if (net_send_all(hp->local_server_control, prefix, sizeof(prefix)) != (ssize_t) sizeof(prefix)) {
                mark_local_disconnected(hp);
                *out_local_error = true;
                return false;
            }
        }
    }

    hs->preamble_done = true;
    return true;
}

static bool
read_complete_device_msg(sc_socket sock, uint8_t *buf, size_t max_size, size_t *out_len) {
    if (net_recv_all(sock, buf, 1) != 1) {
        return false;
    }

    uint8_t type = buf[0];
    switch (type) {
        case DEVICE_MSG_TYPE_CLIPBOARD: {
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            uint32_t len = sc_read32be(&buf[1]);
            if (len > max_size - 5) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 5, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 5 + (size_t) len;
            return true;
        }
        case DEVICE_MSG_TYPE_ACK_CLIPBOARD:
            if (net_recv_all(sock, buf + 1, 8) != 8) {
                return false;
            }
            *out_len = 9;
            return true;
        case DEVICE_MSG_TYPE_UHID_OUTPUT: {
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            uint16_t size = sc_read16be(&buf[3]);
            if (size > max_size - 5) {
                return false;
            }
            if (size > 0 && net_recv_all(sock, buf + 5, size) != (ssize_t) size) {
                return false;
            }
            *out_len = 5 + (size_t) size;
            return true;
        }
        case DEVICE_MSG_TYPE_FILE_BEGIN: {
            if (net_recv_all(sock, buf + 1, 13) != 13) {
                return false;
            }
            size_t name_len = buf[13];
            if (name_len > max_size - 14) {
                return false;
            }
            if (name_len > 0 && net_recv_all(sock, buf + 14, name_len) != (ssize_t) name_len) {
                return false;
            }
            *out_len = 14 + name_len;
            return true;
        }
        case DEVICE_MSG_TYPE_FILE_CHUNK: {
            if (net_recv_all(sock, buf + 1, 8) != 8) {
                return false;
            }
            uint32_t size = sc_read32be(&buf[5]);
            if (size > DEVICE_MSG_FILE_CHUNK_MAX_SIZE || size > max_size - 9) {
                return false;
            }
            if (size > 0 && net_recv_all(sock, buf + 9, size) != (ssize_t) size) {
                return false;
            }
            *out_len = 9 + (size_t) size;
            return true;
        }
        case DEVICE_MSG_TYPE_FILE_END:
            if (net_recv_all(sock, buf + 1, 5) != 5) {
                return false;
            }
            *out_len = 6;
            return true;
        case DEVICE_MSG_TYPE_FILE_LIST:
        case DEVICE_MSG_TYPE_APP_LIST:
        case DEVICE_MSG_TYPE_FILE_THUMB: {
            if (net_recv_all(sock, buf + 1, 8) != 8) {
                return false;
            }
            uint32_t len = sc_read32be(&buf[5]);
            if (len > max_size - 9) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 9, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 9 + (size_t) len;
            return true;
        }
        case DEVICE_MSG_TYPE_VIBRATE:
            if (net_recv_all(sock, buf + 1, 1) != 1) {
                return false;
            }
            *out_len = 2;
            return true;
        default:
            LOGW("[Handover Proxy] Unknown device message type: %u", (unsigned) type);
            return false;
    }
}

static bool
read_complete_control_msg(sc_socket sock, uint8_t *buf, size_t max_size, size_t *out_len) {
    if (net_recv_all(sock, buf, 1) != 1) {
        return false;
    }

    uint8_t type = buf[0];
    switch (type) {
        case SC_CONTROL_MSG_TYPE_INJECT_KEYCODE:
            if (net_recv_all(sock, buf + 1, 13) != 13) {
                return false;
            }
            *out_len = 14;
            return true;
        case SC_CONTROL_MSG_TYPE_INJECT_TEXT:
        case SC_CONTROL_MSG_TYPE_SCAN_FILE: {
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            uint32_t len = sc_read32be(&buf[1]);
            if (len > max_size - 5) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 5, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 5 + (size_t) len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT:
            if (net_recv_all(sock, buf + 1, 31) != 31) {
                return false;
            }
            *out_len = 32;
            return true;
        case SC_CONTROL_MSG_TYPE_INJECT_SCROLL_EVENT:
            if (net_recv_all(sock, buf + 1, 20) != 20) {
                return false;
            }
            *out_len = 21;
            return true;
        case SC_CONTROL_MSG_TYPE_BACK_OR_SCREEN_ON:
        case SC_CONTROL_MSG_TYPE_GET_CLIPBOARD:
        case SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER:
        case SC_CONTROL_MSG_TYPE_CAMERA_SET_TORCH:
            if (net_recv_all(sock, buf + 1, 1) != 1) {
                return false;
            }
            *out_len = 2;
            return true;
        case SC_CONTROL_MSG_TYPE_EXPAND_NOTIFICATION_PANEL:
        case SC_CONTROL_MSG_TYPE_EXPAND_SETTINGS_PANEL:
        case SC_CONTROL_MSG_TYPE_COLLAPSE_PANELS:
        case SC_CONTROL_MSG_TYPE_ROTATE_DEVICE:
        case SC_CONTROL_MSG_TYPE_OPEN_HARD_KEYBOARD_SETTINGS:
        case SC_CONTROL_MSG_TYPE_RESET_VIDEO:
        case SC_CONTROL_MSG_TYPE_CAMERA_ZOOM_IN:
        case SC_CONTROL_MSG_TYPE_CAMERA_ZOOM_OUT:
        case SC_CONTROL_MSG_TYPE_DISMISS_KEYGUARD:
            *out_len = 1;
            return true;
        case SC_CONTROL_MSG_TYPE_SET_CLIPBOARD: {
            if (net_recv_all(sock, buf + 1, 13) != 13) {
                return false;
            }
            uint32_t len = sc_read32be(&buf[10]);
            if (len > max_size - 14) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 14, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 14 + (size_t) len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_UHID_CREATE: {
            if (net_recv_all(sock, buf + 1, 7) != 7) {
                return false;
            }
            size_t name_len = buf[7];
            if (8 + name_len + 2 > max_size) {
                return false;
            }
            if (net_recv_all(sock, buf + 8, name_len + 2) != (ssize_t) (name_len + 2)) {
                return false;
            }
            uint16_t desc_len = sc_read16be(&buf[8 + name_len]);
            if (desc_len > max_size - (10 + name_len)) {
                return false;
            }
            if (desc_len > 0 && net_recv_all(sock, buf + 10 + name_len, desc_len) != (ssize_t) desc_len) {
                return false;
            }
            *out_len = 10 + name_len + (size_t) desc_len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_UHID_INPUT: {
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            uint16_t size = sc_read16be(&buf[3]);
            if (size > max_size - 5) {
                return false;
            }
            if (size > 0 && net_recv_all(sock, buf + 5, size) != (ssize_t) size) {
                return false;
            }
            *out_len = 5 + (size_t) size;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_UHID_DESTROY:
            if (net_recv_all(sock, buf + 1, 2) != 2) {
                return false;
            }
            *out_len = 3;
            return true;
        case SC_CONTROL_MSG_TYPE_START_APP: {
            if (net_recv_all(sock, buf + 1, 1) != 1) {
                return false;
            }
            size_t len = buf[1];
            if (len > max_size - 2) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 2, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 2 + len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_RESIZE_DISPLAY:
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            *out_len = 5;
            return true;
        case SC_CONTROL_MSG_TYPE_FILE_BEGIN: {
            if (net_recv_all(sock, buf + 1, 13) != 13) {
                return false;
            }
            size_t name_len = buf[13];
            if (name_len > max_size - 14) {
                return false;
            }
            if (name_len > 0 && net_recv_all(sock, buf + 14, name_len) != (ssize_t) name_len) {
                return false;
            }
            *out_len = 14 + name_len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_FILE_CHUNK: {
            if (net_recv_all(sock, buf + 1, 8) != 8) {
                return false;
            }
            uint32_t size = sc_read32be(&buf[5]);
            if (size > max_size - 9) {
                return false;
            }
            if (size > 0 && net_recv_all(sock, buf + 9, size) != (ssize_t) size) {
                return false;
            }
            *out_len = 9 + (size_t) size;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_FILE_END:
            if (net_recv_all(sock, buf + 1, 5) != 5) {
                return false;
            }
            *out_len = 6;
            return true;
        case SC_CONTROL_MSG_TYPE_FILE_LIST:
        case SC_CONTROL_MSG_TYPE_FILE_PULL:
        case SC_CONTROL_MSG_TYPE_GET_FILE_THUMB: {
            if (net_recv_all(sock, buf + 1, 8) != 8) {
                return false;
            }
            uint32_t len = sc_read32be(&buf[5]);
            if (len > max_size - 9) {
                return false;
            }
            if (len > 0 && net_recv_all(sock, buf + 9, len) != (ssize_t) len) {
                return false;
            }
            *out_len = 9 + (size_t) len;
            return true;
        }
        case SC_CONTROL_MSG_TYPE_LIST_APPS:
            if (net_recv_all(sock, buf + 1, 4) != 4) {
                return false;
            }
            *out_len = 5;
            return true;
        default:
            LOGW("[Handover Proxy] Unknown control message type: %u", (unsigned) type);
            return false;
    }
}

static int
run_forwarder_video(void *data) {
    struct handover_proxy *hp = data;
    size_t pkt_cap = HANDOVER_VIDEO_BUF_INIT;
    uint8_t *pkt_buf = malloc(pkt_cap);
    if (!pkt_buf) {
        LOG_OOM();
        return -1;
    }

    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && (hp->upstream_video == NULL || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        struct hp_socket *hs = hp_socket_retain_locked(hp->upstream_video);
        uint64_t gen = atomic_load(&hp->upstream_gen);
        sc_mutex_unlock(&hp->mutex);

        bool stop_stream = false;
        if (!forward_or_drain_video_preamble(hp, hs, &stop_stream)) {
            if (stop_stream) {
                hp_socket_release(hs);
                break;
            }
            handover_proxy_on_upstream_eof(hp, gen);
            hp_socket_release(hs);
            continue;
        }

        bool local_closed = false;
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && atomic_load_explicit(&hp->upstream_gen, memory_order_acquire) == gen) {
            uint8_t header[12];
            if (net_recv_all(hs->sock, header, sizeof(header)) != (ssize_t) sizeof(header)) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            if (header[0] & 0x80) {
                if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                    break;
                }
                if (net_send_all(hp->local_server_video, header, sizeof(header)) != (ssize_t) sizeof(header)) {
                    local_closed = true;
                    break;
                }
                continue;
            }

            uint32_t payload_len = sc_read32be(&header[8]);
            if (payload_len == 0 || payload_len > HANDOVER_MAX_PACKET_SIZE) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            size_t total_len = sizeof(header) + (size_t) payload_len;
            if (total_len > pkt_cap) {
                uint8_t *grown = realloc(pkt_buf, total_len);
                if (!grown) {
                    LOG_OOM();
                    local_closed = true;
                    break;
                }
                pkt_buf = grown;
                pkt_cap = total_len;
            }

            memcpy(pkt_buf, header, sizeof(header));
            if (net_recv_all(hs->sock, pkt_buf + sizeof(header), payload_len) != (ssize_t) payload_len) {
                // Discard incomplete packet without corrupting demuxer framing
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                break;
            }
            if (net_send_all(hp->local_server_video, pkt_buf, total_len) != (ssize_t) total_len) {
                local_closed = true;
                break;
            }
        }

        hp_socket_release(hs);
        if (local_closed) {
            mark_local_disconnected(hp);
            break;
        }
    }

    free(pkt_buf);
    return 0;
}

static int
run_forwarder_audio(void *data) {
    struct handover_proxy *hp = data;
    size_t pkt_cap = HANDOVER_VIDEO_BUF_INIT;
    uint8_t *pkt_buf = malloc(pkt_cap);
    if (!pkt_buf) {
        LOG_OOM();
        return -1;
    }

    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
           && !atomic_load(&hp->audio_disabled)) {
        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && !atomic_load(&hp->audio_disabled)
               && (hp->upstream_audio == NULL || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)
                || atomic_load(&hp->audio_disabled)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        struct hp_socket *hs = hp_socket_retain_locked(hp->upstream_audio);
        uint64_t gen = atomic_load(&hp->upstream_gen);
        sc_mutex_unlock(&hp->mutex);

        bool disable_audio = false;
        if (!forward_or_drain_audio_preamble(hp, hs, &disable_audio)) {
            if (disable_audio) {
                hp_socket_release(hs);
                break;
            }
            handover_proxy_on_upstream_eof(hp, gen);
            hp_socket_release(hs);
            continue;
        }

        bool local_closed = false;
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && atomic_load_explicit(&hp->upstream_gen, memory_order_acquire) == gen) {
            uint8_t header[12];
            if (net_recv_all(hs->sock, header, sizeof(header)) != (ssize_t) sizeof(header)) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            if (header[0] & 0x80) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            uint32_t payload_len = sc_read32be(&header[8]);
            if (payload_len == 0 || payload_len > HANDOVER_MAX_PACKET_SIZE) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            size_t total_len = sizeof(header) + (size_t) payload_len;
            if (total_len > pkt_cap) {
                uint8_t *grown = realloc(pkt_buf, total_len);
                if (!grown) {
                    LOG_OOM();
                    local_closed = true;
                    break;
                }
                pkt_buf = grown;
                pkt_cap = total_len;
            }

            memcpy(pkt_buf, header, sizeof(header));
            if (net_recv_all(hs->sock, pkt_buf + sizeof(header), payload_len) != (ssize_t) payload_len) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }

            if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                break;
            }
            if (net_send_all(hp->local_server_audio, pkt_buf, total_len) != (ssize_t) total_len) {
                local_closed = true;
                break;
            }
        }

        hp_socket_release(hs);
        if (local_closed) {
            mark_local_disconnected(hp);
            break;
        }
    }

    free(pkt_buf);
    return 0;
}

static int
run_forwarder_control_in(void *data) {
    struct handover_proxy *hp = data;
    uint8_t *msg_buf = malloc(DEVICE_MSG_MAX_SIZE);
    if (!msg_buf) {
        LOG_OOM();
        return -1;
    }

    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        sc_mutex_lock(&hp->mutex);
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && (hp->upstream_control == NULL || atomic_load(&hp->upstream_eof_flag))) {
            sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
        }
        if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
            sc_mutex_unlock(&hp->mutex);
            break;
        }
        struct hp_socket *hs = hp_socket_retain_locked(hp->upstream_control);
        uint64_t gen = atomic_load(&hp->upstream_gen);
        sc_mutex_unlock(&hp->mutex);

        bool local_error = false;
        if (!forward_or_drain_control_preamble(hp, hs, &local_error)) {
            if (local_error) {
                hp_socket_release(hs);
                break;
            }
            handover_proxy_on_upstream_eof(hp, gen);
            hp_socket_release(hs);
            continue;
        }

        bool local_closed = false;
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && atomic_load_explicit(&hp->upstream_gen, memory_order_acquire) == gen) {
            size_t msg_len = 0;
            if (!read_complete_device_msg(hs->sock, msg_buf, DEVICE_MSG_MAX_SIZE, &msg_len)) {
                handover_proxy_on_upstream_eof(hp, gen);
                break;
            }
            if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                break;
            }
            if (net_send_all(hp->local_server_control, msg_buf, msg_len) != (ssize_t) msg_len) {
                local_closed = true;
                break;
            }
        }

        hp_socket_release(hs);
        if (local_closed) {
            mark_local_disconnected(hp);
            break;
        }
    }

    free(msg_buf);
    return 0;
}

static int
run_forwarder_control_out(void *data) {
    struct handover_proxy *hp = data;
    uint8_t *msg_buf = malloc(SC_CONTROL_MSG_MAX_SIZE);
    if (!msg_buf) {
        LOG_OOM();
        return -1;
    }

    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        if (hp->local_server_control == SC_SOCKET_NONE) {
            break;
        }
        size_t msg_len = 0;
        if (!read_complete_control_msg(hp->local_server_control, msg_buf, SC_CONTROL_MSG_MAX_SIZE, &msg_len)) {
            mark_local_disconnected(hp);
            break;
        }

        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
            sc_mutex_lock(&hp->mutex);
            while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
                   && (hp->upstream_control == NULL || atomic_load(&hp->upstream_eof_flag))) {
                sc_cond_wait(&hp->cond_upstream_ready, &hp->mutex);
            }
            if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                sc_mutex_unlock(&hp->mutex);
                break;
            }
            struct hp_socket *hs = hp_socket_retain_locked(hp->upstream_control);
            uint64_t gen = atomic_load(&hp->upstream_gen);
            sc_mutex_unlock(&hp->mutex);

            ssize_t w = net_send_all(hs->sock, msg_buf, msg_len);
            if (w == (ssize_t) msg_len) {
                hp_socket_release(hs);
                break;
            }

            handover_proxy_on_upstream_eof(hp, gen);
            hp_socket_release(hs);
        }
    }

    free(msg_buf);
    return 0;
}

static bool
spawn_and_wait_adb(struct handover_proxy *hp, const char *exe, char *const argv[], int *out_errno) {
    posix_spawn_file_actions_t actions;
    if (posix_spawn_file_actions_init(&actions) != 0) {
        return false;
    }
    posix_spawn_file_actions_addopen(&actions, STDIN_FILENO, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_addopen(&actions, STDOUT_FILENO, "/dev/null", O_WRONLY, 0);
    posix_spawn_file_actions_addopen(&actions, STDERR_FILENO, "/dev/null", O_WRONLY, 0);

    pid_t pid = -1;
    int rc = posix_spawnp(&pid, exe, &actions, NULL, argv, environ);
    posix_spawn_file_actions_destroy(&actions);
    if (rc != 0) {
        if (out_errno) {
            *out_errno = rc;
        }
        return false;
    }
    if (out_errno) {
        *out_errno = 0;
    }

    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(HANDOVER_ADB_TIMEOUT_MS);
    for (;;) {
        int status = 0;
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == pid) {
            return WIFEXITED(status) && WEXITSTATUS(status) == 0;
        }
        if (w < 0 && errno != EINTR) {
            return false;
        }
        if (atomic_load(&hp->stopped) || sc_tick_now() >= deadline) {
            kill(pid, SIGKILL);
            while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
            }
            return false;
        }
        usleep(10000);
    }
}

static bool
run_adb_forward_usb(struct handover_proxy *hp, uint16_t port) {
    if (port == 0 || atomic_load(&hp->stopped)) {
        return false;
    }

    char spec[32];
    snprintf(spec, sizeof(spec), "tcp:%" PRIu16, port);

    const char *env_serial = getenv("ANDROID_SERIAL");
    bool use_serial = env_serial && env_serial[0] != '\0'
                   && !strchr(env_serial, ':')
                   && !strstr(env_serial, "._tcp");

    char *argv_serial[] = { NULL, "-s", (char *) env_serial, "forward", spec, spec, NULL };
    char *argv_usb[] = { NULL, "-d", "forward", spec, spec, NULL };
    char **argv = use_serial ? argv_serial : argv_usb;

    const char *env_adb = getenv("ADB");
    if (env_adb && env_adb[0] != '\0') {
        argv[0] = (char *) env_adb;
        return spawn_and_wait_adb(hp, env_adb, argv, NULL);
    }

    int err = 0;
    argv[0] = "adb";
    if (spawn_and_wait_adb(hp, "adb", argv, &err)) {
        return true;
    }
    if (err != ENOENT) {
        return false;
    }

    static const char *const fallbacks[] = {
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
    };
    for (size_t i = 0; i < ARRAY_LEN(fallbacks); ++i) {
        if (access(fallbacks[i], X_OK) == 0) {
            argv[0] = (char *) fallbacks[i];
            if (spawn_and_wait_adb(hp, fallbacks[i], argv, NULL)) {
                return true;
            }
        }
    }

    const char *home = getenv("HOME");
    if (home && home[0] != '\0') {
        char sdk_adb[1024];
        int n = snprintf(sdk_adb, sizeof(sdk_adb), "%s/Library/Android/sdk/platform-tools/adb", home);
        if (n > 0 && (size_t) n < sizeof(sdk_adb) && access(sdk_adb, X_OK) == 0) {
            argv[0] = sdk_adb;
            return spawn_and_wait_adb(hp, sdk_adb, argv, NULL);
        }
    }
    return false;
}

static bool
probe_tier_1(struct handover_proxy *hp) {
    return run_adb_forward_usb(hp, hp->params.port);
}

static size_t
get_tier_2_candidates(struct handover_proxy *hp, uint32_t out_addrs[2], int out_timeouts[2]) {
    size_t count = 0;
    uint32_t cfg_addr = hp->params.configured_addr;
    if (cfg_addr != 0 && cfg_addr != IPV4_LOCALHOST) {
        out_addrs[count] = cfg_addr;
        out_timeouts[count] = HANDOVER_CONNECT_TIMEOUT_MS;
        count++;
    }

    uint32_t gw_ip = 0;
    if (sc_p2p_macos_wifi_gateway_ipv4(&gw_ip) && gw_ip != 0 && gw_ip != IPV4_LOCALHOST && gw_ip != cfg_addr) {
        out_addrs[count] = gw_ip;
        out_timeouts[count] = HANDOVER_TIER2_GW_TIMEOUT_MS;
        count++;
    }
    return count;
}

static bool
connect_streams_to_addr(struct handover_proxy *hp,
                        struct sc_intr *intr,
                        uint32_t addr,
                        uint16_t port,
                        int timeout_ms,
                        sc_socket *out_v,
                        sc_socket *out_a,
                        sc_socket *out_c) {
    sc_socket v = SC_SOCKET_NONE;
    sc_socket a = SC_SOCKET_NONE;
    sc_socket c = SC_SOCKET_NONE;

    if (hp->params.video && !atomic_load(&hp->stopped)) {
        v = sc_tls_connect_stream(intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_VIDEO, timeout_ms);
        if (v == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    if (hp->params.audio && !atomic_load(&hp->stopped)) {
        a = sc_tls_connect_stream(intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_AUDIO, timeout_ms);
        if (a == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    if (hp->params.control && !atomic_load(&hp->stopped)) {
        c = sc_tls_connect_stream(intr, addr, port, hp->params.tls_ctx,
                                  SC_TLS_ROLE_CONTROL, timeout_ms);
        if (c == SC_SOCKET_NONE) {
            goto fail;
        }
    }

    if (atomic_load(&hp->stopped)) {
        goto fail;
    }

    *out_v = v;
    *out_a = a;
    *out_c = c;
    return true;

fail:
    if (v != SC_SOCKET_NONE) {
        net_interrupt(v);
        net_close(v);
    }
    if (a != SC_SOCKET_NONE) {
        net_interrupt(a);
        net_close(a);
    }
    if (c != SC_SOCKET_NONE) {
        net_interrupt(c);
        net_close(c);
    }
    return false;
}

static bool
connect_tier_mTLS(struct handover_proxy *hp,
                  enum handover_tier tier,
                  struct sc_intr *intr,
                  bool ensure_adb_forward,
                  sc_socket *out_v,
                  sc_socket *out_a,
                  sc_socket *out_c) {
    uint16_t port = hp->params.port;

    if (tier == HANDOVER_TIER_1_USB) {
        if (ensure_adb_forward) {
            (void) run_adb_forward_usb(hp, port);
        }
        return connect_streams_to_addr(hp, intr, IPV4_LOCALHOST, port,
                                       HANDOVER_CONNECT_TIMEOUT_MS,
                                       out_v, out_a, out_c);
    }

    if (tier == HANDOVER_TIER_2_HOTSPOT) {
        uint32_t addrs[2];
        int timeouts[2];
        size_t n = get_tier_2_candidates(hp, addrs, timeouts);
        for (size_t i = 0; i < n; ++i) {
            if (atomic_load(&hp->stopped)) {
                return false;
            }
            if (connect_streams_to_addr(hp, intr, addrs[i], port, timeouts[i],
                                        out_v, out_a, out_c)) {
                return true;
            }
        }
        return false;
    }

    return false;
}

static bool
trigger_handover_internal(struct handover_proxy *hp,
                          enum handover_tier target_tier,
                          bool ensure_adb_forward) {
    if (!hp || (target_tier != HANDOVER_TIER_1_USB && target_tier != HANDOVER_TIER_2_HOTSPOT)
            || atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
        return false;
    }

    sc_mutex_lock(&hp->handover_mutex);
    if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
        sc_mutex_unlock(&hp->handover_mutex);
        return false;
    }

    enum handover_tier old_tier = atomic_load(&hp->current_tier);
    if (target_tier == old_tier && !atomic_load(&hp->upstream_eof_flag)) {
        sc_mutex_unlock(&hp->handover_mutex);
        return true;
    }

    LOGI("[Handover Proxy] Connecting new upstream streams on Tier %d (%s)...",
         (int) target_tier,
         target_tier == HANDOVER_TIER_1_USB ? "Wired USB" : "5 GHz Hotspot");

    sc_socket new_v = SC_SOCKET_NONE;
    sc_socket new_a = SC_SOCKET_NONE;
    sc_socket new_c = SC_SOCKET_NONE;

    if (!connect_tier_mTLS(hp, target_tier, &hp->connect_intr, ensure_adb_forward,
                           &new_v, &new_a, &new_c)) {
        LOGW("[Handover Proxy] Failed to connect streams on Tier %d", (int) target_tier);
        sc_mutex_unlock(&hp->handover_mutex);
        return false;
    }

    struct hp_socket *hs_v = hp->params.video ? hp_socket_create(new_v) : NULL;
    struct hp_socket *hs_a = hp->params.audio ? hp_socket_create(new_a) : NULL;
    struct hp_socket *hs_c = hp->params.control ? hp_socket_create(new_c) : NULL;
    if ((hp->params.video && !hs_v) || (hp->params.audio && !hs_a) || (hp->params.control && !hs_c)) {
        if (hs_v) hp_socket_release(hs_v); else if (new_v != SC_SOCKET_NONE) net_close(new_v);
        if (hs_a) hp_socket_release(hs_a); else if (new_a != SC_SOCKET_NONE) net_close(new_a);
        if (hs_c) hp_socket_release(hs_c); else if (new_c != SC_SOCKET_NONE) net_close(new_c);
        sc_mutex_unlock(&hp->handover_mutex);
        return false;
    }

    sc_mutex_lock(&hp->mutex);
    if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
        sc_mutex_unlock(&hp->mutex);
        hp_socket_release(hs_v);
        hp_socket_release(hs_a);
        hp_socket_release(hs_c);
        sc_mutex_unlock(&hp->handover_mutex);
        return false;
    }

    struct hp_socket *old_v = hp->upstream_video;
    struct hp_socket *old_a = hp->upstream_audio;
    struct hp_socket *old_c = hp->upstream_control;

    hp->upstream_video = hs_v;
    hp->upstream_audio = hs_a;
    hp->upstream_control = hs_c;
    atomic_fetch_add(&hp->upstream_gen, 1);
    atomic_store(&hp->current_tier, target_tier);
    atomic_store(&hp->upstream_eof_flag, false);

    sc_cond_broadcast(&hp->cond_upstream_ready);
    sc_mutex_unlock(&hp->mutex);

    // Interrupt old sockets and drop hp's reference; actual net_close runs once
    // all forwarder threads release their in-flight references.
    if (old_v) {
        net_interrupt(old_v->sock);
        hp_socket_release(old_v);
    }
    if (old_a) {
        net_interrupt(old_a->sock);
        hp_socket_release(old_a);
    }
    if (old_c) {
        net_interrupt(old_c->sock);
        hp_socket_release(old_c);
    }

    ui_macos_show_handover_hud(target_tier);
    LOGI("[Handover Proxy] Handover complete! Switched from Tier %d -> Tier %d",
         (int) old_tier, (int) target_tier);

    sc_mutex_unlock(&hp->handover_mutex);
    return true;
}

bool
handover_proxy_trigger_handover(struct handover_proxy *hp,
                                enum handover_tier target_tier) {
    return trigger_handover_internal(hp, target_tier, true);
}

static void
watcher_sleep_until(struct handover_proxy *hp, sc_tick deadline) {
    sc_mutex_lock(&hp->mutex);
    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        if (!sc_cond_timedwait(&hp->cond_watcher, &hp->mutex, deadline)) {
            break;
        }
        if (sc_tick_now() >= deadline) {
            break;
        }
    }
    sc_mutex_unlock(&hp->mutex);
}

static int
run_watcher(void *data) {
    struct handover_proxy *hp = data;
    int64_t tier1_backoff_ms = 0;
    sc_tick tier1_next_probe = 0;

    while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        sc_mutex_lock(&hp->mutex);
        sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(HANDOVER_WATCHER_INTERVAL_MS);
        while (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)
               && !atomic_load(&hp->upstream_eof_flag)) {
            if (!sc_cond_timedwait(&hp->cond_watcher, &hp->mutex, deadline)) {
                break;
            }
        }
        sc_mutex_unlock(&hp->mutex);

        if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
            break;
        }

        enum handover_tier cur = atomic_load(&hp->current_tier);
        bool upstream_dead = atomic_load(&hp->upstream_eof_flag);

        // Priority 1: Check Tier 1 promote when healthy
        if (!upstream_dead && cur != HANDOVER_TIER_1_USB) {
            sc_tick now = sc_tick_now();
            if (now >= tier1_next_probe) {
                if (probe_tier_1(hp)) {
                    LOGI("[Handover Watcher] Tier 1 (USB) detected; promoting from Tier %d -> Tier 1",
                         (int) cur);
                    if (trigger_handover_internal(hp, HANDOVER_TIER_1_USB, false)) {
                        tier1_backoff_ms = 0;
                        tier1_next_probe = 0;
                        continue;
                    }
                    tier1_backoff_ms = tier1_backoff_ms == 0
                        ? HANDOVER_TIER1_BACKOFF_MIN_MS
                        : (tier1_backoff_ms * 2 > HANDOVER_TIER1_BACKOFF_MAX_MS
                            ? HANDOVER_TIER1_BACKOFF_MAX_MS
                            : tier1_backoff_ms * 2);
                    tier1_next_probe = sc_tick_now() + SC_TICK_FROM_MS(tier1_backoff_ms);
                } else {
                    tier1_backoff_ms = 0;
                    tier1_next_probe = 0;
                }
            }
        }

        // Demote / recover on dead upstream
        if (upstream_dead || atomic_load(&hp->upstream_eof_flag)) {
            tier1_backoff_ms = 0;
            tier1_next_probe = 0;
            LOGW("[Handover Watcher] Active upstream link on Tier %d failed; attempting recovery...",
                 (int) cur);
            bool recovered = !atomic_load(&hp->upstream_eof_flag);

            if (!recovered && cur != HANDOVER_TIER_1_USB && probe_tier_1(hp)) {
                if (trigger_handover_internal(hp, HANDOVER_TIER_1_USB, false)) {
                    recovered = true;
                }
            }

            if (!recovered && cur != HANDOVER_TIER_2_HOTSPOT) {
                if (trigger_handover_internal(hp, HANDOVER_TIER_2_HOTSPOT, false)) {
                    recovered = true;
                }
            }

            if (!recovered && cur == HANDOVER_TIER_1_USB && probe_tier_1(hp)) {
                if (trigger_handover_internal(hp, HANDOVER_TIER_1_USB, false)) {
                    recovered = true;
                }
            }

            if (!recovered && cur == HANDOVER_TIER_2_HOTSPOT) {
                if (trigger_handover_internal(hp, HANDOVER_TIER_2_HOTSPOT, false)) {
                    recovered = true;
                }
            }

            if (!recovered) {
                int retries = 5;
                while (retries-- > 0 && !atomic_load(&hp->stopped)
                       && !atomic_load(&hp->local_disconnected) && !recovered) {
                    watcher_sleep_until(hp, sc_tick_now() + SC_TICK_FROM_MS(1000));
                    if (atomic_load(&hp->stopped) || atomic_load(&hp->local_disconnected)) {
                        break;
                    }
                    if (!atomic_load(&hp->upstream_eof_flag)) {
                        recovered = true;
                        break;
                    }
                    if (probe_tier_1(hp) && trigger_handover_internal(hp, HANDOVER_TIER_1_USB, false)) {
                        recovered = true;
                        break;
                    }
                    if (trigger_handover_internal(hp, HANDOVER_TIER_2_HOTSPOT, false)) {
                        recovered = true;
                        break;
                    }
                }
            }

            if (!recovered && !atomic_load(&hp->stopped)) {
                LOGE("[Handover Watcher] All tiers unavailable; triggering disconnection");
                sc_mutex_lock(&hp->mutex);
                atomic_store(&hp->local_disconnected, true);
                sc_cond_broadcast(&hp->cond_upstream_ready);
                sc_mutex_unlock(&hp->mutex);

                interrupt_all_upstreams(hp);
                shutdown_local_sockets(hp);
                break;
            }
        }
    }
    return 0;
}

struct handover_proxy *
handover_proxy_create(const struct handover_params *params) {
    assert(params);
    assert(params->tls_ctx);

    struct handover_proxy *hp = calloc(1, sizeof(*hp));
    if (!hp) {
        LOG_OOM();
        return NULL;
    }

    hp->params = *params;
    hp->params.peer_device_id = params->peer_device_id ? strdup(params->peer_device_id) : NULL;
    hp->params.ble_key_path = params->ble_key_path ? strdup(params->ble_key_path) : NULL;
    hp->params.ble_counter_path = params->ble_counter_path ? strdup(params->ble_counter_path) : NULL;

    hp->local_client_video = SC_SOCKET_NONE;
    hp->local_server_video = SC_SOCKET_NONE;
    hp->local_client_audio = SC_SOCKET_NONE;
    hp->local_server_audio = SC_SOCKET_NONE;
    hp->local_client_control = SC_SOCKET_NONE;
    hp->local_server_control = SC_SOCKET_NONE;

    atomic_init(&hp->current_tier, HANDOVER_TIER_NONE);
    atomic_init(&hp->stopped, false);
    atomic_init(&hp->local_disconnected, false);
    atomic_init(&hp->upstream_eof_flag, false);
    atomic_init(&hp->upstream_gen, 0);
    atomic_init(&hp->initial_video_preamble_sent, false);
    atomic_init(&hp->initial_audio_preamble_sent, false);
    atomic_init(&hp->initial_control_preamble_sent, false);
    atomic_init(&hp->audio_disabled, false);

    if (!sc_intr_init(&hp->connect_intr)) {
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }
    hp->connect_intr_initialized = true;

    if (!sc_mutex_init(&hp->mutex)) {
        sc_intr_destroy(&hp->connect_intr);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    if (!sc_mutex_init(&hp->handover_mutex)) {
        sc_mutex_destroy(&hp->mutex);
        sc_intr_destroy(&hp->connect_intr);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    if (!sc_cond_init(&hp->cond_upstream_ready)) {
        sc_mutex_destroy(&hp->handover_mutex);
        sc_mutex_destroy(&hp->mutex);
        sc_intr_destroy(&hp->connect_intr);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    if (!sc_cond_init(&hp->cond_watcher)) {
        sc_cond_destroy(&hp->cond_upstream_ready);
        sc_mutex_destroy(&hp->handover_mutex);
        sc_mutex_destroy(&hp->mutex);
        sc_intr_destroy(&hp->connect_intr);
        free((void *) hp->params.peer_device_id);
        free((void *) hp->params.ble_key_path);
        free((void *) hp->params.ble_counter_path);
        free(hp);
        return NULL;
    }

    return hp;
}

static void
close_unowned_local_clients(struct handover_proxy *hp) {
    if (hp->local_client_video != SC_SOCKET_NONE) {
        net_close(hp->local_client_video);
        hp->local_client_video = SC_SOCKET_NONE;
    }
    if (hp->local_client_audio != SC_SOCKET_NONE) {
        net_close(hp->local_client_audio);
        hp->local_client_audio = SC_SOCKET_NONE;
    }
    if (hp->local_client_control != SC_SOCKET_NONE) {
        net_close(hp->local_client_control);
        hp->local_client_control = SC_SOCKET_NONE;
    }
}

bool
handover_proxy_start(struct handover_proxy *hp,
                     sc_socket *out_video,
                     sc_socket *out_audio,
                     sc_socket *out_control,
                     enum handover_tier *out_initial_tier) {
    assert(hp);

    if (hp->params.video) {
        if (!net_socketpair(&hp->local_client_video, &hp->local_server_video)) {
            LOGE("Failed to create video socketpair");
            goto fail;
        }
    }
    if (hp->params.audio) {
        if (!net_socketpair(&hp->local_client_audio, &hp->local_server_audio)) {
            LOGE("Failed to create audio socketpair");
            goto fail;
        }
    }
    if (hp->params.control) {
        if (!net_socketpair(&hp->local_client_control, &hp->local_server_control)) {
            LOGE("Failed to create control socketpair");
            goto fail;
        }
    }

    struct sc_intr *startup_intr = hp->params.intr ? hp->params.intr : &hp->connect_intr;
    enum handover_tier established_tier = HANDOVER_TIER_NONE;
    sc_socket v = SC_SOCKET_NONE;
    sc_socket a = SC_SOCKET_NONE;
    sc_socket c = SC_SOCKET_NONE;

    if (hp->params.configured_addr == IPV4_LOCALHOST || probe_tier_1(hp)) {
        LOGI("[Handover Proxy] Attempting initial connection on Tier 1 (USB)...");
        if (connect_tier_mTLS(hp, HANDOVER_TIER_1_USB, startup_intr, false, &v, &a, &c)) {
            established_tier = HANDOVER_TIER_1_USB;
            LOGI("[Handover Proxy] Connected initial streams on Tier 1 (USB)");
        }
    }

    if (established_tier == HANDOVER_TIER_NONE) {
        LOGI("[Handover Proxy] Attempting initial connection on Tier 2 (Hotspot)...");
        if (connect_tier_mTLS(hp, HANDOVER_TIER_2_HOTSPOT, startup_intr, false, &v, &a, &c)) {
            established_tier = HANDOVER_TIER_2_HOTSPOT;
            LOGI("[Handover Proxy] Connected initial streams on Tier 2 (Hotspot)");
        }
    }

    if (established_tier == HANDOVER_TIER_NONE) {
        LOGE("[Handover Proxy] Could not connect on any tier (Tier 1 USB, Tier 2 Hotspot)");
        goto fail;
    }

    struct hp_socket *hs_v = hp->params.video ? hp_socket_create(v) : NULL;
    struct hp_socket *hs_a = hp->params.audio ? hp_socket_create(a) : NULL;
    struct hp_socket *hs_c = hp->params.control ? hp_socket_create(c) : NULL;
    if ((hp->params.video && !hs_v) || (hp->params.audio && !hs_a) || (hp->params.control && !hs_c)) {
        if (hs_v) hp_socket_release(hs_v); else if (v != SC_SOCKET_NONE) net_close(v);
        if (hs_a) hp_socket_release(hs_a); else if (a != SC_SOCKET_NONE) net_close(a);
        if (hs_c) hp_socket_release(hs_c); else if (c != SC_SOCKET_NONE) net_close(c);
        goto fail;
    }

    sc_mutex_lock(&hp->mutex);
    hp->upstream_video = hs_v;
    hp->upstream_audio = hs_a;
    hp->upstream_control = hs_c;
    atomic_store(&hp->upstream_gen, 1);
    atomic_store(&hp->current_tier, established_tier);
    sc_mutex_unlock(&hp->mutex);

    if (hp->params.video) {
        if (!sc_thread_create(&hp->thread_video, run_forwarder_video, "sc-proxy-vid", hp)) {
            LOGE("Failed to spawn video forwarder thread");
            goto fail_threads;
        }
        hp->thread_video_started = true;
    }

    if (hp->params.audio) {
        if (!sc_thread_create(&hp->thread_audio, run_forwarder_audio, "sc-proxy-aud", hp)) {
            LOGE("Failed to spawn audio forwarder thread");
            goto fail_threads;
        }
        hp->thread_audio_started = true;
    }

    if (hp->params.control) {
        if (!sc_thread_create(&hp->thread_control_in, run_forwarder_control_in, "sc-proxy-ctlin", hp)) {
            LOGE("Failed to spawn control-in forwarder thread");
            goto fail_threads;
        }
        hp->thread_control_in_started = true;

        if (!sc_thread_create(&hp->thread_control_out, run_forwarder_control_out, "sc-proxy-ctlout", hp)) {
            LOGE("Failed to spawn control-out forwarder thread");
            goto fail_threads;
        }
        hp->thread_control_out_started = true;
    }

    if (!sc_thread_create(&hp->thread_watcher, run_watcher, "sc-proxy-watch", hp)) {
        LOGE("Failed to spawn handover watcher thread");
        goto fail_threads;
    }
    hp->thread_watcher_started = true;

    if (out_video) {
        *out_video = hp->local_client_video;
        hp->local_client_video = SC_SOCKET_NONE;
    }
    if (out_audio) {
        *out_audio = hp->local_client_audio;
        hp->local_client_audio = SC_SOCKET_NONE;
    }
    if (out_control) {
        *out_control = hp->local_client_control;
        hp->local_client_control = SC_SOCKET_NONE;
    }
    if (out_initial_tier) {
        *out_initial_tier = established_tier;
    }

    ui_macos_show_handover_hud(established_tier);
    return true;

fail_threads:
    handover_proxy_stop(hp);
fail:
    close_unowned_local_clients(hp);
    return false;
}

enum handover_tier
handover_proxy_get_current_tier(struct handover_proxy *hp) {
    assert(hp);
    return atomic_load(&hp->current_tier);
}

double
handover_proxy_get_rtt_ms(struct handover_proxy *hp) {
    if (!hp) {
        return -1.0;
    }
    double rtt_ms = -1.0;
#ifdef __APPLE__
    sc_mutex_lock(&hp->mutex);
    if (!atomic_load(&hp->stopped) && !atomic_load(&hp->local_disconnected)) {
        struct hp_socket *hs = hp->upstream_video ? hp->upstream_video : hp->upstream_control;
        if (hs) {
            hs = hp_socket_retain_locked(hs);
            sc_mutex_unlock(&hp->mutex);
            sc_socket sock = hs->sock;
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
            sc_raw_socket raw = sock->socket;
#else
            sc_raw_socket raw = sock;
#endif
            if (raw != SC_RAW_SOCKET_NONE) {
                struct tcp_connection_info info;
                socklen_t len = sizeof(info);
                if (getsockopt(raw, IPPROTO_TCP, TCP_CONNECTION_INFO, &info, &len) == 0) {
                    rtt_ms = (info.tcpi_srtt > 0) ? (double) info.tcpi_srtt : 1.0;
                }
            }
            hp_socket_release(hs);
            return rtt_ms;
        }
    }
    sc_mutex_unlock(&hp->mutex);
#endif
    return rtt_ms;
}

void
handover_proxy_stop(struct handover_proxy *hp) {
    if (!hp) {
        return;
    }

    bool expected = false;
    if (atomic_compare_exchange_strong(&hp->stopped, &expected, true)) {
        if (hp->connect_intr_initialized) {
            sc_intr_interrupt(&hp->connect_intr);
        }

        sc_mutex_lock(&hp->mutex);
        sc_cond_broadcast(&hp->cond_upstream_ready);
        sc_cond_signal(&hp->cond_watcher);
        sc_mutex_unlock(&hp->mutex);

        shutdown_local_sockets(hp);
        interrupt_all_upstreams(hp);
    }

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
handover_proxy_destroy(struct handover_proxy *hp) {
    if (!hp) {
        return;
    }

    handover_proxy_stop(hp);

    close_unowned_local_clients(hp);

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

    sc_mutex_lock(&hp->mutex);
    struct hp_socket *v = hp->upstream_video;
    struct hp_socket *a = hp->upstream_audio;
    struct hp_socket *c = hp->upstream_control;
    hp->upstream_video = NULL;
    hp->upstream_audio = NULL;
    hp->upstream_control = NULL;
    sc_mutex_unlock(&hp->mutex);

    hp_socket_release(v);
    hp_socket_release(a);
    hp_socket_release(c);

    free((void *) hp->params.peer_device_id);
    free((void *) hp->params.ble_key_path);
    free((void *) hp->params.ble_counter_path);

    if (hp->connect_intr_initialized) {
        sc_intr_destroy(&hp->connect_intr);
    }
    sc_cond_destroy(&hp->cond_watcher);
    sc_cond_destroy(&hp->cond_upstream_ready);
    sc_mutex_destroy(&hp->handover_mutex);
    sc_mutex_destroy(&hp->mutex);

    free(hp);
}
