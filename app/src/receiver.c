#include "receiver.h"

#include <assert.h>
#include <errno.h>
#include <inttypes.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <SDL3/SDL_clipboard.h>

#include "device_msg.h"
#include "events.h"
#include "util/log.h"
#include "util/str.h"
#include "util/thread.h"

#ifdef __APPLE__
#include "macos/ui/ui_app_launcher.h"
#include "macos/ui/ui_macos.h"
#include "macos/ui/ui_phone_files.h"
#endif

#define RECEIVE_HUD_STEP_BYTES (256 * 1024)

struct sc_uhid_output_task_data {
    struct sc_uhid_devices *uhid_devices;
    uint16_t id;
    uint16_t size;
    uint8_t *data;
};

static void
abort_incoming_file(struct sc_receiver *receiver) {
    struct sc_incoming_file *f = &receiver->incoming_file;
    if (f->fp) {
        fclose(f->fp);
        f->fp = NULL;
    }
    if (f->part_path) {
        unlink(f->part_path);
        free(f->part_path);
        f->part_path = NULL;
    }
    free(f->final_path);
    f->final_path = NULL;
    free(f->filename);
    f->filename = NULL;
    if (f->completion_cb) {
        void (*cb)(bool, void *) = f->completion_cb;
        void *ctx = f->completion_ctx;
        f->completion_cb = NULL;
        f->completion_ctx = NULL;
        cb(false, ctx);
    }
    f->active = false;
    f->is_promise_pull = false;
    f->transfer_id = 0;
    f->total_size = 0;
    f->received_bytes = 0;
    f->last_hud_bytes = 0;
}

static bool
is_valid_incoming_filename(const char *name) {
    if (!name || name[0] == '\0' || !strcmp(name, ".") || !strcmp(name, "..")) {
        return false;
    }
    for (const unsigned char *p = (const unsigned char *)name; *p; ++p) {
        if (*p == '/' || *p == '\\' || *p < 0x20) {
            return false;
        }
    }
    return true;
}

static bool
ensure_download_dir(char *out_dir, size_t out_size) {
    const char *home = getenv("HOME");
    if (!home || !home[0]) {
        return false;
    }
    char downloads[1024];
    int n = snprintf(downloads, sizeof(downloads), "%s/Downloads", home);
    if (n <= 0 || (size_t)n >= sizeof(downloads)) {
        return false;
    }
    mkdir(downloads, 0755);

    n = snprintf(out_dir, out_size, "%s/Downloads/Sidekick", home);
    if (n <= 0 || (size_t)n >= out_size) {
        return false;
    }
    if (mkdir(out_dir, 0755) != 0 && errno != EEXIST) {
        return false;
    }
    return true;
}

static char *
resolve_unique_target_path(const char *dir, const char *filename) {
    char candidate[1536];
    int n = snprintf(candidate, sizeof(candidate), "%s/%s", dir, filename);
    if (n <= 0 || (size_t)n >= sizeof(candidate)) {
        return NULL;
    }
    struct stat st;
    if (stat(candidate, &st) != 0) {
        return strdup(candidate);
    }

    const char *dot = strrchr(filename, '.');
    size_t stem_len = (dot && dot != filename) ? (size_t)(dot - filename) : strlen(filename);
    const char *ext = (dot && dot != filename) ? dot : "";

    for (int i = 1; i < 10000; ++i) {
        n = snprintf(candidate, sizeof(candidate), "%s/%.*s (%d)%s",
                     dir, (int)stem_len, filename, i, ext);
        if (n <= 0 || (size_t)n >= sizeof(candidate)) {
            return NULL;
        }
        if (stat(candidate, &st) != 0) {
            return strdup(candidate);
        }
    }
    return NULL;
}

static void
handle_file_begin(struct sc_receiver *receiver, struct sc_device_msg *msg) {
    abort_incoming_file(receiver);

    const char *name = msg->file_begin.name;
    if (!is_valid_incoming_filename(name)) {
        LOGW("Rejected invalid incoming filename from device");
        sc_device_msg_destroy(msg);
        return;
    }

    char *final_path = NULL;
    char *part_path = NULL;
    bool is_promise_pull = false;
    void (*completion_cb)(bool, void *) = NULL;
    void *completion_ctx = NULL;

#ifdef __APPLE__
    char promise_dest[1536];
    if (ui_macos_take_pending_pull(msg->file_begin.transfer_id,
                                   promise_dest, sizeof(promise_dest),
                                   &completion_cb, &completion_ctx)) {
        is_promise_pull = true;
        final_path = strdup(promise_dest);
        if (final_path) {
            const char *last_slash = strrchr(final_path, '/');
            if (last_slash && last_slash[1] != '\0') {
                size_t dir_len = (size_t)(last_slash - final_path);
                const char *base = last_slash + 1;
                if (asprintf(&part_path, "%.*s/.%s.sidekick.part",
                             (int)dir_len, final_path, base) < 0) {
                    part_path = NULL;
                }
            } else if (asprintf(&part_path, ".%s.sidekick.part", final_path) < 0) {
                part_path = NULL;
            }
        }
    }
#endif

    if (!is_promise_pull) {
        char dir[1024];
        if (!ensure_download_dir(dir, sizeof(dir))) {
            LOGE("Could not prepare ~/Downloads/Sidekick directory");
            sc_device_msg_destroy(msg);
            return;
        }
        final_path = resolve_unique_target_path(dir, name);
        if (final_path) {
            const char *base_slash = strrchr(final_path, '/');
            const char *final_base = base_slash ? base_slash + 1 : name;
            if (asprintf(&part_path, "%s/.%s.sidekick.part", dir, final_base) < 0) {
                part_path = NULL;
            }
        }
    }

    if (!final_path || !part_path) {
        free(part_path);
        free(final_path);
        if (completion_cb) {
            completion_cb(false, completion_ctx);
        }
        sc_device_msg_destroy(msg);
        return;
    }

    FILE *fp = fopen(part_path, "wb");
    if (!fp) {
        LOGE("Could not open '%s' for incoming file", part_path);
        free(part_path);
        free(final_path);
        if (completion_cb) {
            completion_cb(false, completion_ctx);
        }
        sc_device_msg_destroy(msg);
        return;
    }

    struct sc_incoming_file *f = &receiver->incoming_file;
    f->active = true;
    f->is_promise_pull = is_promise_pull;
    f->transfer_id = msg->file_begin.transfer_id;
    f->total_size = msg->file_begin.total_size;
    f->received_bytes = 0;
    f->last_hud_bytes = 0;
    f->fp = fp;
    f->filename = msg->file_begin.name; // take ownership
    f->part_path = part_path;
    f->final_path = final_path;
    f->completion_cb = completion_cb;
    f->completion_ctx = completion_ctx;

    LOGI("Receiving file from device: %s (%" PRIu64 " bytes)", f->filename, f->total_size);
#ifdef __APPLE__
    ui_macos_show_transfer_hud(f->filename, 0.0f, SC_TRANSFER_HUD_PROGRESS);
#endif
}

static void
handle_file_chunk(struct sc_receiver *receiver, struct sc_device_msg *msg) {
    struct sc_incoming_file *f = &receiver->incoming_file;
    if (!f->active || !f->fp || f->transfer_id != msg->file_chunk.transfer_id) {
        sc_device_msg_destroy(msg);
        return;
    }

    if (msg->file_chunk.size > 0 && msg->file_chunk.data) {
        size_t w = fwrite(msg->file_chunk.data, 1, msg->file_chunk.size, f->fp);
        if (w != msg->file_chunk.size) {
            LOGE("Disk write failed while receiving '%s'", f->filename);
#ifdef __APPLE__
            ui_macos_show_transfer_hud(f->filename, 0.0f, SC_TRANSFER_HUD_ERROR);
#endif
            abort_incoming_file(receiver);
            sc_device_msg_destroy(msg);
            return;
        }
        f->received_bytes += w;
        if (f->total_size > 0 && (f->received_bytes - f->last_hud_bytes >= RECEIVE_HUD_STEP_BYTES
                                  || f->received_bytes >= f->total_size)) {
            f->last_hud_bytes = f->received_bytes;
#ifdef __APPLE__
            float progress = (float)f->received_bytes / (float)f->total_size;
            ui_macos_show_transfer_hud(f->filename, progress, SC_TRANSFER_HUD_PROGRESS);
#endif
        }
    }
    sc_device_msg_destroy(msg);
}

static void
handle_file_end(struct sc_receiver *receiver, struct sc_device_msg *msg) {
    struct sc_incoming_file *f = &receiver->incoming_file;
    if (!f->active || f->transfer_id != msg->file_end.transfer_id) {
#ifdef __APPLE__
        if (msg->file_end.cancel) {
            ui_macos_cancel_pending_pull(msg->file_end.transfer_id);
        }
#endif
        return;
    }

    if (msg->file_end.cancel) {
        LOGW("Incoming file transfer cancelled: %s", f->filename);
#ifdef __APPLE__
        ui_macos_show_transfer_hud(f->filename, 0.0f, SC_TRANSFER_HUD_ERROR);
#endif
        abort_incoming_file(receiver);
        return;
    }

    if (f->fp) {
        fflush(f->fp);
        fclose(f->fp);
        f->fp = NULL;
    }

    if (rename(f->part_path, f->final_path) != 0) {
        LOGE("Failed to finalize received file to '%s'", f->final_path);
#ifdef __APPLE__
        ui_macos_show_transfer_hud(f->filename, 0.0f, SC_TRANSFER_HUD_ERROR);
#endif
        abort_incoming_file(receiver);
        return;
    }

    LOGI("Received file saved to %s (%" PRIu64 " bytes)", f->final_path, f->received_bytes);
    void (*cb)(bool, void *) = f->completion_cb;
    void *ctx = f->completion_ctx;
    f->completion_cb = NULL;
    f->completion_ctx = NULL;
    if (cb) {
        cb(true, ctx);
    }
#ifdef __APPLE__
    ui_macos_show_received_file_hud(f->final_path);
#endif

    // Clear state without unlinking finalized file
    free(f->part_path);
    f->part_path = NULL;
    free(f->final_path);
    f->final_path = NULL;
    free(f->filename);
    f->filename = NULL;
    f->active = false;
    f->is_promise_pull = false;
    f->transfer_id = 0;
    f->total_size = 0;
    f->received_bytes = 0;
    f->last_hud_bytes = 0;
}

bool
sc_receiver_init(struct sc_receiver *receiver, sc_socket control_socket,
                 const struct sc_receiver_callbacks *cbs, void *cbs_userdata) {
    bool ok = sc_mutex_init(&receiver->mutex);
    if (!ok) {
        return false;
    }

    receiver->control_socket = control_socket;
    receiver->acksync = NULL;
    receiver->uhid_devices = NULL;
    memset(&receiver->incoming_file, 0, sizeof(receiver->incoming_file));

    assert(cbs && cbs->on_ended);
    receiver->cbs = cbs;
    receiver->cbs_userdata = cbs_userdata;

    return true;
}

void
sc_receiver_destroy(struct sc_receiver *receiver) {
    abort_incoming_file(receiver);
    sc_mutex_destroy(&receiver->mutex);
}

static void
task_set_clipboard(void *userdata) {
    assert(sc_thread_is_main());

    char *text = userdata;

    char *current = SDL_GetClipboardText();
    bool same = current && !strcmp(current, text);
    SDL_free(current);
    if (same) {
        LOGD("Computer clipboard unchanged");
    } else {
        bool ok = SDL_SetClipboardText(text);
        if (ok) {
            LOGI("Device clipboard copied");
        } else {
            LOGE("Could not set clipboard: %s", SDL_GetError());
        }
    }

    free(text);
}

static void
task_uhid_output(void *userdata) {
    assert(sc_thread_is_main());

    struct sc_uhid_output_task_data *data = userdata;

    sc_uhid_devices_process_hid_output(data->uhid_devices, data->id, data->data,
                                       data->size);

    free(data->data);
    free(data);
}

static void
process_msg(struct sc_receiver *receiver, struct sc_device_msg *msg) {
    switch (msg->type) {
        case DEVICE_MSG_TYPE_CLIPBOARD: {
            // Take ownership of the text (do not destroy the msg)
            char *text = msg->clipboard.text;

            bool ok = sc_run_on_main_thread(task_set_clipboard, text, false);
            if (!ok) {
                LOGW("Could not post clipboard to main thread");
                free(text);
                return;
            }

            break;
        }
        case DEVICE_MSG_TYPE_ACK_CLIPBOARD:
            LOGD("Ack device clipboard sequence=%" PRIu64_,
                 msg->ack_clipboard.sequence);

            // This is a programming error to receive this message if there is
            // no ACK synchronization mechanism
            assert(receiver->acksync);

            // Also check at runtime (do not trust the server)
            if (!receiver->acksync) {
                LOGE("Received unexpected ack");
                return;
            }

            sc_acksync_ack(receiver->acksync, msg->ack_clipboard.sequence);
            // No allocation to free in the msg
            break;
        case DEVICE_MSG_TYPE_UHID_OUTPUT:
            if (sc_get_log_level() <= SC_LOG_LEVEL_VERBOSE) {
                char *hex = sc_str_to_hex_string(msg->uhid_output.data,
                                                 msg->uhid_output.size);
                if (hex) {
                    LOGV("UHID output [%" PRIu16 "] %s",
                         msg->uhid_output.id, hex);
                    free(hex);
                } else {
                    LOGV("UHID output [%" PRIu16 "] size=%" PRIu16,
                         msg->uhid_output.id, msg->uhid_output.size);
                }
            }

            if (!receiver->uhid_devices) {
                LOGE("Received unexpected HID output message");
                sc_device_msg_destroy(msg);
                return;
            }

            struct sc_uhid_output_task_data *data = malloc(sizeof(*data));
            if (!data) {
                LOG_OOM();
                return;
            }

            // It is guaranteed that these pointers will still be valid when
            // the main thread will process them (the main thread will stop
            // processing on exit, when everything gets deinitialized)
            data->uhid_devices = receiver->uhid_devices;
            data->id = msg->uhid_output.id;
            data->data = msg->uhid_output.data; // take ownership
            data->size = msg->uhid_output.size;

            bool ok = sc_run_on_main_thread(task_uhid_output, data, false);
            if (!ok) {
                LOGW("Could not post UHID output to main thread");
                free(data->data);
                free(data);
                return;
            }

            break;
        case DEVICE_MSG_TYPE_FILE_BEGIN:
            handle_file_begin(receiver, msg);
            break;
        case DEVICE_MSG_TYPE_FILE_CHUNK:
            handle_file_chunk(receiver, msg);
            break;
        case DEVICE_MSG_TYPE_FILE_END:
            handle_file_end(receiver, msg);
            break;
        case DEVICE_MSG_TYPE_FILE_LIST:
#ifdef __APPLE__
            ui_macos_on_file_list_received(msg->file_list.request_id, msg->file_list.json);
#endif
            sc_device_msg_destroy(msg);
            break;
        case DEVICE_MSG_TYPE_VIBRATE:
            LOGD("Device vibrate: %s", msg->vibrate.active ? "on" : "off");
#ifdef __APPLE__
            ui_macos_on_device_vibrate(msg->vibrate.active);
#endif
            break;
        case DEVICE_MSG_TYPE_APP_LIST:
#ifdef __APPLE__
            ui_macos_on_app_list_received(msg->app_list.request_id, msg->app_list.json);
#endif
            sc_device_msg_destroy(msg);
            break;
        case DEVICE_MSG_TYPE_FILE_THUMB:
#ifdef __APPLE__
            ui_macos_on_file_thumb_received(msg->file_thumb.request_id,
                                            msg->file_thumb.data,
                                            msg->file_thumb.size);
#endif
            sc_device_msg_destroy(msg);
            break;
    }
}

static ssize_t
process_msgs(struct sc_receiver *receiver, const uint8_t *buf, size_t len) {
    size_t head = 0;
    for (;;) {
        struct sc_device_msg msg;
        ssize_t r = sc_device_msg_deserialize(&buf[head], len - head, &msg);
        if (r == -1) {
            return -1;
        }
        if (r == 0) {
            return head;
        }

        process_msg(receiver, &msg);
        // the device msg must be destroyed by process_msg()

        head += r;
        assert(head <= len);
        if (head == len) {
            return head;
        }
    }
}

static int
run_receiver(void *data) {
    struct sc_receiver *receiver = data;

    static uint8_t buf[DEVICE_MSG_MAX_SIZE];
    size_t head = 0;

    bool error = false;

    for (;;) {
        assert(head < DEVICE_MSG_MAX_SIZE);
        ssize_t r = net_recv(receiver->control_socket, buf + head,
                             DEVICE_MSG_MAX_SIZE - head);
        if (r <= 0) {
            LOGD("Receiver stopped");
            // device disconnected: keep error=false
            break;
        }

        head += r;
        ssize_t consumed = process_msgs(receiver, buf, head);
        if (consumed == -1) {
            // an error occurred
            error = true;
            break;
        }

        if (consumed) {
            head -= consumed;
            // shift the remaining data in the buffer
            memmove(buf, &buf[consumed], head);
        }
    }

    abort_incoming_file(receiver);
#ifdef __APPLE__
    ui_macos_on_device_vibrate(false);
#endif
    receiver->cbs->on_ended(receiver, error, receiver->cbs_userdata);

    return 0;
}

bool
sc_receiver_start(struct sc_receiver *receiver) {
    LOGD("Starting receiver thread");

    bool ok = sc_thread_create(&receiver->thread, run_receiver,
                               "scrcpy-receiver", receiver);
    if (!ok) {
        LOGE("Could not start receiver thread");
        return false;
    }

    return true;
}

void
sc_receiver_join(struct sc_receiver *receiver) {
    sc_thread_join(&receiver->thread, NULL);
}
