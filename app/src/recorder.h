#ifndef SC_RECORDER_H
#define SC_RECORDER_H

#include "common.h"

#include <stdbool.h>
#include <stdint.h>
#include <libavcodec/packet.h>
#include <libavformat/avformat.h>

#include "options.h"
#include "trait/packet_sink.h"
#include "util/thread.h"
#include "util/vecdeque.h"

struct sc_recorder_queue SC_VECDEQUE(AVPacket *);

struct sc_recorder_stream {
    int index;
    int64_t last_pts;
};

struct sc_recorder {
    struct sc_packet_sink video_packet_sink;
    struct sc_packet_sink audio_packet_sink;

    /* The audio flag is unprotected:
     *  - it is initialized from sc_recorder_init() from the main thread;
     *  - it may be reset once from the recorder thread if the audio is
     *    disabled dynamically.
     *
     * Therefore, once the recorder thread is started, only the recorder thread
     * may access it without data races.
     */
    bool audio;
    bool video;

    enum sc_orientation orientation;

    char *filename;
    enum sc_record_format format;
    AVFormatContext *ctx;

    sc_thread thread;
    sc_mutex mutex;
    sc_cond cond;
    // set on sc_recorder_stop(), packet_sink close or recording failure
    bool stopped;
    struct sc_recorder_queue video_queue;
    struct sc_recorder_queue audio_queue;

    // wake up the recorder thread once the video or audio codec is known
    bool video_init;
    bool audio_init;

    bool video_expects_config_packet;
    bool audio_expects_config_packet;

    struct sc_recorder_stream video_stream;
    struct sc_recorder_stream audio_stream;

    const struct sc_recorder_callbacks *cbs;
    void *cbs_userdata;
};

struct sc_recorder_callbacks {
    void (*on_ended)(struct sc_recorder *recorder, bool success,
                     void *userdata);
};

bool
sc_recorder_init(struct sc_recorder *recorder, const char *filename,
                 enum sc_record_format format, bool video, bool audio,
                 enum sc_orientation orientation,
                 const struct sc_recorder_callbacks *cbs, void *cbs_userdata);

bool
sc_recorder_start(struct sc_recorder *recorder);

void
sc_recorder_stop(struct sc_recorder *recorder);

void
sc_recorder_join(struct sc_recorder *recorder);

void
sc_recorder_destroy(struct sc_recorder *recorder);

struct sc_controller;
struct sc_stream_session;

struct sc_live_recorder_tap {
    struct sc_packet_sink video_sink;
    struct sc_packet_sink audio_sink;

    sc_mutex mutex;
    struct sc_controller *controller;
    bool has_video;
    bool has_audio;

    AVCodecParameters *video_params;
    AVCodecParameters *audio_params;
    const struct sc_stream_session *video_session;
    const struct sc_stream_session *audio_session;
    AVPacket *video_config_pkt;
    AVPacket *audio_config_pkt;

    struct sc_recorder *active_recorder;
    bool active;
    bool waiting_for_keyframe;
    int64_t video_pts_offset;
    int64_t audio_pts_offset;
    bool has_video_offset;
    bool has_audio_offset;
    bool has_media_packets;
    char *current_filename;
};

bool
sc_live_recorder_tap_init(struct sc_live_recorder_tap *tap,
                          struct sc_controller *controller,
                          bool video, bool audio);

void
sc_live_recorder_tap_destroy(struct sc_live_recorder_tap *tap);

bool
sc_live_recorder_tap_start(struct sc_live_recorder_tap *tap,
                           const char *filename,
                           enum sc_record_format format,
                           enum sc_orientation orientation,
                           const struct sc_recorder_callbacks *cbs,
                           void *cbs_userdata);

void
sc_live_recorder_tap_stop(struct sc_live_recorder_tap *tap);

bool
sc_live_recorder_tap_is_active(struct sc_live_recorder_tap *tap);

bool
sc_live_recorder_tap_had_media(struct sc_live_recorder_tap *tap);

const char *
sc_live_recorder_tap_filename(const struct sc_live_recorder_tap *tap);

#endif
