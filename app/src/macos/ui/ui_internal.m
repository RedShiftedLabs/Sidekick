#import "ui_internal.h"

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "controller.h"
#include "control_msg.h"
#pragma clang diagnostic pop

#include "util/log.h"

NSString *
get_default_device_name(void) {
    @autoreleasepool {
        NSString *path = [NSHomeDirectory() stringByAppendingPathComponent:@".config/scrcpy-tls/model"];
        NSError *error = nil;
        NSString *content = [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:&error];
        if (content) {
            NSString *trimmed = [content stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
            if (trimmed.length > 0) {
                return trimmed;
            }
        }
        return @"Pixel 6a";
    }
}

void
inject_single_keycode(struct sc_controller *controller, int keycode) {
    if (!controller) {
        return;
    }

    struct sc_control_msg msg_down = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_KEYCODE,
        .inject_keycode = {
            .action = AKEY_EVENT_ACTION_DOWN,
            .keycode = (enum android_keycode)keycode,
            .metastate = 0,
            .repeat = 0,
        },
    };
    sc_controller_push_msg(controller, &msg_down);

    struct sc_control_msg msg_up = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_KEYCODE,
        .inject_keycode = {
            .action = AKEY_EVENT_ACTION_UP,
            .keycode = (enum android_keycode)keycode,
            .metastate = 0,
            .repeat = 0,
        },
    };
    sc_controller_push_msg(controller, &msg_up);
}

void
set_display_power(struct sc_controller *controller, bool on) {
    if (!controller) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER,
        .set_display_power = {
            .on = on,
        },
    };
    sc_controller_push_msg(controller, &msg);
}

void
expand_notification_panel(struct sc_controller *controller) {
    if (!controller) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_EXPAND_NOTIFICATION_PANEL,
    };
    sc_controller_push_msg(controller, &msg);
}

void
cancel_touch(struct sc_controller *controller) {
    if (!controller) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT,
        .inject_touch_event = {
            .action = AMOTION_EVENT_ACTION_CANCEL,
            .action_button = 0,
            .buttons = 0,
            .pointer_id = SC_POINTER_ID_MOUSE,
            .position = {
                .point = { .x = 0, .y = 0 },
                .screen_size = { .width = 1, .height = 1 },
            },
            .pressure = 0.0f,
        },
    };
    sc_controller_push_msg(controller, &msg);
}

void
switch_to_last_app(struct sc_controller *controller) {
    if (!controller) {
        return;
    }
    inject_single_keycode(controller, AKEYCODE_APP_SWITCH);
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(110 * NSEC_PER_MSEC)),
                   dispatch_get_main_queue(), ^{
        inject_single_keycode(controller, AKEYCODE_APP_SWITCH);
    });
}

void
open_app_search(struct sc_controller *controller) {
    if (!controller) {
        return;
    }
    // 284 = AKEYCODE_ALL_APPS (Android 9+)
    inject_single_keycode(controller, 284);
}

