#include "common.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "device_msg.h"

static void test_deserialize_clipboard(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_CLIPBOARD,
        0x00, 0x00, 0x00, 0x03, // text length
        0x41, 0x42, 0x43, // "ABC"
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 8);

    assert(msg.type == DEVICE_MSG_TYPE_CLIPBOARD);
    assert(msg.clipboard.text);
    assert(!strcmp("ABC", msg.clipboard.text));

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_clipboard_big(void) {
    uint8_t input[DEVICE_MSG_MAX_SIZE];
    input[0] = DEVICE_MSG_TYPE_CLIPBOARD;
    input[1] = (DEVICE_MSG_TEXT_MAX_LENGTH & 0xff000000u) >> 24;
    input[2] = (DEVICE_MSG_TEXT_MAX_LENGTH & 0x00ff0000u) >> 16;
    input[3] = (DEVICE_MSG_TEXT_MAX_LENGTH & 0x0000ff00u) >> 8;
    input[4] =  DEVICE_MSG_TEXT_MAX_LENGTH & 0x000000ffu;

    memset(input + 5, 'a', DEVICE_MSG_TEXT_MAX_LENGTH);

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == DEVICE_MSG_MAX_SIZE);

    assert(msg.type == DEVICE_MSG_TYPE_CLIPBOARD);
    assert(msg.clipboard.text);
    assert(strlen(msg.clipboard.text) == DEVICE_MSG_TEXT_MAX_LENGTH);
    assert(msg.clipboard.text[0] == 'a');

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_ack_set_clipboard(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_ACK_CLIPBOARD,
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // sequence
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 9);

    assert(msg.type == DEVICE_MSG_TYPE_ACK_CLIPBOARD);
    assert(msg.ack_clipboard.sequence == UINT64_C(0x0102030405060708));
}

static void test_deserialize_uhid_output(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_UHID_OUTPUT,
        0, 42, // id
        0, 5, // size
        0x01, 0x02, 0x03, 0x04, 0x05, // data
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 10);

    assert(msg.type == DEVICE_MSG_TYPE_UHID_OUTPUT);
    assert(msg.uhid_output.id == 42);
    assert(msg.uhid_output.size == 5);

    uint8_t expected[] = {1, 2, 3, 4, 5};
    assert(!memcmp(msg.uhid_output.data, expected, sizeof(expected)));

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_file_begin(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_FILE_BEGIN,
        0x00, 0x00, 0x00, 0x09, // transfer_id
        0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x00, // total_size (131072)
        5, // name_len
        'p', '.', 'p', 'n', 'g',
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 19);
    assert(msg.type == DEVICE_MSG_TYPE_FILE_BEGIN);
    assert(msg.file_begin.transfer_id == 9);
    assert(msg.file_begin.total_size == 131072);
    assert(msg.file_begin.name && !strcmp(msg.file_begin.name, "p.png"));

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_file_chunk(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_FILE_CHUNK,
        0x00, 0x00, 0x00, 0x09, // transfer_id
        0x00, 0x00, 0x00, 0x04, // size
        0xca, 0xfe, 0xba, 0xbe,
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 13);
    assert(msg.type == DEVICE_MSG_TYPE_FILE_CHUNK);
    assert(msg.file_chunk.transfer_id == 9);
    assert(msg.file_chunk.size == 4);
    const uint8_t expected[] = {0xca, 0xfe, 0xba, 0xbe};
    assert(msg.file_chunk.data && !memcmp(msg.file_chunk.data, expected, 4));

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_file_end(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_FILE_END,
        0x00, 0x00, 0x00, 0x09, // transfer_id
        0x00, // cancel = false
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 6);
    assert(msg.type == DEVICE_MSG_TYPE_FILE_END);
    assert(msg.file_end.transfer_id == 9);
    assert(!msg.file_end.cancel);
}

static void test_deserialize_file_list(void) {
    const uint8_t input[] = {
        DEVICE_MSG_TYPE_FILE_LIST,
        0x00, 0x00, 0x00, 0x05, // request_id
        0x00, 0x00, 0x00, 0x02, // json_len
        '[', ']',
    };

    struct sc_device_msg msg;
    ssize_t r = sc_device_msg_deserialize(input, sizeof(input), &msg);
    assert(r == 11);
    assert(msg.type == DEVICE_MSG_TYPE_FILE_LIST);
    assert(msg.file_list.request_id == 5);
    assert(msg.file_list.json && !strcmp(msg.file_list.json, "[]"));

    sc_device_msg_destroy(&msg);
}

static void test_deserialize_vibrate(void) {
    const uint8_t incomplete[] = {
        DEVICE_MSG_TYPE_VIBRATE,
    };
    struct sc_device_msg msg;
    assert(sc_device_msg_deserialize(incomplete, sizeof(incomplete), &msg) == 0);

    const uint8_t on_input[] = {
        DEVICE_MSG_TYPE_VIBRATE,
        0x01,
    };
    ssize_t r = sc_device_msg_deserialize(on_input, sizeof(on_input), &msg);
    assert(r == 2);
    assert(msg.type == DEVICE_MSG_TYPE_VIBRATE);
    assert(msg.vibrate.active);
    sc_device_msg_destroy(&msg);

    const uint8_t off_input[] = {
        DEVICE_MSG_TYPE_VIBRATE,
        0x00,
    };
    r = sc_device_msg_deserialize(off_input, sizeof(off_input), &msg);
    assert(r == 2);
    assert(msg.type == DEVICE_MSG_TYPE_VIBRATE);
    assert(!msg.vibrate.active);
    sc_device_msg_destroy(&msg);
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    test_deserialize_clipboard();
    test_deserialize_clipboard_big();
    test_deserialize_ack_set_clipboard();
    test_deserialize_uhid_output();
    test_deserialize_file_begin();
    test_deserialize_file_chunk();
    test_deserialize_file_end();
    test_deserialize_file_list();
    test_deserialize_vibrate();
    return 0;
}
