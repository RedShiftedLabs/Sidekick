#import "webrtc_bridge.h"

#import <Foundation/Foundation.h>
#include <rtc/rtc.h>

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "util/log.h"
#include "util/tick.h"

#define SC_WEBRTC_MAX_STREAMS 4
#define SC_WEBRTC_BUFFER_SIZE (64 * 1024)

struct sc_webrtc_stream {
    int client_sock;
    int dc;
    volatile bool open;
    volatile bool closed;
    pthread_t pump_thread;
    struct sc_webrtc_bridge *bridge;
    char label[32];
};

struct sc_webrtc_bridge {
    struct sc_webrtc_config config;
    int pc;
    int server_sock;
    uint16_t local_port;

    pthread_mutex_t mutex;
    pthread_cond_t cond;

    char *local_sdp;
    char *local_sdp_type;
    volatile bool gathering_done;
    volatile bool connected;
    volatile bool failed;
    volatile bool stopped;

    char *remote_sdp;
    char *remote_sdp_type;

    char *candidates[64];
    char *candidate_mids[64];
    size_t candidate_count;

    struct sc_webrtc_stream streams[SC_WEBRTC_MAX_STREAMS];
    pthread_t listen_thread;
};

// Forward declarations of RTC callbacks
static void RTC_API rtc_description_cb(int pc, const char *sdp, const char *type, void *ptr);
static void RTC_API rtc_candidate_cb(int pc, const char *cand, const char *mid, void *ptr);
static void RTC_API rtc_state_cb(int pc, rtcState state, void *ptr);
static void RTC_API rtc_gathering_cb(int pc, rtcGatheringState state, void *ptr);
static void RTC_API dc_open_cb(int id, void *ptr);
static void RTC_API dc_closed_cb(int id, void *ptr);
static void RTC_API dc_message_cb(int id, const char *message, int size, void *ptr);

static void *webrtc_listen_thread_fn(void *arg);
static void *webrtc_socket_pump_thread_fn(void *arg);

struct sc_webrtc_bridge *
sc_webrtc_bridge_create(const struct sc_webrtc_config *config) {
    rtcInitLogger(RTC_LOG_WARNING, NULL);

    struct sc_webrtc_bridge *bridge = calloc(1, sizeof(*bridge));
    if (!bridge) {
        LOGE("Failed to allocate memory for WebRTC bridge");
        return NULL;
    }

    if (config) {
        bridge->config.stun_server = (config->stun_server && config->stun_server[0] != '\0')
            ? strdup(config->stun_server) : strdup(SC_WEBRTC_DEFAULT_STUN);
        bridge->config.cloud_backend = (config->cloud_backend && config->cloud_backend[0] != '\0')
            ? strdup(config->cloud_backend) : strdup("");
        bridge->config.user_id = (config->user_id && config->user_id[0] != '\0')
            ? strdup(config->user_id) : strdup("");
        bridge->config.peer_device_id = (config->peer_device_id && config->peer_device_id[0] != '\0')
            ? strdup(config->peer_device_id) : strdup("android_peer");
        bridge->config.ble_key_path = (config->ble_key_path && config->ble_key_path[0] != '\0')
            ? strdup(config->ble_key_path) : strdup("");
        bridge->config.ble_counter_path = (config->ble_counter_path && config->ble_counter_path[0] != '\0')
            ? strdup(config->ble_counter_path) : strdup("");
        bridge->config.timeout_ms = config->timeout_ms > 0 ? config->timeout_ms : SC_WEBRTC_DEFAULT_TIMEOUT_MS;
    } else {
        bridge->config.stun_server = strdup(SC_WEBRTC_DEFAULT_STUN);
        bridge->config.cloud_backend = strdup("");
        bridge->config.user_id = strdup("");
        bridge->config.peer_device_id = strdup("android_peer");
        bridge->config.ble_key_path = strdup("");
        bridge->config.ble_counter_path = strdup("");
        bridge->config.timeout_ms = SC_WEBRTC_DEFAULT_TIMEOUT_MS;
    }

    pthread_mutex_init(&bridge->mutex, NULL);
    pthread_cond_init(&bridge->cond, NULL);
    bridge->pc = -1;
    bridge->server_sock = -1;

    for (size_t i = 0; i < SC_WEBRTC_MAX_STREAMS; ++i) {
        bridge->streams[i].client_sock = -1;
        bridge->streams[i].dc = -1;
        bridge->streams[i].bridge = bridge;
    }

    return bridge;
}

static void RTC_API
rtc_description_cb(int pc, const char *sdp, const char *type, void *ptr) {
    (void) pc;
    struct sc_webrtc_bridge *bridge = ptr;
    if (!bridge || !sdp || !type) return;

    pthread_mutex_lock(&bridge->mutex);
    free(bridge->local_sdp);
    free(bridge->local_sdp_type);
    bridge->local_sdp = strdup(sdp);
    bridge->local_sdp_type = strdup(type);
    LOGI("WebRTC generated local %s SDP (%" PRIu64 " bytes)", type, (uint64_t)strlen(sdp));
    pthread_cond_broadcast(&bridge->cond);
    pthread_mutex_unlock(&bridge->mutex);
}

static void RTC_API
rtc_candidate_cb(int pc, const char *cand, const char *mid, void *ptr) {
    (void) pc;
    struct sc_webrtc_bridge *bridge = ptr;
    if (!bridge || !cand) return;

    pthread_mutex_lock(&bridge->mutex);
    if (bridge->candidate_count < 64) {
        bridge->candidates[bridge->candidate_count] = strdup(cand);
        bridge->candidate_mids[bridge->candidate_count] = mid ? strdup(mid) : strdup("0");
        bridge->candidate_count++;
        LOGD("WebRTC discovered local candidate [%s]: %s", mid ? mid : "0", cand);
    }
    pthread_cond_broadcast(&bridge->cond);
    pthread_mutex_unlock(&bridge->mutex);
}

static void RTC_API
rtc_state_cb(int pc, rtcState state, void *ptr) {
    (void) pc;
    struct sc_webrtc_bridge *bridge = ptr;
    if (!bridge) return;

    pthread_mutex_lock(&bridge->mutex);
    switch (state) {
        case RTC_CONNECTED:
            LOGI("WebRTC DataChannel PeerConnection connected successfully over STUN");
            bridge->connected = true;
            bridge->failed = false;
            pthread_cond_broadcast(&bridge->cond);
            break;
        case RTC_DISCONNECTED:
            LOGW("WebRTC PeerConnection disconnected");
            bridge->connected = false;
            break;
        case RTC_FAILED:
            LOGE("WebRTC PeerConnection ICE/DTLS negotiation failed");
            bridge->connected = false;
            bridge->failed = true;
            pthread_cond_broadcast(&bridge->cond);
            break;
        case RTC_CLOSED:
            LOGI("WebRTC PeerConnection closed");
            bridge->connected = false;
            break;
        default:
            break;
    }
    pthread_mutex_unlock(&bridge->mutex);
}

static void RTC_API
rtc_gathering_cb(int pc, rtcGatheringState state, void *ptr) {
    (void) pc;
    struct sc_webrtc_bridge *bridge = ptr;
    if (!bridge) return;

    pthread_mutex_lock(&bridge->mutex);
    if (state == RTC_GATHERING_COMPLETE) {
        LOGI("WebRTC ICE candidate gathering completed (%zu candidates collected)", bridge->candidate_count);
        bridge->gathering_done = true;
        pthread_cond_broadcast(&bridge->cond);
    }
    pthread_mutex_unlock(&bridge->mutex);
}

static void RTC_API
dc_open_cb(int id, void *ptr) {
    struct sc_webrtc_stream *stream = ptr;
    if (!stream) return;
    LOGI("DataChannel '%s' (id=%d) OPEN - activating transparent loopback bridge", stream->label, id);
    stream->open = true;
}

static void RTC_API
dc_closed_cb(int id, void *ptr) {
    struct sc_webrtc_stream *stream = ptr;
    if (!stream) return;
    LOGI("DataChannel '%s' (id=%d) CLOSED", stream->label, id);
    stream->open = false;
    stream->closed = true;
    if (stream->client_sock != -1) {
        shutdown(stream->client_sock, SHUT_RDWR);
        close(stream->client_sock);
        stream->client_sock = -1;
    }
}

static void RTC_API
dc_message_cb(int id, const char *message, int size, void *ptr) {
    (void) id;
    struct sc_webrtc_stream *stream = ptr;
    if (!stream || stream->client_sock == -1 || size <= 0 || !message) {
        return;
    }

    const char *p = message;
    int remaining = size;
    while (remaining > 0) {
        ssize_t sent = send(stream->client_sock, p, remaining, 0);
        if (sent <= 0) {
            if (sent < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            LOGE("Error writing DataChannel bytes to loopback client socket: %s", strerror(errno));
            break;
        }
        p += sent;
        remaining -= sent;
    }
}

/**
 * Exchange WebRTC SDP offer/answer and ICE candidates via CloudSync signaling.
 */
static bool
exchange_signaling_cloud(struct sc_webrtc_bridge *bridge) {
    @autoreleasepool {
        NSString *backend = (bridge->config.cloud_backend && strlen(bridge->config.cloud_backend) > 0)
            ? [NSString stringWithUTF8String:bridge->config.cloud_backend] : nil;
        if (!backend || backend.length == 0) {
            backend = [[NSUserDefaults standardUserDefaults] stringForKey:@"cloud_sync_backend_url"];
        }
        if (!backend || backend.length == 0) {
            const char *env_backend = getenv("SCRCPY_CLOUD_BACKEND");
            if (env_backend && strlen(env_backend) > 0) {
                backend = [NSString stringWithUTF8String:env_backend];
            }
        }
        if (!backend || backend.length == 0) {
            backend = @"mock://sidekick-cloud.local";
        }

        NSString *userId = (bridge->config.user_id && strlen(bridge->config.user_id) > 0)
            ? [NSString stringWithUTF8String:bridge->config.user_id] : nil;
        if (!userId || userId.length == 0) {
            userId = [[NSUserDefaults standardUserDefaults] stringForKey:@"cloud_sync_user_id"];
            if (!userId || userId.length == 0) {
                NSString *profileJson = [[NSUserDefaults standardUserDefaults] stringForKey:@"sidekick_google_profile_json"];
                if (profileJson.length > 0) {
                    NSDictionary *dict = [NSJSONSerialization JSONObjectWithData:[profileJson dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
                    if ([dict isKindOfClass:[NSDictionary class]]) {
                        id rawUid = dict[@"uid"];
                        if ([rawUid isKindOfClass:[NSString class]] && [(NSString *)rawUid length] > 0) {
                            userId = (NSString *)rawUid;
                        } else if ([rawUid isKindOfClass:[NSNumber class]]) {
                            userId = [(NSNumber *)rawUid stringValue];
                        }
                    }
                }
            }
        }
        if (!userId || userId.length == 0) {
            userId = @"default";
        }

        NSString *peerId = (bridge->config.peer_device_id && strlen(bridge->config.peer_device_id) > 0)
            ? [NSString stringWithUTF8String:bridge->config.peer_device_id] : nil;
        if (!peerId || peerId.length == 0) {
            peerId = @"android_peer";
        }

        NSString *safeUserId = [userId stringByAddingPercentEncodingWithAllowedCharacters:[NSCharacterSet URLPathAllowedCharacterSet]] ?: @"default";
        NSString *safePeerId = [peerId stringByAddingPercentEncodingWithAllowedCharacters:[NSCharacterSet URLPathAllowedCharacterSet]] ?: @"android_peer";
        NSString *roomId = [NSString stringWithFormat:@"user-%@", safeUserId];

        NSString *localSdp = (bridge->local_sdp && strlen(bridge->local_sdp) > 0)
            ? [NSString stringWithUTF8String:bridge->local_sdp] : nil;
        if (!localSdp) {
            localSdp = @"";
        }

        if ([backend hasPrefix:@"mock://"]) {
            LOGI("WebRTC signaling: local mock IPC relay mode (room: %s)", [roomId UTF8String]);
            NSString *tmpDir = [NSTemporaryDirectory() stringByAppendingPathComponent:@"sidekick_signaling"];
            [[NSFileManager defaultManager] createDirectoryAtPath:tmpDir withIntermediateDirectories:YES attributes:nil error:nil];

            NSString *offerPath = [tmpDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@_offer.json", roomId]];
            NSString *answerPath = [tmpDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@_answer.json", roomId]];
            NSString *candMacPath = [tmpDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@_candidates_macos.json", roomId]];
            NSString *candAndroidPath = [tmpDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@_candidates_android.json", roomId]];

            // Clean up any stale answer/candidates from previous runs for this room
            [[NSFileManager defaultManager] removeItemAtPath:answerPath error:nil];
            [[NSFileManager defaultManager] removeItemAtPath:candAndroidPath error:nil];

            // 1. Write local offer
            NSDictionary *offerDict = @{
                @"sdp": localSdp ?: @"",
                @"type": @"offer",
                @"peerId": (peerId && peerId.length > 0) ? peerId : @"android_peer",
                @"timestamp": @((int64_t)([[NSDate date] timeIntervalSince1970] * 1000))
            };
            NSData *offerData = [NSJSONSerialization dataWithJSONObject:offerDict options:NSJSONWritingPrettyPrinted error:nil];
            [offerData writeToFile:offerPath atomically:YES];

            // 2. Write local candidates
            pthread_mutex_lock(&bridge->mutex);
            NSMutableArray *candList = [NSMutableArray array];
            for (size_t i = 0; i < bridge->candidate_count; ++i) {
                NSString *cSdp = (bridge->candidates[i] && strlen(bridge->candidates[i]) > 0)
                    ? [NSString stringWithUTF8String:bridge->candidates[i]] : nil;
                NSString *cMid = (bridge->candidate_mids[i] && strlen(bridge->candidate_mids[i]) > 0)
                    ? [NSString stringWithUTF8String:bridge->candidate_mids[i]] : nil;
                [candList addObject:@{
                    @"sdp": cSdp ?: @"",
                    @"sdpMid": cMid ?: @"0",
                    @"sdpMLineIndex": @(0),
                    @"peerId": (peerId && peerId.length > 0) ? peerId : @"android_peer"
                }];
            }
            pthread_mutex_unlock(&bridge->mutex);
            NSData *candData = [NSJSONSerialization dataWithJSONObject:@{@"candidates": candList ?: @[]} options:0 error:nil];
            [candData writeToFile:candMacPath atomically:YES];

            // 3. Poll for mock answer
            sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(bridge->config.timeout_ms);
            while (sc_tick_now() < deadline && !bridge->stopped) {
                if ([[NSFileManager defaultManager] fileExistsAtPath:answerPath]) {
                    NSData *ansData = [NSData dataWithContentsOfFile:answerPath];
                    if (ansData) {
                        NSDictionary *json = [NSJSONSerialization JSONObjectWithData:ansData options:0 error:nil];
                        if ([json isKindOfClass:[NSDictionary class]]) {
                            id rawSdp = json[@"sdp"];
                            if ([rawSdp isKindOfClass:[NSString class]] && [(NSString *)rawSdp length] > 0) {
                                NSString *ansSdp = (NSString *)rawSdp;
                                LOGI("Discovered local mock WebRTC SDP answer");
                                pthread_mutex_lock(&bridge->mutex);
                                free(bridge->remote_sdp);
                                bridge->remote_sdp = strdup([ansSdp UTF8String]);
                                free(bridge->remote_sdp_type);
                                bridge->remote_sdp_type = strdup("answer");
                                pthread_mutex_unlock(&bridge->mutex);
                                rtcSetRemoteDescription(bridge->pc, bridge->remote_sdp, "answer");

                                // Also read remote candidates if available
                                if ([[NSFileManager defaultManager] fileExistsAtPath:candAndroidPath]) {
                                    NSData *cData = [NSData dataWithContentsOfFile:candAndroidPath];
                                    if (cData) {
                                        NSDictionary *cJson = [NSJSONSerialization JSONObjectWithData:cData options:0 error:nil];
                                        if ([cJson isKindOfClass:[NSDictionary class]]) {
                                            id cArr = cJson[@"candidates"];
                                            if ([cArr isKindOfClass:[NSArray class]]) {
                                                for (id c in (NSArray *)cArr) {
                                                    if ([c isKindOfClass:[NSDictionary class]]) {
                                                        id rawCSdp = c[@"sdp"];
                                                        id rawCMid = c[@"sdpMid"];
                                                        if ([rawCSdp isKindOfClass:[NSString class]] && [(NSString *)rawCSdp length] > 0) {
                                                            NSString *sdp = (NSString *)rawCSdp;
                                                            NSString *mid = ([rawCMid isKindOfClass:[NSString class]] || [rawCMid isKindOfClass:[NSNumber class]])
                                                                ? [NSString stringWithFormat:@"%@", rawCMid] : @"0";
                                                            rtcAddRemoteCandidate(bridge->pc, [sdp UTF8String], [mid UTF8String]);
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                return true;
                            }
                        }
                    }
                }
                usleep(100000); // 100 ms
            }
            return false;
        }

        NSString *offerUrlStr = [NSString stringWithFormat:@"%@/relay/%@/signaling/offer.json", backend, roomId];
        NSString *answerUrlStr = [NSString stringWithFormat:@"%@/relay/%@/signaling/answer.json", backend, roomId];
        NSString *macCandidatesUrlStr = [NSString stringWithFormat:@"%@/relay/%@/signaling/candidates/macos.json", backend, roomId];
        NSString *remoteCandidatesUrlStr = [NSString stringWithFormat:@"%@/relay/%@/signaling/candidates/%@.json", backend, roomId, safePeerId];

        NSURL *offerUrl = [NSURL URLWithString:offerUrlStr];
        NSURL *answerUrl = [NSURL URLWithString:answerUrlStr];
        NSURL *macCandidatesUrl = [NSURL URLWithString:macCandidatesUrlStr];
        NSURL *remoteCandidatesUrl = [NSURL URLWithString:remoteCandidatesUrlStr];
        if (!offerUrl || !answerUrl || !macCandidatesUrl || !remoteCandidatesUrl) {
            LOGE("Invalid WebRTC signaling URL constructed");
            return false;
        }

        // 1. Post local SDP offer
        NSMutableURLRequest *offerReq = [NSMutableURLRequest requestWithURL:offerUrl];
        [offerReq setHTTPMethod:@"PUT"];
        [offerReq setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];

        NSDictionary *offerDict = @{
            @"sdp": localSdp ?: @"",
            @"type": @"offer",
            @"peerId": (peerId && peerId.length > 0) ? peerId : @"android_peer",
            @"timestamp": @((int64_t)([[NSDate date] timeIntervalSince1970] * 1000))
        };
        NSData *offerBody = [NSJSONSerialization dataWithJSONObject:offerDict options:0 error:nil];
        [offerReq setHTTPBody:offerBody];

        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        __block BOOL offerSuccess = NO;

        NSURLSessionDataTask *task = [[NSURLSession sharedSession] dataTaskWithRequest:offerReq
            completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
                (void) data;
                if (!error && [(NSHTTPURLResponse *)response statusCode] < 300) {
                    offerSuccess = YES;
                } else {
                    LOGW("CloudSync offer publish failed: %s", error ? [[error localizedDescription] UTF8String] : "HTTP error");
                }
                dispatch_semaphore_signal(sem);
            }];
        [task resume];
        intptr_t semRes = dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC));
        if (semRes != 0) {
            [task cancel];
            LOGW("CloudSync offer publish timed out");
            return false;
        }

        if (!offerSuccess) {
            LOGW("Could not dispatch SDP offer via CloudSync");
            return false;
        }

        // 2. Post local ICE candidates
        pthread_mutex_lock(&bridge->mutex);
        NSMutableArray *candList = [NSMutableArray array];
        for (size_t i = 0; i < bridge->candidate_count; ++i) {
            NSString *cSdp = (bridge->candidates[i] && strlen(bridge->candidates[i]) > 0)
                ? [NSString stringWithUTF8String:bridge->candidates[i]] : nil;
            NSString *cMid = (bridge->candidate_mids[i] && strlen(bridge->candidate_mids[i]) > 0)
                ? [NSString stringWithUTF8String:bridge->candidate_mids[i]] : nil;
            [candList addObject:@{
                @"sdp": cSdp ?: @"",
                @"sdpMid": cMid ?: @"0",
                @"sdpMLineIndex": @(0),
                @"peerId": @"macos"
            }];
        }
        pthread_mutex_unlock(&bridge->mutex);

        NSMutableURLRequest *candReq = [NSMutableURLRequest requestWithURL:macCandidatesUrl];
        [candReq setHTTPMethod:@"PUT"];
        [candReq setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];
        NSData *candBody = [NSJSONSerialization dataWithJSONObject:@{@"candidates": candList ?: @[]} options:0 error:nil];
        [candReq setHTTPBody:candBody];
        NSURLSessionDataTask *candTask = [[NSURLSession sharedSession] dataTaskWithRequest:candReq
            completionHandler:^(NSData *d, NSURLResponse *r, NSError *e) { (void)d; (void)r; (void)e; }];
        [candTask resume];

        // 3. Poll for remote SDP answer
        sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(bridge->config.timeout_ms);
        NSString *answerSdp = nil;

        while (sc_tick_now() < deadline && !bridge->stopped) {
            NSMutableURLRequest *pollReq = [NSMutableURLRequest requestWithURL:answerUrl];
            [pollReq setHTTPMethod:@"GET"];

            dispatch_semaphore_t pollSem = dispatch_semaphore_create(0);
            __block NSString *pollSdp = nil;
            NSURLSessionDataTask *pollTask = [[NSURLSession sharedSession] dataTaskWithRequest:pollReq
                completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
                    if (!error && data && [(NSHTTPURLResponse *)response statusCode] == 200) {
                        NSDictionary *json = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
                        if ([json isKindOfClass:[NSDictionary class]]) {
                            id raw = json[@"sdp"];
                            if ([raw isKindOfClass:[NSString class]] && [(NSString *)raw length] > 0) {
                                pollSdp = (NSString *)raw;
                            }
                        }
                    }
                    dispatch_semaphore_signal(pollSem);
                }];
            [pollTask resume];
            intptr_t pollWait = dispatch_semaphore_wait(pollSem, dispatch_time(DISPATCH_TIME_NOW, 1 * NSEC_PER_SEC));
            if (pollWait != 0) {
                [pollTask cancel];
            } else if (pollSdp && pollSdp.length > 0) {
                answerSdp = pollSdp;
            }

            if (answerSdp && answerSdp.length > 0) {
                LOGI("Discovered SDP answer from remote companion via CloudSync");
                pthread_mutex_lock(&bridge->mutex);
                free(bridge->remote_sdp);
                bridge->remote_sdp = strdup([answerSdp UTF8String]);
                free(bridge->remote_sdp_type);
                bridge->remote_sdp_type = strdup("answer");
                pthread_mutex_unlock(&bridge->mutex);
                rtcSetRemoteDescription(bridge->pc, bridge->remote_sdp, "answer");

                // Also fetch remote candidates from Android peer
                NSMutableURLRequest *remoteCandReq = [NSMutableURLRequest requestWithURL:remoteCandidatesUrl];
                [remoteCandReq setHTTPMethod:@"GET"];
                dispatch_semaphore_t rCandSem = dispatch_semaphore_create(0);
                __block NSData *rCandData = nil;
                NSURLSessionDataTask *rCandTask = [[NSURLSession sharedSession] dataTaskWithRequest:remoteCandReq
                    completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
                        if (!error && data && [(NSHTTPURLResponse *)response statusCode] == 200) {
                            rCandData = data;
                        }
                        dispatch_semaphore_signal(rCandSem);
                    }];
                [rCandTask resume];
                intptr_t rCandWait = dispatch_semaphore_wait(rCandSem, dispatch_time(DISPATCH_TIME_NOW, 1 * NSEC_PER_SEC));
                if (rCandWait != 0) {
                    [rCandTask cancel];
                } else if (rCandData) {
                    NSDictionary *json = [NSJSONSerialization JSONObjectWithData:rCandData options:0 error:nil];
                    if ([json isKindOfClass:[NSDictionary class]]) {
                        id cands = json[@"candidates"];
                        if ([cands isKindOfClass:[NSArray class]]) {
                            for (id c in (NSArray *)cands) {
                                if ([c isKindOfClass:[NSDictionary class]]) {
                                    id rawSdp = c[@"sdp"];
                                    id rawMid = c[@"sdpMid"];
                                    if ([rawSdp isKindOfClass:[NSString class]] && [(NSString *)rawSdp length] > 0) {
                                        NSString *sdp = (NSString *)rawSdp;
                                        NSString *mid = ([rawMid isKindOfClass:[NSString class]] || [rawMid isKindOfClass:[NSNumber class]])
                                            ? [NSString stringWithFormat:@"%@", rawMid] : @"0";
                                        rtcAddRemoteCandidate(bridge->pc, [sdp UTF8String], [mid UTF8String]);
                                    }
                                }
                            }
                        } else {
                            id rawSdp = json[@"sdp"];
                            if ([rawSdp isKindOfClass:[NSString class]] && [(NSString *)rawSdp length] > 0) {
                                id rawMid = json[@"sdpMid"];
                                NSString *sdp = (NSString *)rawSdp;
                                NSString *mid = ([rawMid isKindOfClass:[NSString class]] || [rawMid isKindOfClass:[NSNumber class]])
                                    ? [NSString stringWithFormat:@"%@", rawMid] : @"0";
                                rtcAddRemoteCandidate(bridge->pc, [sdp UTF8String], [mid UTF8String]);
                            }
                        }
                    }
                }

                return true;
            }

            usleep(250000); // 250 ms poll interval
        }

        return false;
    }
}

static void *
webrtc_socket_pump_thread_fn(void *arg) {
    struct sc_webrtc_stream *stream = arg;
    char buffer[SC_WEBRTC_BUFFER_SIZE];

    // Wait until DataChannel is open (with 5 second deadline)
    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(5000);
    while (!stream->open && !stream->closed && !stream->bridge->stopped && sc_tick_now() < deadline) {
        usleep(5000);
    }

    if (!stream->open) {
        LOGW("DataChannel '%s' failed to open within 5s; aborting stream", stream->label);
        stream->closed = true;
        if (stream->client_sock != -1) {
            close(stream->client_sock);
            stream->client_sock = -1;
        }
        return NULL;
    }

    LOGD("Socket pump started for '%s'", stream->label);

    while (stream->open && !stream->closed && !stream->bridge->stopped) {
        ssize_t bytes_read = recv(stream->client_sock, buffer, sizeof(buffer), 0);
        if (bytes_read <= 0) {
            if (bytes_read < 0 && (errno == EINTR || errno == EAGAIN)) {
                continue;
            }
            LOGD("Loopback TCP connection ended for '%s'", stream->label);
            break;
        }

        int ret = rtcSendMessage(stream->dc, buffer, (int)bytes_read);
        if (ret < 0) {
            LOGW("rtcSendMessage failed on '%s' (code %d)", stream->label, ret);
            break;
        }
    }

    stream->closed = true;
    stream->open = false;
    if (stream->client_sock != -1) {
        close(stream->client_sock);
        stream->client_sock = -1;
    }
    return NULL;
}

static void *
webrtc_listen_thread_fn(void *arg) {
    struct sc_webrtc_bridge *bridge = arg;

    while (!bridge->stopped) {
        struct sockaddr_in client_addr;
        socklen_t client_len = sizeof(client_addr);
        int client_sock = accept(bridge->server_sock, (struct sockaddr *)&client_addr, &client_len);
        if (client_sock < 0) {
            if (bridge->stopped) break;
            if (errno == EINTR || errno == EAGAIN) continue;
            LOGE("accept() failed on WebRTC loopback server: %s", strerror(errno));
            break;
        }

        // Optimize TCP socket for high-throughput, low-latency streaming
        int flag = 1;
        setsockopt(client_sock, IPPROTO_TCP, TCP_NODELAY, &flag, sizeof(flag));
#ifdef SO_NOSIGPIPE
        setsockopt(client_sock, SOL_SOCKET, SO_NOSIGPIPE, &flag, sizeof(flag));
#endif
        int buf_size = 512 * 1024;
        setsockopt(client_sock, SOL_SOCKET, SO_RCVBUF, &buf_size, sizeof(buf_size));
        setsockopt(client_sock, SOL_SOCKET, SO_SNDBUF, &buf_size, sizeof(buf_size));

        pthread_mutex_lock(&bridge->mutex);
        // Find a free or closed stream slot
        ssize_t target_idx = -1;
        for (size_t i = 0; i < SC_WEBRTC_MAX_STREAMS; ++i) {
            if (bridge->streams[i].client_sock == -1 && !bridge->streams[i].open) {
                target_idx = (ssize_t) i;
                break;
            }
        }

        if (target_idx < 0) {
            LOGW("Max WebRTC streams reached (%d); rejecting incoming connection", SC_WEBRTC_MAX_STREAMS);
            close(client_sock);
            pthread_mutex_unlock(&bridge->mutex);
            continue;
        }

        size_t idx = (size_t) target_idx;
        struct sc_webrtc_stream *stream = &bridge->streams[idx];
        if (stream->pump_thread) {
            pthread_join(stream->pump_thread, NULL);
            stream->pump_thread = 0;
        }
        if (stream->dc >= 0) {
            rtcDeleteDataChannel(stream->dc);
            stream->dc = -1;
        }

        stream->client_sock = client_sock;
        stream->open = false;
        stream->closed = false;
        snprintf(stream->label, sizeof(stream->label), "stream_%zu", idx);

        // Create WebRTC DataChannel on established PeerConnection
        rtcDataChannelInit dc_init;
        memset(&dc_init, 0, sizeof(dc_init));
        dc_init.reliability.unordered = false;

        int dc = rtcCreateDataChannelEx(bridge->pc, stream->label, &dc_init);
        if (dc < 0) {
            LOGE("Failed to create DataChannel '%s'", stream->label);
            close(client_sock);
            stream->client_sock = -1;
            pthread_mutex_unlock(&bridge->mutex);
            continue;
        }

        stream->dc = dc;
        rtcSetUserPointer(dc, stream);
        rtcSetOpenCallback(dc, dc_open_cb);
        rtcSetClosedCallback(dc, dc_closed_cb);
        rtcSetMessageCallback(dc, dc_message_cb);

        pthread_create(&stream->pump_thread, NULL, webrtc_socket_pump_thread_fn, stream);
        LOGI("Accepted loopback stream #%zu -> DataChannel '%s' (id=%d)", idx, stream->label, dc);
        pthread_mutex_unlock(&bridge->mutex);
    }

    return NULL;
}

bool
sc_webrtc_bridge_start(struct sc_webrtc_bridge *bridge, uint16_t *out_port) {
    if (!bridge) {
        return false;
    }

    // 1. Bind local loopback TCP server to ephemeral port
    int server_sock = socket(AF_INET, SOCK_STREAM, 0);
    if (server_sock < 0) {
        LOGE("Failed to create loopback socket for WebRTC bridge: %s", strerror(errno));
        return false;
    }

    int opt = 1;
    setsockopt(server_sock, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    struct sockaddr_in bind_addr;
    memset(&bind_addr, 0, sizeof(bind_addr));
    bind_addr.sin_family = AF_INET;
    bind_addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bind_addr.sin_port = 0; // OS allocates free ephemeral port

    if (bind(server_sock, (struct sockaddr *)&bind_addr, sizeof(bind_addr)) < 0) {
        LOGE("Failed to bind WebRTC loopback socket: %s", strerror(errno));
        close(server_sock);
        return false;
    }

    if (listen(server_sock, 8) < 0) {
        LOGE("Failed to listen on WebRTC loopback socket: %s", strerror(errno));
        close(server_sock);
        return false;
    }

    socklen_t addr_len = sizeof(bind_addr);
    if (getsockname(server_sock, (struct sockaddr *)&bind_addr, &addr_len) < 0) {
        LOGE("getsockname failed: %s", strerror(errno));
        close(server_sock);
        return false;
    }

    bridge->server_sock = server_sock;
    bridge->local_port = ntohs(bind_addr.sin_port);
    *out_port = bridge->local_port;
    LOGI("WebRTC local loopback bridge listening on 127.0.0.1:%" PRIu16, bridge->local_port);

    // 2. Configure PeerConnection with STUN server
    rtcConfiguration rtc_cfg;
    memset(&rtc_cfg, 0, sizeof(rtc_cfg));
    const char *ice_servers[1] = { bridge->config.stun_server };
    rtc_cfg.iceServers = ice_servers;
    rtc_cfg.iceServersCount = 1;

    bridge->pc = rtcCreatePeerConnection(&rtc_cfg);
    if (bridge->pc < 0) {
        LOGE("rtcCreatePeerConnection failed (code %d)", bridge->pc);
        close(server_sock);
        bridge->server_sock = -1;
        return false;
    }

    // Set user pointer on peer connection for RTC callbacks
    rtcSetUserPointer(bridge->pc, bridge);
    rtcSetLocalDescriptionCallback(bridge->pc, rtc_description_cb);
    rtcSetLocalCandidateCallback(bridge->pc, rtc_candidate_cb);
    rtcSetStateChangeCallback(bridge->pc, rtc_state_cb);
    rtcSetGatheringStateChangeCallback(bridge->pc, rtc_gathering_cb);

    // 3. Create initial DataChannel to trigger SDP offer generation
    rtcDataChannelInit init_dc;
    memset(&init_dc, 0, sizeof(init_dc));
    init_dc.reliability.unordered = false;
    int probe_dc = rtcCreateDataChannelEx(bridge->pc, "probe", &init_dc);
    (void) probe_dc;

    // 4. Start local TCP server listener thread
    pthread_create(&bridge->listen_thread, NULL, webrtc_listen_thread_fn, bridge);

    // 5. Wait for ICE candidate gathering to finish (up to 2000 ms)
    pthread_mutex_lock(&bridge->mutex);
    sc_tick start = sc_tick_now();
    sc_tick gather_deadline = start + SC_TICK_FROM_MS(2000);
    while (!bridge->gathering_done && sc_tick_now() < gather_deadline && !bridge->stopped) {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_nsec += 100000000; // 100 ms
        if (ts.tv_nsec >= 1000000000) {
            ts.tv_sec += 1;
            ts.tv_nsec -= 1000000000;
        }
        pthread_cond_timedwait(&bridge->cond, &bridge->mutex, &ts);
    }

    // Fetch the complete local description with gathered candidates embedded (Vanilla ICE)
    char sdp_buf[8192];
    int sdp_len = rtcGetLocalDescription(bridge->pc, sdp_buf, sizeof(sdp_buf));
    if (sdp_len > 0) {
        free(bridge->local_sdp);
        bridge->local_sdp = strdup(sdp_buf);
        LOGI("Obtained complete local SDP with embedded candidates (%" PRIu64 " bytes)", (uint64_t)strlen(sdp_buf));
    }
    pthread_mutex_unlock(&bridge->mutex);

    if (!bridge->local_sdp) {
        LOGE("WebRTC engine failed to generate SDP offer");
        return false;
    }

    // 6. Dispatch signaling to remote companion
    if (!exchange_signaling_cloud(bridge)) {
        LOGW("WebRTC signaling exchange could not complete");
        return false;
    }

    // 7. Wait for PeerConnection to reach RTC_CONNECTED
    pthread_mutex_lock(&bridge->mutex);
    sc_tick connect_deadline = sc_tick_now() + SC_TICK_FROM_MS(bridge->config.timeout_ms);
    while (!bridge->connected && !bridge->failed && sc_tick_now() < connect_deadline && !bridge->stopped) {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_nsec += 100000000; // 100 ms
        if (ts.tv_nsec >= 1000000000) {
            ts.tv_sec += 1;
            ts.tv_nsec -= 1000000000;
        }
        pthread_cond_timedwait(&bridge->cond, &bridge->mutex, &ts);
    }
    bool is_connected = bridge->connected;
    pthread_mutex_unlock(&bridge->mutex);

    if (!is_connected) {
        LOGW("WebRTC PeerConnection failed to connect within timeout");
        return false;
    }

    LOGI("WebRTC bridge ready on 127.0.0.1:%" PRIu16 " (Tier 3 STUN active, connected to peer)", bridge->local_port);
    return true;
}

void
sc_webrtc_bridge_destroy(struct sc_webrtc_bridge *bridge) {
    if (!bridge) {
        return;
    }

    bridge->stopped = true;

    if (bridge->server_sock != -1) {
        shutdown(bridge->server_sock, SHUT_RDWR);
        close(bridge->server_sock);
        bridge->server_sock = -1;
    }

    pthread_mutex_lock(&bridge->mutex);
    pthread_cond_broadcast(&bridge->cond);
    for (size_t i = 0; i < SC_WEBRTC_MAX_STREAMS; ++i) {
        struct sc_webrtc_stream *s = &bridge->streams[i];
        s->closed = true;
        s->open = false;
        if (s->client_sock != -1) {
            shutdown(s->client_sock, SHUT_RDWR);
            close(s->client_sock);
            s->client_sock = -1;
        }
        if (s->dc != -1) {
            rtcDeleteDataChannel(s->dc);
            s->dc = -1;
        }
    }
    pthread_mutex_unlock(&bridge->mutex);

    if (bridge->listen_thread) {
        pthread_join(bridge->listen_thread, NULL);
    }

    for (size_t i = 0; i < SC_WEBRTC_MAX_STREAMS; ++i) {
        if (bridge->streams[i].pump_thread) {
            pthread_join(bridge->streams[i].pump_thread, NULL);
            bridge->streams[i].pump_thread = 0;
        }
    }

    if (bridge->pc >= 0) {
        rtcDeletePeerConnection(bridge->pc);
        bridge->pc = -1;
    }

    pthread_mutex_lock(&bridge->mutex);
    free(bridge->local_sdp);
    free(bridge->local_sdp_type);
    free(bridge->remote_sdp);
    free(bridge->remote_sdp_type);

    for (size_t i = 0; i < bridge->candidate_count; ++i) {
        free(bridge->candidates[i]);
        free(bridge->candidate_mids[i]);
    }
    pthread_mutex_unlock(&bridge->mutex);

    pthread_mutex_destroy(&bridge->mutex);
    pthread_cond_destroy(&bridge->cond);

    free((void *)bridge->config.stun_server);
    free((void *)bridge->config.cloud_backend);
    free((void *)bridge->config.user_id);
    free((void *)bridge->config.peer_device_id);
    free((void *)bridge->config.ble_key_path);
    free((void *)bridge->config.ble_counter_path);

    free(bridge);
    LOGI("WebRTC bridge destroyed cleanly");
}
