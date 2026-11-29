#include "device_msg.h"

#include <inttypes.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "util/binary.h"
#include "util/log.h"

ssize_t
sc_device_msg_deserialize(const uint8_t *buf, size_t len,
                          struct sc_device_msg *msg) {
    if (!len) {
        return 0; // no message
    }

    msg->type = buf[0];
    switch (msg->type) {
        case DEVICE_MSG_TYPE_CLIPBOARD: {
            if (len < 5) {
                // at least type + empty string length
                return 0; // no complete message
            }
            size_t clipboard_len = sc_read32be(&buf[1]);
            if (clipboard_len > len - 5) {
                return 0; // no complete message
            }
            char *text = malloc(clipboard_len + 1);
            if (!text) {
                LOG_OOM();
                return -1;
            }
            if (clipboard_len) {
                memcpy(text, &buf[5], clipboard_len);
            }
            text[clipboard_len] = '\0';

            msg->clipboard.text = text;
            return 5 + clipboard_len;
        }
        case DEVICE_MSG_TYPE_ACK_CLIPBOARD: {
            if (len < 9) {
                return 0; // no complete message
            }
            uint64_t sequence = sc_read64be(&buf[1]);
            msg->ack_clipboard.sequence = sequence;
            return 9;
        }
        case DEVICE_MSG_TYPE_UHID_OUTPUT: {
            if (len < 5) {
                // at least id + size
                return 0; // not available
            }
            uint16_t id = sc_read16be(&buf[1]);
            size_t size = sc_read16be(&buf[3]);
            if (size > len - 5) {
                return 0; // not available
            }
            uint8_t *data = malloc(size);
            if (!data) {
                LOG_OOM();
                return -1;
            }
            if (size) {
                memcpy(data, &buf[5], size);
            }

            msg->uhid_output.id = id;
            msg->uhid_output.size = size;
            msg->uhid_output.data = data;

            return 5 + size;
        }
        case DEVICE_MSG_TYPE_FILE_BEGIN: {
            if (len < 14) {
                return 0; // type(1) + id(4) + total_size(8) + name_len(1)
            }
            uint32_t transfer_id = sc_read32be(&buf[1]);
            uint64_t total_size = sc_read64be(&buf[5]);
            size_t name_len = buf[13];
            if (name_len > len - 14) {
                return 0; // incomplete
            }
            char *name = malloc(name_len + 1);
            if (!name) {
                LOG_OOM();
                return -1;
            }
            if (name_len) {
                memcpy(name, &buf[14], name_len);
            }
            name[name_len] = '\0';

            msg->file_begin.transfer_id = transfer_id;
            msg->file_begin.total_size = total_size;
            msg->file_begin.name = name;
            return 14 + name_len;
        }
        case DEVICE_MSG_TYPE_FILE_CHUNK: {
            if (len < 9) {
                return 0; // type(1) + id(4) + size(4)
            }
            uint32_t transfer_id = sc_read32be(&buf[1]);
            uint32_t size = sc_read32be(&buf[5]);
            if (size > DEVICE_MSG_FILE_CHUNK_MAX_SIZE) {
                LOGW("Device file chunk exceeds max size: %" PRIu32, size);
                return -1;
            }
            if (size > len - 9) {
                return 0; // incomplete
            }
            uint8_t *data = NULL;
            if (size) {
                data = malloc(size);
                if (!data) {
                    LOG_OOM();
                    return -1;
                }
                memcpy(data, &buf[9], size);
            }
            msg->file_chunk.transfer_id = transfer_id;
            msg->file_chunk.size = size;
            msg->file_chunk.data = data;
            return 9 + size;
        }
        case DEVICE_MSG_TYPE_FILE_END: {
            if (len < 6) {
                return 0; // type(1) + id(4) + cancel(1)
            }
            msg->file_end.transfer_id = sc_read32be(&buf[1]);
            msg->file_end.cancel = buf[5] != 0;
            return 6;
        }
        case DEVICE_MSG_TYPE_FILE_LIST: {
            if (len < 9) {
                return 0; // type(1) + request_id(4) + json_len(4)
            }
            uint32_t request_id = sc_read32be(&buf[1]);
            size_t json_len = sc_read32be(&buf[5]);
            if (json_len > DEVICE_MSG_MAX_SIZE - 9) {
                LOGW("Device file list exceeds max size: %zu", json_len);
                return -1;
            }
            if (json_len > len - 9) {
                return 0; // incomplete
            }
            char *json = malloc(json_len + 1);
            if (!json) {
                LOG_OOM();
                return -1;
            }
            if (json_len) {
                memcpy(json, &buf[9], json_len);
            }
            json[json_len] = '\0';
            msg->file_list.request_id = request_id;
            msg->file_list.json = json;
            return 9 + json_len;
        }
        case DEVICE_MSG_TYPE_VIBRATE: {
            if (len < 2) {
                return 0; // incomplete
            }
            msg->vibrate.active = buf[1] != 0;
            return 2;
        }
        case DEVICE_MSG_TYPE_APP_LIST: {
            if (len < 9) {
                return 0;
            }
            uint32_t request_id = sc_read32be(&buf[1]);
            size_t json_len = sc_read32be(&buf[5]);
            if (json_len > DEVICE_MSG_MAX_SIZE - 9) {
                LOGW("Device app list exceeds max size: %zu", json_len);
                return -1;
            }
            if (json_len > len - 9) {
                return 0;
            }
            char *json = malloc(json_len + 1);
            if (!json) {
                LOG_OOM();
                return -1;
            }
            if (json_len) {
                memcpy(json, &buf[9], json_len);
            }
            json[json_len] = '\0';
            msg->app_list.request_id = request_id;
            msg->app_list.json = json;
            return 9 + json_len;
        }
        case DEVICE_MSG_TYPE_FILE_THUMB: {
            if (len < 9) {
                return 0;
            }
            uint32_t request_id = sc_read32be(&buf[1]);
            uint32_t data_size = sc_read32be(&buf[5]);
            if (data_size > DEVICE_MSG_MAX_SIZE - 9) {
                LOGW("Device file thumb exceeds max size: %" PRIu32, data_size);
                return -1;
            }
            if (data_size > len - 9) {
                return 0;
            }
            uint8_t *data = NULL;
            if (data_size > 0) {
                data = malloc(data_size);
                if (!data) {
                    LOG_OOM();
                    return -1;
                }
                memcpy(data, &buf[9], data_size);
            }
            msg->file_thumb.request_id = request_id;
            msg->file_thumb.size = data_size;
            msg->file_thumb.data = data;
            return 9 + data_size;
        }
        default:
            LOGW("Unknown device message type: %d", (int) msg->type);
            return -1; // error, we cannot recover
    }
}

void
sc_device_msg_destroy(struct sc_device_msg *msg) {
    switch (msg->type) {
        case DEVICE_MSG_TYPE_CLIPBOARD:
            free(msg->clipboard.text);
            break;
        case DEVICE_MSG_TYPE_UHID_OUTPUT:
            free(msg->uhid_output.data);
            break;
        case DEVICE_MSG_TYPE_FILE_BEGIN:
            free(msg->file_begin.name);
            break;
        case DEVICE_MSG_TYPE_FILE_CHUNK:
            free(msg->file_chunk.data);
            break;
        case DEVICE_MSG_TYPE_FILE_LIST:
            free(msg->file_list.json);
            break;
        case DEVICE_MSG_TYPE_APP_LIST:
            free(msg->app_list.json);
            break;
        case DEVICE_MSG_TYPE_FILE_THUMB:
            free(msg->file_thumb.data);
            break;
        default:
            // nothing to do
            break;
    }
}
