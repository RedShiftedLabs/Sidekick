#import "ui_haptics.h"
#import <AppKit/AppKit.h>
#include <dlfcn.h>
#include <stdatomic.h>
#include <time.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "util/log.h"
#pragma clang diagnostic pop

typedef CFArrayRef (*MTDeviceCreateListFn)(void);
typedef void *(*MTDeviceCreateDefaultFn)(void);
typedef bool (*MTDeviceSupportsActuationFn)(void *);
typedef int32_t (*MTDeviceGetDeviceIDFn)(void *, uint64_t *);
typedef CFTypeRef (*MTActuatorCreateFromDeviceIDFn)(uint64_t);
typedef int32_t (*MTActuatorOpenFn)(CFTypeRef);
typedef int32_t (*MTActuatorCloseFn)(CFTypeRef);
typedef int32_t (*MTActuatorActuateFn)(CFTypeRef, int32_t, uint32_t, float, float);

struct sc_mt_actuator_api {
    bool loaded;
    MTDeviceCreateListFn createList;
    MTDeviceCreateDefaultFn createDefault;
    MTDeviceSupportsActuationFn supportsActuation;
    MTDeviceGetDeviceIDFn getDeviceID;
    MTActuatorCreateFromDeviceIDFn createFromDeviceID;
    MTActuatorOpenFn open;
    MTActuatorCloseFn close;
    MTActuatorActuateFn actuate;
};

static struct sc_mt_actuator_api s_mtApi;
static CFMutableArrayRef s_mtActuators = NULL;
static bool s_mtActuatorsOpen = false;
static uint64_t s_lastMtRefreshNs = 0;
static dispatch_queue_t s_hapticQueue = nil;
static dispatch_source_t s_vibrateTimer = nil;
static NSUInteger s_vibrateTicks = 0;
static atomic_uint_fast64_t s_vibratePulseCount = 0;

// Short UI taps/gestures on Pixel stay active ~65-88ms due to HAL latency;
// wait 110ms before starting continuous 100Hz streaming so brief tasks emit
// a single crisp Mac-style pulse while sustained waves stream seamlessly.
static const uint64_t kDeviceVibrateSustainDelayNs = 110ULL * NSEC_PER_MSEC;
static const uint64_t kDeviceVibrateStreamIntervalNs = 6500ULL * NSEC_PER_USEC;
static const uint64_t kDeviceVibrateStreamLeewayNs = 250ULL * NSEC_PER_USEC;
static const NSUInteger kDeviceVibrateMaxTicks = 4600; // ~30s safety cap
static const int32_t kMtActuationTapId = 3;            // Crisp 7ms Mac Light Gaussian pulse
static const float kMtTapAmpScale = 0.85f;
static const float kMtTapDurScale = 1.0f;
static const int32_t kMtActuationSineId = 15;          // Smooth 8ms 100Hz sine segment
static const float kMtContinuousAmpScale = 0.90f;
static const float kMtContinuousDurScale = 1.33f;

static void
ensure_mt_actuator_api(void) {
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(
            DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0);
        s_hapticQueue = dispatch_queue_create("com.sidekick.mac.haptic", attr);
        void *mt = dlopen("/System/Library/PrivateFrameworks/"
                          "MultitouchSupport.framework/MultitouchSupport",
                          RTLD_LAZY);
        if (!mt) {
            LOGW("MultitouchSupport.framework unavailable; falling back to "
                 "NSHapticFeedbackManager");
            return;
        }
        s_mtApi.createList = (MTDeviceCreateListFn)dlsym(mt, "MTDeviceCreateList");
        s_mtApi.createDefault =
            (MTDeviceCreateDefaultFn)dlsym(mt, "MTDeviceCreateDefault");
        s_mtApi.supportsActuation =
            (MTDeviceSupportsActuationFn)dlsym(mt, "MTDeviceSupportsActuation");
        s_mtApi.getDeviceID =
            (MTDeviceGetDeviceIDFn)dlsym(mt, "MTDeviceGetDeviceID");
        s_mtApi.createFromDeviceID = (MTActuatorCreateFromDeviceIDFn)dlsym(
            mt, "MTActuatorCreateFromDeviceID");
        s_mtApi.open = (MTActuatorOpenFn)dlsym(mt, "MTActuatorOpen");
        s_mtApi.close = (MTActuatorCloseFn)dlsym(mt, "MTActuatorClose");
        s_mtApi.actuate = (MTActuatorActuateFn)dlsym(mt, "MTActuatorActuate");
        s_mtApi.loaded = s_mtApi.supportsActuation && s_mtApi.getDeviceID &&
                         s_mtApi.createFromDeviceID && s_mtApi.open &&
                         s_mtApi.close && s_mtApi.actuate &&
                         (s_mtApi.createList || s_mtApi.createDefault);
        if (!s_mtApi.loaded) {
            LOGW("MultitouchSupport actuator symbols missing; falling back to "
                 "NSHapticFeedbackManager");
        }
    });
}

static void
refresh_mt_actuators_on_queue(void) {
    if (!s_mtApi.loaded) {
        return;
    }
    if (s_mtActuators) {
        CFRelease(s_mtActuators);
        s_mtActuators = NULL;
    }
    s_mtActuators = CFArrayCreateMutable(kCFAllocatorDefault, 0,
                                         &kCFTypeArrayCallBacks);
    if (!s_mtActuators) {
        return;
    }

    CFArrayRef list = s_mtApi.createList ? s_mtApi.createList() : NULL;
    if (list) {
        CFIndex count = CFArrayGetCount(list);
        for (CFIndex i = 0; i < count; ++i) {
            void *dev = (void *)CFArrayGetValueAtIndex(list, i);
            if (!dev || !s_mtApi.supportsActuation(dev)) {
                continue;
            }
            uint64_t devId = 0;
            if (s_mtApi.getDeviceID(dev, &devId) == 0 && devId != 0) {
                CFTypeRef act = s_mtApi.createFromDeviceID(devId);
                if (act) {
                    CFArrayAppendValue(s_mtActuators, act);
                    CFRelease(act);
                }
            }
        }
        CFRelease(list);
    } else if (s_mtApi.createDefault) {
        void *dev = s_mtApi.createDefault();
        if (dev) {
            if (s_mtApi.supportsActuation(dev)) {
                uint64_t devId = 0;
                if (s_mtApi.getDeviceID(dev, &devId) == 0 && devId != 0) {
                    CFTypeRef act = s_mtApi.createFromDeviceID(devId);
                    if (act) {
                        CFArrayAppendValue(s_mtActuators, act);
                        CFRelease(act);
                    }
                }
            }
            CFRelease((CFTypeRef)dev);
        }
    }

    static bool loggedOnce = false;
    if (!loggedOnce) {
        loggedOnce = true;
        CFIndex n = CFArrayGetCount(s_mtActuators);
        if (n > 0) {
            LOGI("Initialized direct Force Touch trackpad actuator (%ld device(s))",
                 (long)n);
        } else {
            LOGI("No Force Touch MTActuator found; using NSHapticFeedbackManager "
                 "fallback");
        }
    }
}

static void
close_mt_actuators_on_queue(void) {
    if (!s_mtApi.loaded || !s_mtActuators || !s_mtActuatorsOpen) {
        s_mtActuatorsOpen = false;
        return;
    }
    CFIndex count = CFArrayGetCount(s_mtActuators);
    for (CFIndex i = 0; i < count; ++i) {
        CFTypeRef act = CFArrayGetValueAtIndex(s_mtActuators, i);
        if (act) {
            s_mtApi.close(act);
        }
    }
    s_mtActuatorsOpen = false;
}

static bool
open_mt_actuators_on_queue(void) {
    if (!s_mtApi.loaded) {
        return false;
    }
    if (!s_mtActuators) {
        refresh_mt_actuators_on_queue();
    }
    if (!s_mtActuators) {
        return false;
    }
    if (s_mtActuatorsOpen) {
        return CFArrayGetCount(s_mtActuators) > 0;
    }
    bool anyOpen = false;
    CFIndex count = CFArrayGetCount(s_mtActuators);
    for (CFIndex i = 0; i < count; ++i) {
        CFTypeRef act = CFArrayGetValueAtIndex(s_mtActuators, i);
        if (act && s_mtApi.open(act) == 0) {
            anyOpen = true;
        }
    }
    s_mtActuatorsOpen = anyOpen;
    return anyOpen;
}

static bool
actuate_open_mt_array_once(CFArrayRef actuators, int32_t actId,
                           float ampScale, float durScale) {
    bool anySuccess = false;
    CFIndex count = actuators ? CFArrayGetCount(actuators) : 0;
    for (CFIndex i = 0; i < count; ++i) {
        CFTypeRef act = CFArrayGetValueAtIndex(actuators, i);
        if (act && s_mtApi.actuate(act, actId, 0, ampScale, durScale) == 0) {
            anySuccess = true;
        }
    }
    return anySuccess;
}

static bool
actuate_mt_waveform_on_queue(int32_t actId, float ampScale, float durScale) {
    if (!open_mt_actuators_on_queue()) {
        return false;
    }
    if (actuate_open_mt_array_once(s_mtActuators, actId, ampScale, durScale)) {
        return true;
    }
    uint64_t nowNs = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    if (nowNs - s_lastMtRefreshNs < 1000ULL * NSEC_PER_MSEC) {
        return false;
    }
    s_lastMtRefreshNs = nowNs;
    close_mt_actuators_on_queue();
    refresh_mt_actuators_on_queue();
    if (!open_mt_actuators_on_queue()) {
        return false;
    }
    return actuate_open_mt_array_once(s_mtActuators, actId, ampScale, durScale);
}

static void
perform_fallback_haptic_on_main(bool isTap) {
    NSHapticFeedbackPattern pattern = isTap ? NSHapticFeedbackPatternAlignment
                                            : NSHapticFeedbackPatternGeneric;
    [[NSHapticFeedbackManager defaultPerformer]
        performFeedbackPattern:pattern
               performanceTime:NSHapticFeedbackPerformanceTimeNow];
}

static void
emit_tap_pulse_on_queue(void) {
    if (!actuate_mt_waveform_on_queue(kMtActuationTapId, kMtTapAmpScale,
                                      kMtTapDurScale)) {
        dispatch_async(dispatch_get_main_queue(), ^{
            perform_fallback_haptic_on_main(true);
        });
    }
    atomic_fetch_add(&s_vibratePulseCount, 1);
}

static void
emit_stream_segment_on_queue(NSUInteger tick) {
    if (!actuate_mt_waveform_on_queue(kMtActuationSineId, kMtContinuousAmpScale,
                                      kMtContinuousDurScale)) {
        if ((tick % 6) == 0) {
            dispatch_async(dispatch_get_main_queue(), ^{
                perform_fallback_haptic_on_main(false);
            });
        }
    }
    atomic_fetch_add(&s_vibratePulseCount, 1);
}

static void
stop_device_vibrate_on_queue(void) {
    if (s_vibrateTimer) {
        dispatch_source_cancel(s_vibrateTimer);
        s_vibrateTimer = nil;
    }
    s_vibrateTicks = 0;
    close_mt_actuators_on_queue();
}

static void
apply_device_vibrate_on_queue(bool active) {
    if (!active) {
        stop_device_vibrate_on_queue();
        return;
    }
    if (s_vibrateTimer) {
        // Already active; extend sustain without cutting off ongoing wave.
        s_vibrateTicks = 0;
        return;
    }

    s_vibrateTicks = 0;

    emit_tap_pulse_on_queue();

    dispatch_source_t timer =
        dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, s_hapticQueue);
    if (timer) {
        dispatch_source_set_timer(
            timer,
            dispatch_time(DISPATCH_TIME_NOW, (int64_t)kDeviceVibrateSustainDelayNs),
            kDeviceVibrateStreamIntervalNs, kDeviceVibrateStreamLeewayNs);
        dispatch_source_set_event_handler(timer, ^{
            if (s_vibrateTimer != timer) {
                return;
            }
            s_vibrateTicks++;
            if (s_vibrateTicks > kDeviceVibrateMaxTicks) {
                stop_device_vibrate_on_queue();
                return;
            }
            emit_stream_segment_on_queue(s_vibrateTicks);
        });
        s_vibrateTimer = timer;
        dispatch_resume(timer);
    }
}

void
ui_haptics_on_device_vibrate(bool active) {
    ensure_mt_actuator_api();
    if (!s_hapticQueue) {
        return;
    }
    dispatch_async(s_hapticQueue, ^{
        apply_device_vibrate_on_queue(active);
    });
}

bool
ui_haptics_is_device_vibrating(void) {
    ensure_mt_actuator_api();
    if (!s_hapticQueue) {
        return false;
    }
    __block bool active = false;
    dispatch_sync(s_hapticQueue, ^{
        active = (s_vibrateTimer != nil);
    });
    return active;
}

uint64_t
ui_haptics_device_vibrate_pulse_count(void) {
    return (uint64_t)atomic_load(&s_vibratePulseCount);
}

void
ui_haptics_flush_device_vibrate_for_test(void) {
    ensure_mt_actuator_api();
    if (s_hapticQueue) {
        dispatch_sync(s_hapticQueue, ^{
        });
    }
}

void
ui_haptics_play_tap(void) {
    ensure_mt_actuator_api();
    if (!s_hapticQueue) {
        dispatch_async(dispatch_get_main_queue(), ^{
            perform_fallback_haptic_on_main(true);
        });
        return;
    }
    dispatch_async(s_hapticQueue, ^{
        if (!actuate_mt_waveform_on_queue(kMtActuationTapId, kMtTapAmpScale,
                                          kMtTapDurScale)) {
            dispatch_async(dispatch_get_main_queue(), ^{
                perform_fallback_haptic_on_main(true);
            });
        }
        if (!s_vibrateTimer) {
            close_mt_actuators_on_queue();
        }
    });
}
