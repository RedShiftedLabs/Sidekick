#include "file_pusher.h"

#include <assert.h>
#include <dirent.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "adb/adb.h"
#include "control_msg.h"
#include "controller.h"
#include "util/log.h"

#ifdef __APPLE__
#include "macos/ui/ui_macos.h"
#endif

#define DEFAULT_PUSH_TARGET "/sdcard/Download/"
#define FILE_TRANSFER_QUEUE_HIGH_WATER 16
#define FILE_TRANSFER_HUD_STEP_BYTES (256 * 1024)
#define FILE_PUSHER_MAX_DIR_FILES 64
#define FILE_PUSHER_MAX_DIR_DEPTH 3

static const char *
extract_basename(const char *path) {
    const char *slash = strrchr(path, '/');
    return (slash && slash[1] != '\0') ? (slash + 1) : path;
}

static void
notify_transfer_hud(const char *path, float progress, int status) {
#ifdef __APPLE__
    const char *base = extract_basename(path);
    ui_macos_show_transfer_hud(base, progress, (enum sc_transfer_hud_status)status);
#else
    (void) path;
    (void) progress;
    (void) status;
#endif
}

static void
sc_file_pusher_request_destroy(struct sc_file_pusher_request *req) {
    free(req->file);
}

bool
sc_file_pusher_init(struct sc_file_pusher *fp, struct sc_controller *controller,
                    const char *serial, const char *push_target) {
    assert(controller);
    assert(serial);

    sc_vecdeque_init(&fp->queue);

    bool ok = sc_mutex_init(&fp->mutex);
    if (!ok) {
        return false;
    }

    ok = sc_cond_init(&fp->event_cond);
    if (!ok) {
        sc_mutex_destroy(&fp->mutex);
        return false;
    }

    ok = sc_intr_init(&fp->intr);
    if (!ok) {
        sc_cond_destroy(&fp->event_cond);
        sc_mutex_destroy(&fp->mutex);
        return false;
    }

    fp->serial = strdup(serial);
    if (!fp->serial) {
        LOG_OOM();
        sc_intr_destroy(&fp->intr);
        sc_cond_destroy(&fp->event_cond);
        sc_mutex_destroy(&fp->mutex);
        return false;
    }

    // lazy initialization
    fp->initialized = false;

    fp->stopped = false;

    fp->push_target = push_target ? push_target : DEFAULT_PUSH_TARGET;
    fp->controller = controller;

    return true;
}

void
sc_file_pusher_destroy(struct sc_file_pusher *fp) {
    sc_cond_destroy(&fp->event_cond);
    sc_mutex_destroy(&fp->mutex);
    sc_intr_destroy(&fp->intr);
    free(fp->serial);

    while (!sc_vecdeque_is_empty(&fp->queue)) {
        struct sc_file_pusher_request *req = sc_vecdeque_popref(&fp->queue);
        assert(req);
        sc_file_pusher_request_destroy(req);
    }
    sc_vecdeque_destroy(&fp->queue);
}

bool
sc_file_pusher_request(struct sc_file_pusher *fp,
                       enum sc_file_pusher_action action, char *file) {
    if (!fp) {
        LOGW("File pusher not available");
        return false;
    }

    // start file_pusher if it's used for the first time
    if (!fp->initialized) {
        if (!sc_file_pusher_start(fp)) {
            return false;
        }
        fp->initialized = true;
    }

    LOGI("Request to %s %s", action == SC_FILE_PUSHER_ACTION_INSTALL_APK
                                 ? "install" : "push",
                             file);
    struct sc_file_pusher_request req = {
        .action = action,
        .file = file,
    };

    sc_mutex_lock(&fp->mutex);
    bool was_empty = sc_vecdeque_is_empty(&fp->queue);
    bool res = sc_vecdeque_push(&fp->queue, req);
    if (!res) {
        LOG_OOM();
        sc_mutex_unlock(&fp->mutex);
        return false;
    }

    if (was_empty) {
        sc_cond_signal(&fp->event_cond);
    }
    sc_mutex_unlock(&fp->mutex);

    return true;
}

static bool
request_scan_file(struct sc_file_pusher *fp) {
    struct sc_control_msg msg;
    msg.type = SC_CONTROL_MSG_TYPE_SCAN_FILE;
    msg.scan_file.path = strdup(fp->push_target);
    if (!msg.scan_file.path) {
        LOG_OOM();
        return false;
    }

    if (!sc_controller_push_msg(fp->controller, &msg)) {
        free(msg.scan_file.path);
        LOGW("Could not request 'scan file'");
        return false;
    }

    return true;
}

static bool
send_file_end(struct sc_controller *controller, uint32_t transfer_id, bool cancel) {
    struct sc_control_msg end_msg = {
        .type = SC_CONTROL_MSG_TYPE_FILE_END,
        .file_end = {
            .transfer_id = transfer_id,
            .cancel = cancel,
        },
    };
    return sc_controller_push_msg(controller, &end_msg);
}

static bool
push_file_inband(struct sc_file_pusher *fp, const char *path) {
    struct stat st;
    if (stat(path, &st) != 0 || !S_ISREG(st.st_mode)) {
        LOGE("Cannot transfer '%s': not a regular file", path);
        notify_transfer_hud(path, 0.0f, 2);
        return false;
    }

    FILE *f = fopen(path, "rb");
    if (!f) {
        LOGE("Could not open '%s' for in-band transfer", path);
        notify_transfer_hud(path, 0.0f, 2);
        return false;
    }

    const char *base = extract_basename(path);
    char *name_dup = strdup(base);
    if (!name_dup) {
        LOG_OOM();
        fclose(f);
        notify_transfer_hud(path, 0.0f, 2);
        return false;
    }

    static uint32_t next_transfer_id = 1;
    uint32_t transfer_id = next_transfer_id++;
    uint64_t total_size = (uint64_t) st.st_size;

    struct sc_control_msg begin_msg = {
        .type = SC_CONTROL_MSG_TYPE_FILE_BEGIN,
        .file_begin = {
            .transfer_id = transfer_id,
            .total_size = total_size,
            .name = name_dup,
        },
    };
    if (!sc_controller_push_msg(fp->controller, &begin_msg)) {
        free(name_dup);
        fclose(f);
        LOGE("Failed to send FILE_BEGIN for '%s'", base);
        notify_transfer_hud(path, 0.0f, 2);
        return false;
    }

    notify_transfer_hud(path, 0.0f, 0);

    uint8_t stack_buf[SC_CONTROL_MSG_FILE_CHUNK_MAX_SIZE];
    uint64_t sent_bytes = 0;
    uint64_t last_hud_bytes = 0;
    bool ok = true;

    for (;;) {
        sc_mutex_lock(&fp->mutex);
        bool stopped = fp->stopped;
        sc_mutex_unlock(&fp->mutex);
        if (stopped) {
            ok = false;
            break;
        }

        // Pace chunks so interactive touch/key input stays low-latency
        while (sc_controller_get_queue_size(fp->controller) > FILE_TRANSFER_QUEUE_HIGH_WATER) {
            sc_mutex_lock(&fp->mutex);
            stopped = fp->stopped;
            sc_mutex_unlock(&fp->mutex);
            if (stopped) {
                ok = false;
                break;
            }
            usleep(2000);
        }
        if (!ok) {
            break;
        }

        size_t n = fread(stack_buf, 1, sizeof(stack_buf), f);
        if (n > 0) {
            uint8_t *chunk = malloc(n);
            if (!chunk) {
                LOG_OOM();
                ok = false;
                break;
            }
            memcpy(chunk, stack_buf, n);

            struct sc_control_msg chunk_msg = {
                .type = SC_CONTROL_MSG_TYPE_FILE_CHUNK,
                .file_chunk = {
                    .transfer_id = transfer_id,
                    .size = (uint32_t) n,
                    .data = chunk,
                },
            };
            if (!sc_controller_push_msg(fp->controller, &chunk_msg)) {
                free(chunk);
                LOGE("Failed to enqueue FILE_CHUNK for '%s'", base);
                ok = false;
                break;
            }

            sent_bytes += n;
            if (total_size > 0 && (sent_bytes - last_hud_bytes >= FILE_TRANSFER_HUD_STEP_BYTES
                                   || sent_bytes == total_size)) {
                last_hud_bytes = sent_bytes;
                notify_transfer_hud(path, (float) sent_bytes / (float) total_size, 0);
            }
        }

        if (n < sizeof(stack_buf)) {
            if (ferror(f)) {
                LOGE("Read error while transferring '%s'", path);
                ok = false;
            }
            break;
        }
    }

    fclose(f);

    if (!send_file_end(fp->controller, transfer_id, !ok)) {
        ok = false;
    }

    if (ok) {
        LOGI("In-band transfer complete: %s (%" PRIu64 " bytes)", base, sent_bytes);
        notify_transfer_hud(path, 1.0f, 1);
    } else {
        LOGE("In-band transfer failed: %s", base);
        notify_transfer_hud(path, 0.0f, 2);
    }
    return ok;
}

static bool
push_dir_inband_bounded(struct sc_file_pusher *fp, const char *dir_path,
                        int depth, int *sent_count) {
    if (depth > FILE_PUSHER_MAX_DIR_DEPTH || *sent_count >= FILE_PUSHER_MAX_DIR_FILES) {
        return true;
    }
    DIR *d = opendir(dir_path);
    if (!d) {
        return false;
    }
    bool all_ok = true;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (*sent_count >= FILE_PUSHER_MAX_DIR_FILES) {
            break;
        }
        if (ent->d_name[0] == '.') {
            continue;
        }
        char child[PATH_MAX];
        int n = snprintf(child, sizeof(child), "%s/%s", dir_path, ent->d_name);
        if (n <= 0 || (size_t) n >= sizeof(child)) {
            continue;
        }
        struct stat st;
        if (stat(child, &st) != 0) {
            continue;
        }
        if (S_ISDIR(st.st_mode)) {
            if (!push_dir_inband_bounded(fp, child, depth + 1, sent_count)) {
                all_ok = false;
            }
        } else if (S_ISREG(st.st_mode)) {
            (*sent_count)++;
            if (!push_file_inband(fp, child)) {
                all_ok = false;
            }
        }
    }
    closedir(d);
    return all_ok;
}

static int
run_file_pusher(void *data) {
    struct sc_file_pusher *fp = data;
    struct sc_intr *intr = &fp->intr;

    const char *serial = fp->serial;
    assert(serial);

    const char *push_target = fp->push_target;
    assert(push_target);

    bool is_tls = (strncmp(serial, "tls://", 6) == 0);

    for (;;) {
        sc_mutex_lock(&fp->mutex);
        while (!fp->stopped && sc_vecdeque_is_empty(&fp->queue)) {
            sc_cond_wait(&fp->event_cond, &fp->mutex);
        }
        if (fp->stopped) {
            // stop immediately, do not process further events
            sc_mutex_unlock(&fp->mutex);
            break;
        }

        assert(!sc_vecdeque_is_empty(&fp->queue));
        struct sc_file_pusher_request req = sc_vecdeque_pop(&fp->queue);
        sc_mutex_unlock(&fp->mutex);

        if (req.action == SC_FILE_PUSHER_ACTION_INSTALL_APK) {
            if (is_tls) {
                LOGI("TLS session has no ADB; transferring APK %s to /sdcard/Download/...", req.file);
                push_file_inband(fp, req.file);
            } else {
                LOGI("Installing %s...", req.file);
                notify_transfer_hud(req.file, 0.5f, 0);
                bool ok = sc_adb_install(intr, serial, req.file, 0);
                if (ok) {
                    LOGI("%s successfully installed", req.file);
                    notify_transfer_hud(req.file, 1.0f, 1);
                } else {
                    LOGE("Failed to install %s", req.file);
                    notify_transfer_hud(req.file, 0.0f, 2);
                }
            }
        } else {
            struct stat st;
            bool is_dir = (stat(req.file, &st) == 0 && S_ISDIR(st.st_mode));
            if (is_dir) {
                LOGI("Pushing folder %s in-band (bounded)...", req.file);
                int sent_count = 0;
                push_dir_inband_bounded(fp, req.file, 0, &sent_count);
            } else if (is_tls) {
                LOGI("Pushing %s in-band over mTLS...", req.file);
                push_file_inband(fp, req.file);
            } else {
                LOGI("Pushing %s...", req.file);
                notify_transfer_hud(req.file, 0.25f, 0);
                bool ok = sc_adb_push(intr, serial, req.file, push_target, 0);
                if (ok) {
                    LOGI("%s successfully pushed to %s", req.file, push_target);
                    request_scan_file(fp); // any error already logged
                    notify_transfer_hud(req.file, 1.0f, 1);
                } else {
                    LOGW("ADB push failed for %s; falling back to in-band transfer...", req.file);
                    push_file_inband(fp, req.file);
                }
            }
        }

        sc_file_pusher_request_destroy(&req);
    }
    return 0;
}

bool
sc_file_pusher_start(struct sc_file_pusher *fp) {
    LOGD("Starting file_pusher thread");

    bool ok = sc_thread_create(&fp->thread, run_file_pusher, "scrcpy-file", fp);
    if (!ok) {
        LOGE("Could not start file_pusher thread");
        return false;
    }

    return true;
}

void
sc_file_pusher_stop(struct sc_file_pusher *fp) {
    if (fp->initialized) {
        sc_mutex_lock(&fp->mutex);
        fp->stopped = true;
        sc_cond_signal(&fp->event_cond);
        sc_intr_interrupt(&fp->intr);
        sc_mutex_unlock(&fp->mutex);
    }
}

void
sc_file_pusher_join(struct sc_file_pusher *fp) {
    if (fp->initialized) {
        sc_thread_join(&fp->thread, NULL);
    }
}
