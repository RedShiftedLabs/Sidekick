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
