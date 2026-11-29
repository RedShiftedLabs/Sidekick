#import "ui_ipc_bridge.h"
#import "ui_internal.h"
#import <Foundation/Foundation.h>
#import <SDL3/SDL.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "android/keycodes.h"
#include "control_msg.h"
#include "controller.h"
#include "macos/auth/tls_auth_macos.h"
#include "util/log.h"
#pragma clang diagnostic pop

static dispatch_queue_t s_ipcQueue = nil;
static dispatch_source_t s_readSource = nil;
static int s_readFd = -1;
static int s_writeFd = -1;
static NSMutableData *s_lineBuf = nil;
static struct sc_controller *s_controller = NULL;
static struct sc_macos_host_callbacks s_hostCbs = {0};

static void
ipc_write_json_dict(NSDictionary *dict) {
    if (!s_ipcQueue || s_writeFd < 0 || !dict) {
        return;
    }
    NSError *err = nil;
    NSData *jsonData = [NSJSONSerialization dataWithJSONObject:dict options:0 error:&err];
    if (!jsonData || err) {
        return;
    }
    NSMutableData *frame = [jsonData mutableCopy];
    const uint8_t nl = '\n';
    [frame appendBytes:&nl length:1];

    dispatch_async(s_ipcQueue, ^{
        if (s_writeFd < 0) {
            return;
        }
        const uint8_t *bytes = frame.bytes;
        NSUInteger remaining = frame.length;
        NSUInteger offset = 0;
        while (remaining > 0) {
            ssize_t written = write(s_writeFd, bytes + offset, remaining);
            if (written < 0) {
                if (errno == EINTR) {
                    continue;
                }
                if (errno == EBADF && s_writeFd != STDOUT_FILENO) {
                    s_writeFd = STDOUT_FILENO;
                    continue;
                }
                break;
            }
            offset += (NSUInteger)written;
            remaining -= (NSUInteger)written;
        }
    });
}

static void
ipc_handle_command_dict(NSDictionary *obj) {
    NSString *cmd = [obj[@"cmd"] isKindOfClass:[NSString class]] ? obj[@"cmd"] : nil;
    if (cmd.length == 0) {
        return;
    }

    if ([cmd isEqualToString:@"power"]) {
        inject_single_keycode(s_controller, AKEYCODE_POWER);
    } else if ([cmd isEqualToString:@"unlock"]) {
        if (s_controller) {
            sc_tls_macos_unlock_device_async(s_controller);
        }
    } else if ([cmd isEqualToString:@"volume_up"]) {
        inject_single_keycode(s_controller, AKEYCODE_VOLUME_UP);
    } else if ([cmd isEqualToString:@"volume_down"]) {
        inject_single_keycode(s_controller, AKEYCODE_VOLUME_DOWN);
    } else if ([cmd isEqualToString:@"screenshot"]) {
        NSString *path = [obj[@"path"] isKindOfClass:[NSString class]] ? obj[@"path"] : nil;
        ui_macos_capture_screenshot(path ? path.UTF8String : NULL);
    } else if ([cmd isEqualToString:@"back"]) {
        inject_single_keycode(s_controller, AKEYCODE_BACK);
    } else if ([cmd isEqualToString:@"home"]) {
        inject_single_keycode(s_controller, AKEYCODE_HOME);
    } else if ([cmd isEqualToString:@"app_switch"]) {
        inject_single_keycode(s_controller, AKEYCODE_APP_SWITCH);
    } else if ([cmd isEqualToString:@"expand_notifications"]) {
        expand_notification_panel(s_controller);
    } else if ([cmd isEqualToString:@"toggle_pip"]) {
        id enabledObj = obj[@"enabled"];
        if ([enabledObj isKindOfClass:[NSNumber class]]) {
            ui_macos_set_pip([enabledObj boolValue]);
        } else {
            ui_macos_toggle_pip();
        }
    } else if ([cmd isEqualToString:@"set_muted"] || [cmd isEqualToString:@"mute"]) {
        if (s_hostCbs.set_audio_muted) {
            BOOL muted = YES;
            if ([obj[@"muted"] isKindOfClass:[NSNumber class]]) {
                muted = [obj[@"muted"] boolValue];
            } else if (s_hostCbs.is_audio_muted) {
                muted = !s_hostCbs.is_audio_muted(s_hostCbs.userdata);
            }
            s_hostCbs.set_audio_muted(muted, s_hostCbs.userdata);
        }
    } else if ([cmd isEqualToString:@"toggle_record"]) {
        if (s_hostCbs.toggle_recording) {
            char buf[512] = {0};
            s_hostCbs.toggle_recording(buf, sizeof(buf), s_hostCbs.userdata);
        }
    } else if ([cmd isEqualToString:@"open_launcher"]) {
        ui_macos_open_app_launcher();
    } else if ([cmd isEqualToString:@"open_files"]) {
        ui_macos_open_phone_files();
    } else if ([cmd isEqualToString:@"toggle_display_power"]) {
        ui_macos_toggle_display_power();
    } else if ([cmd isEqualToString:@"toggle_telemetry"]) {
        ui_macos_toggle_telemetry();
    } else if ([cmd isEqualToString:@"rotate"]) {
        if (s_controller) {
            struct sc_control_msg msg = {
                .type = SC_CONTROL_MSG_TYPE_ROTATE_DEVICE,
            };
            sc_controller_push_msg(s_controller, &msg);
        }
    } else if ([cmd isEqualToString:@"start_app"]) {
        NSString *app = [obj[@"app"] isKindOfClass:[NSString class]] ? obj[@"app"] : nil;
        if (app.length > 0 && s_controller) {
            char *dup = strdup(app.UTF8String);
            if (dup) {
                struct sc_control_msg msg = {
                    .type = SC_CONTROL_MSG_TYPE_START_APP,
                    .start_app = { .name = dup },
                };
                if (!sc_controller_push_msg(s_controller, &msg)) {
                    free(dup);
                }
            }
        }
    } else if ([cmd isEqualToString:@"handover"]) {
        NSString *tierStr = [obj[@"tier"] isKindOfClass:[NSString class]] ? obj[@"tier"] : nil;
        if (s_hostCbs.request_handover && tierStr.length > 0) {
            int tier = [tierStr isEqualToString:@"usb"] ? 1 : 2;
            s_hostCbs.request_handover(tier, s_hostCbs.userdata);
        }
    } else if ([cmd isEqualToString:@"quit"]) {
        SDL_Event quit_event;
        memset(&quit_event, 0, sizeof(quit_event));
        quit_event.type = SDL_EVENT_QUIT;
        SDL_PushEvent(&quit_event);
    }
}

static void
ipc_consume_line_data(NSData *lineData) {
    if (!lineData || lineData.length == 0) {
        return;
    }
    NSError *err = nil;
    id json = [NSJSONSerialization JSONObjectWithData:lineData options:0 error:&err];
    if (err || ![json isKindOfClass:[NSDictionary class]]) {
        return;
    }
    NSDictionary *dict = (NSDictionary *)json;
    dispatch_async(dispatch_get_main_queue(), ^{
        @autoreleasepool {
            ipc_handle_command_dict(dict);
        }
    });
}

void
ui_ipc_bridge_start(int ipc_fd,
                    struct sc_controller *controller,
                    const struct sc_macos_host_callbacks *cbs) {
    int resolved_fd = ipc_fd;
    if (resolved_fd < 0) {
        const char *env = getenv("SIDEKICK_IPC_FD");
        if (env && env[0] != '\0') {
            resolved_fd = atoi(env);
        }
    }
    if (resolved_fd < 0) {
        return;
    }

    s_controller = controller;
    if (cbs) {
        s_hostCbs = *cbs;
    } else {
        memset(&s_hostCbs, 0, sizeof(s_hostCbs));
    }

    if (!s_ipcQueue) {
        s_ipcQueue = dispatch_queue_create("com.sidekick.mac.ipc", DISPATCH_QUEUE_SERIAL);
    }

    dispatch_async(s_ipcQueue, ^{
        if (s_readSource) {
            dispatch_source_cancel(s_readSource);
            s_readSource = nil;
        }
        s_readFd = resolved_fd;
        s_writeFd = (resolved_fd == STDIN_FILENO) ? STDOUT_FILENO : resolved_fd;
        s_lineBuf = [NSMutableData data];

        int flags = fcntl(s_readFd, F_GETFL, 0);
        if (flags >= 0) {
            fcntl(s_readFd, F_SETFL, flags | O_NONBLOCK);
        }

        s_readSource = dispatch_source_create(DISPATCH_SOURCE_TYPE_READ, (uintptr_t)s_readFd, 0, s_ipcQueue);
        if (!s_readSource) {
            return;
        }
        dispatch_source_set_event_handler(s_readSource, ^{
            uint8_t buf[4096];
            for (;;) {
                ssize_t n = read(s_readFd, buf, sizeof(buf));
                if (n > 0) {
                    [s_lineBuf appendBytes:buf length:(NSUInteger)n];
                    while (YES) {
                        const uint8_t *bytes = s_lineBuf.bytes;
                        NSUInteger len = s_lineBuf.length;
                        const uint8_t *nl = memchr(bytes, '\n', len);
                        if (!nl) {
                            break;
                        }
                        NSUInteger lineLen = (NSUInteger)(nl - bytes);
                        if (lineLen > 0) {
                            NSUInteger trimmedLen = (bytes[lineLen - 1] == '\r') ? (lineLen - 1) : lineLen;
                            NSData *lineData = [NSData dataWithBytes:bytes length:trimmedLen];
                            ipc_consume_line_data(lineData);
                        }
                        [s_lineBuf replaceBytesInRange:NSMakeRange(0, lineLen + 1) withBytes:NULL length:0];
                    }
                } else if (n == 0) {
                    if (s_readSource) {
                        dispatch_source_cancel(s_readSource);
                        s_readSource = nil;
                    }
                    break;
                } else {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) {
                        break;
                    }
                    if (errno == EINTR) {
                        continue;
                    }
                    if (s_readSource) {
                        dispatch_source_cancel(s_readSource);
                        s_readSource = nil;
                    }
                    break;
                }
            }
        });
        dispatch_resume(s_readSource);
        LOGI("Started NDJSON IPC bridge on fd=%d", s_readFd);
    });
}

void
ui_ipc_bridge_stop(void) {
    if (!s_ipcQueue) {
        return;
    }
    dispatch_sync(s_ipcQueue, ^{
        if (s_readSource) {
            dispatch_source_cancel(s_readSource);
            s_readSource = nil;
        }
        s_readFd = -1;
        s_writeFd = -1;
        s_lineBuf = nil;
        s_controller = NULL;
    });
}

void
ui_ipc_bridge_send_tier(enum handover_tier tier,
                        const char *label,
                        const char *host,
                        uint16_t port) {
    NSString *tierStr = @"none";
    if (tier == HANDOVER_TIER_1_USB) {
        tierStr = @"usb";
    } else if (tier == HANDOVER_TIER_2_HOTSPOT) {
        tierStr = @"hotspot";
    }
    NSMutableDictionary *dict = [@{
        @"type": @"tier",
        @"tier": tierStr,
    } mutableCopy];
    if (label) {
        dict[@"label"] = [NSString stringWithUTF8String:label] ?: @"";
    }
    if (host) {
        dict[@"host"] = [NSString stringWithUTF8String:host] ?: @"";
    }
    if (port > 0) {
        dict[@"port"] = @(port);
    }
    ipc_write_json_dict(dict);
}

void
ui_ipc_bridge_send_stats(double fps,
                         double bitrate_kbps,
                         double rtt_ms,
                         int width,
                         int height,
                         int dropped_frames) {
    NSDictionary *dict = @{
        @"type": @"stats",
        @"fps": @(fps),
        @"bitrate_kbps": @(bitrate_kbps),
        @"rtt_ms": @(rtt_ms),
        @"width": @(width),
        @"height": @(height),
        @"dropped_frames": @(dropped_frames),
    };
    ipc_write_json_dict(dict);
}

void
ui_ipc_bridge_send_state(const char *state, const char *detail) {
    NSMutableDictionary *dict = [@{
        @"type": @"state",
        @"state": state ? ([NSString stringWithUTF8String:state] ?: @"unknown") : @"unknown",
    } mutableCopy];
    if (detail) {
        dict[@"detail"] = [NSString stringWithUTF8String:detail] ?: @"";
    }
    ipc_write_json_dict(dict);
}
