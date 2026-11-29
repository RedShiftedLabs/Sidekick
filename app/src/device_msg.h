#ifndef SC_DEVICEMSG_H
#define SC_DEVICEMSG_H

#include "common.h"

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#define DEVICE_MSG_MAX_SIZE (1 << 18) // 256k
// type: 1 byte; length: 4 bytes
#define DEVICE_MSG_TEXT_MAX_LENGTH (DEVICE_MSG_MAX_SIZE - 5)

#define DEVICE_MSG_FILE_NAME_MAX_LENGTH 255
#define DEVICE_MSG_FILE_CHUNK_MAX_SIZE 65536

enum sc_device_msg_type {
    DEVICE_MSG_TYPE_CLIPBOARD,
    DEVICE_MSG_TYPE_ACK_CLIPBOARD,
    DEVICE_MSG_TYPE_UHID_OUTPUT,
    DEVICE_MSG_TYPE_FILE_BEGIN,
    DEVICE_MSG_TYPE_FILE_CHUNK,
    DEVICE_MSG_TYPE_FILE_END,
    DEVICE_MSG_TYPE_FILE_LIST,
    DEVICE_MSG_TYPE_VIBRATE,
    DEVICE_MSG_TYPE_APP_LIST,
    DEVICE_MSG_TYPE_FILE_THUMB,
};

struct sc_device_msg {
    enum sc_device_msg_type type;
    union {
        struct {
            char *text; // owned, to be freed by free()
        } clipboard;
        struct {
            uint64_t sequence;
        } ack_clipboard;
        struct {
            uint16_t id;
            uint16_t size;
            uint8_t *data; // owned, to be freed by free()
        } uhid_output;
        struct {
            uint32_t transfer_id;
            uint64_t total_size;
            char *name; // owned, to be freed by free()
        } file_begin;
        struct {
            uint32_t transfer_id;
            uint32_t size;
            uint8_t *data; // owned, to be freed by free()
        } file_chunk;
        struct {
            uint32_t transfer_id;
            bool cancel;
        } file_end;
        struct {
            uint32_t request_id;
            char *json; // owned, to be freed by free()
        } file_list;
        struct {
            bool active;
        } vibrate;
        struct {
            uint32_t request_id;
            char *json; // owned, to be freed by free()
        } app_list;
        struct {
            uint32_t request_id;
            uint32_t size;
            uint8_t *data; // owned, to be freed by free()
        } file_thumb;
    };
};

// return the number of bytes consumed (0 for no msg available, -1 on error)
ssize_t
sc_device_msg_deserialize(const uint8_t *buf, size_t len,
                          struct sc_device_msg *msg);

void
sc_device_msg_destroy(struct sc_device_msg *msg);

#endif
