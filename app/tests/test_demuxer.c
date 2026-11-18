#include "common.h"

#include <arpa/inet.h>
#include <assert.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "demuxer.h"
#include "trait/packet_sink.h"
#include "util/binary.h"
#include "util/net.h"

struct mock_sink {
    struct sc_packet_sink sink;
    int opened;
    int closed;
    int packets;
    int sessions;
};

#define DOWNCAST(SINK) container_of(SINK, struct mock_sink, sink)

static bool
mock_sink_open(struct sc_packet_sink *sink, const AVCodecParameters *params,
               const struct sc_stream_session *session) {
    (void) params;
    (void) session;
    struct mock_sink *m = DOWNCAST(sink);
    m->opened++;
    return true;
}

static void
mock_sink_close(struct sc_packet_sink *sink) {
    struct mock_sink *m = DOWNCAST(sink);
    m->closed++;
}

static enum sc_sink_result
mock_sink_push(struct sc_packet_sink *sink, const AVPacket *packet) {
    (void) packet;
    struct mock_sink *m = DOWNCAST(sink);
    m->packets++;
    return SC_SINK_OK;
}

static enum sc_sink_result
mock_sink_push_session(struct sc_packet_sink *sink,
                       const struct sc_stream_session *session) {
    (void) session;
    struct mock_sink *m = DOWNCAST(sink);
    m->sessions++;
    return SC_SINK_OK;
}

struct feed_args {
    int listen_fd;
    const uint8_t *data;
    size_t len;
};

static void *
feed_thread(void *arg) {
    struct feed_args *f = arg;
    int cfd = accept(f->listen_fd, NULL, NULL);
    assert(cfd >= 0);
    size_t sent = 0;
    while (sent < f->len) {
        ssize_t w = send(cfd, f->data + sent, f->len - sent, 0);
        if (w <= 0) {
            break;
        }
        sent += (size_t) w;
    }
    close(cfd);
    return NULL;
}

static void
on_demuxer_ended(struct sc_demuxer *demuxer, enum sc_demuxer_status status,
                 void *userdata) {
    (void) demuxer;
    enum sc_demuxer_status *out = userdata;
    *out = status;
}

static enum sc_demuxer_status
run_stream(const uint8_t *bytes, size_t len, struct mock_sink *msink) {
    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    assert(lfd >= 0);
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sin.sin_port = 0;
    assert(bind(lfd, (struct sockaddr *) &sin, sizeof(sin)) == 0);
    assert(listen(lfd, 2) == 0);
    socklen_t slen = sizeof(sin);
    assert(getsockname(lfd, (struct sockaddr *) &sin, &slen) == 0);
    uint16_t port = ntohs(sin.sin_port);

    struct feed_args fa = { .listen_fd = lfd, .data = bytes, .len = len };
    pthread_t th;
    assert(pthread_create(&th, NULL, feed_thread, &fa) == 0);

    sc_socket sock = net_socket();
    assert(sock != SC_SOCKET_NONE);
    assert(net_connect(sock, IPV4_LOCALHOST, port));

    static const struct sc_packet_sink_ops sink_ops = {
        .open = mock_sink_open,
        .close = mock_sink_close,
        .push = mock_sink_push,
        .push_session = mock_sink_push_session,
    };
    memset(msink, 0, sizeof(*msink));
    msink->sink.ops = &sink_ops;

    enum sc_demuxer_status status = SC_DEMUXER_STATUS_DISABLED;
    static const struct sc_demuxer_callbacks cbs = {
        .on_ended = on_demuxer_ended,
    };
    struct sc_demuxer demuxer;
    sc_demuxer_init(&demuxer, "test", sock, false, &cbs, &status);
    sc_packet_source_add_sink(&demuxer.packet_source, &msink->sink);
    assert(sc_demuxer_start(&demuxer));
    sc_demuxer_join(&demuxer);

    net_close(sock);
    pthread_join(th, NULL);
    close(lfd);
    return status;
}

static void
write_session_header(uint8_t out[12], uint32_t width, uint32_t height) {
    sc_write32be(out, UINT32_C(0x80000000));
    sc_write32be(out + 4, width);
    sc_write32be(out + 8, height);
}

static void
write_packet_header(uint8_t out[12], uint64_t pts_flags, uint32_t len) {
    sc_write64be(out, pts_flags);
    sc_write32be(out + 8, len);
}

static void
test_rejects_oversized_initial_dimensions(void) {
    // H.264 codec id + session header with width = 16385 (> 16384 cap)
    uint8_t buf[16];
    sc_write32be(buf, UINT32_C(0x68323634)); // "h264"
    write_session_header(buf + 4, 16385, 1080);

    struct mock_sink msink;
    enum sc_demuxer_status st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.opened == 0);

    // height = 16385 (> 16384 cap)
    write_session_header(buf + 4, 1920, 16385);
    st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.opened == 0);
}

static void
test_rejects_oversized_and_zero_packet_length(void) {
    // Valid codec + session (1920x1080) + packet claiming 16 MiB + 1 bytes
    uint8_t buf[4 + 12 + 12];
    sc_write32be(buf, UINT32_C(0x68323634));
    write_session_header(buf + 4, 1920, 1080);
    write_packet_header(buf + 16, 1000, (16U * 1024U * 1024U) + 1U);

    struct mock_sink msink;
    enum sc_demuxer_status st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.opened == 1);
    assert(msink.closed == 1);
    assert(msink.packets == 0);

    // Zero-length packet must also be rejected
    write_packet_header(buf + 16, 1000, 0);
    st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.packets == 0);
}

static void
test_rejects_oversized_midstream_session_resize(void) {
    uint8_t buf[4 + 12 + 12];
    sc_write32be(buf, UINT32_C(0x68323634));
    write_session_header(buf + 4, 1920, 1080);
    write_session_header(buf + 16, 16385, 1080);

    struct mock_sink msink;
    enum sc_demuxer_status st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.opened == 1);
    assert(msink.sessions == 0);
}

static void
test_rejects_session_header_on_audio_stream(void) {
    uint8_t buf[4 + 12];
    sc_write32be(buf, UINT32_C(0x6f707573)); // "opus"
    write_session_header(buf + 4, 1920, 1080);

    struct mock_sink msink;
    enum sc_demuxer_status st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_ERROR);
    assert(msink.opened == 1);
    assert(msink.sessions == 0);
}

static void
test_accepts_valid_video_stream(void) {
    uint8_t buf[4 + 12 + 12 + 4];
    sc_write32be(buf, UINT32_C(0x68323634));
    write_session_header(buf + 4, 1920, 1080);
    write_packet_header(buf + 16, 42, 4);
    buf[28] = 0x00;
    buf[29] = 0x00;
    buf[30] = 0x00;
    buf[31] = 0x01;

    struct mock_sink msink;
    enum sc_demuxer_status st = run_stream(buf, sizeof(buf), &msink);
    assert(st == SC_DEMUXER_STATUS_EOS);
    assert(msink.opened == 1);
    assert(msink.closed == 1);
    assert(msink.packets == 1);
}

int
main(void) {
    signal(SIGPIPE, SIG_IGN);
    test_rejects_oversized_initial_dimensions();
    test_rejects_oversized_and_zero_packet_length();
    test_rejects_oversized_midstream_session_resize();
    test_rejects_session_header_on_audio_stream();
    test_accepts_valid_video_stream();
    return 0;
}
