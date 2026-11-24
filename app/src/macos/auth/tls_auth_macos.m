#import "tls_auth_macos.h"

#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#import <LocalAuthentication/LocalAuthentication.h>
#import <Security/Security.h>

#include <string.h>
#include <openssl/crypto.h>

#include "android/keycodes.h"
#include "control_msg.h"
#include "controller.h"
#include "util/log.h"

static NSTimeInterval s_last_auth_time = 0;

static bool
lookup_keychain_password(const char *service, const char *account,
                         char *out_buf, size_t out_cap, bool *found) {
    *found = false;
    if (!service || !account || !out_buf || out_cap == 0) {
        return true;
    }

    CFStringRef cfService = CFStringCreateWithCString(
        kCFAllocatorDefault, service, kCFStringEncodingUTF8);
    CFStringRef cfAccount = CFStringCreateWithCString(
        kCFAllocatorDefault, account, kCFStringEncodingUTF8);
    if (!cfService || !cfAccount) {
        if (cfService) {
            CFRelease(cfService);
        }
        if (cfAccount) {
            CFRelease(cfAccount);
        }
        return false;
    }

    const void *keys[] = {
        kSecClass,
        kSecAttrService,
        kSecAttrAccount,
        kSecReturnData,
        kSecMatchLimit,
    };
    const void *values[] = {
        kSecClassGenericPassword,
        cfService,
        cfAccount,
        kCFBooleanTrue,
        kSecMatchLimitOne,
    };

    CFDictionaryRef query = CFDictionaryCreate(
        kCFAllocatorDefault, keys, values, 5,
        &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CFRelease(cfService);
    CFRelease(cfAccount);
    if (!query) {
        return false;
    }

    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching(query, &result);
    CFRelease(query);

    if (status == errSecItemNotFound) {
        return true;
    }
    if (status != errSecSuccess || !result) {
        LOGE("Keychain lookup failed (OSStatus=%d)", (int) status);
        return false;
    }

    CFDataRef data = (CFDataRef) result;
    CFIndex len = CFDataGetLength(data);
    if (len < 0 || (size_t) len >= out_cap) {
        CFRelease(data);
        LOGE("Keychain item exceeds buffer size");
        return false;
    }

    memcpy(out_buf, CFDataGetBytePtr(data), (size_t) len);
    out_buf[len] = '\0';
    CFRelease(data);
    *found = true;
    return true;
}

bool
sc_tls_macos_authenticate_session(const char *reason,
                                  const char *keychain_service,
                                  const char *keychain_account,
                                  char *out_passphrase,
                                  size_t out_cap,
                                  bool *has_passphrase) {
    if (has_passphrase) {
        *has_passphrase = false;
    }
    if (out_passphrase && out_cap > 0) {
        out_passphrase[0] = '\0';
    }

    @autoreleasepool {
        LAContext *ctx = [[LAContext alloc] init];
        NSError *canEvalError = nil;

        LAPolicy policy = LAPolicyDeviceOwnerAuthenticationWithBiometrics;
        if (![ctx canEvaluatePolicy:policy error:&canEvalError]) {
            // Fall back to Touch ID or Mac password (e.g. clamshell / external keyboard)
            canEvalError = nil;
            policy = LAPolicyDeviceOwnerAuthentication;
            if (![ctx canEvaluatePolicy:policy error:&canEvalError]) {
                LOGE("macOS LocalAuthentication unavailable: %s",
                     canEvalError ? canEvalError.localizedDescription.UTF8String
                                  : "unknown error");
                return false;
            }
        }

        const char *reason_cstr = reason
            ? reason
            : "authenticate your scrcpy mTLS mirroring session";
        NSString *nsReason = CFBridgingRelease(CFStringCreateWithCString(
            kCFAllocatorDefault, reason_cstr, kCFStringEncodingUTF8));

        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        __block BOOL authOk = NO;
        __block NSString *authErrStr = nil;

        if (getenv("SCRCPY_SKIP_TOUCH_ID")) {
            authOk = YES;
        } else {
            [ctx evaluatePolicy:policy
                localizedReason:nsReason
                          reply:^(BOOL success, NSError *error) {
                authOk = success;
                if (!success && error) {
                    authErrStr = error.localizedDescription;
                }
                dispatch_semaphore_signal(sem);
            }];

            dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
        }
        [ctx invalidate];

        if (!authOk) {
            LOGE("Touch ID authentication failed: %s",
                 authErrStr ? authErrStr.UTF8String : "cancelled");
            return false;
        }

        s_last_auth_time = [NSDate timeIntervalSinceReferenceDate];

        bool found = false;
        if (!lookup_keychain_password(keychain_service, keychain_account,
                                      out_passphrase, out_cap, &found)) {
            return false;
        }
        if (has_passphrase) {
            *has_passphrase = found;
        }
        return true;
    }
}

static bool
read_pin_file(char *out_buf, size_t out_cap, bool *found) {
    *found = false;
    if (!out_buf || out_cap == 0) {
        return false;
    }
    NSString *pinPath = [NSHomeDirectory() stringByAppendingPathComponent:@".config/scrcpy-tls/pin"];
    if (![[NSFileManager defaultManager] fileExistsAtPath:pinPath]) {
        return true;
    }

    NSError *err = nil;
    NSString *content = [NSString stringWithContentsOfFile:pinPath encoding:NSUTF8StringEncoding error:&err];
    if (!content || err) {
        LOGE("Failed to read PIN file: %s", err ? err.localizedDescription.UTF8String : "unknown error");
        return false;
    }

    NSString *trimmed = [content stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (trimmed.length == 0 || trimmed.length >= out_cap) {
        return false;
    }

    strncpy(out_buf, trimmed.UTF8String, out_cap - 1);
    out_buf[out_cap - 1] = '\0';
    *found = true;
    return true;
}

bool
sc_tls_macos_lookup_device_pin(char *out_pin, size_t out_cap, bool *has_pin) {
    if (has_pin) {
        *has_pin = false;
    }
    if (out_pin && out_cap > 0) {
        out_pin[0] = '\0';
    }

    bool found = false;
    if (!read_pin_file(out_pin, out_cap, &found)) {
        return false;
    }
    if (!found) {
        return true;
    }

    NSTimeInterval now = [NSDate timeIntervalSinceReferenceDate];
    if (s_last_auth_time > 0 && (now - s_last_auth_time) < 10.0) {
        // Authenticated via Touch ID within the last 10 seconds (e.g. at session start)
        if (has_pin) {
            *has_pin = true;
        }
        return true;
    }

    // Prompt Touch ID before releasing the device PIN
    @autoreleasepool {
        LAContext *ctx = [[LAContext alloc] init];
        NSError *canEvalError = nil;

        LAPolicy policy = LAPolicyDeviceOwnerAuthenticationWithBiometrics;
        if (![ctx canEvaluatePolicy:policy error:&canEvalError]) {
            policy = LAPolicyDeviceOwnerAuthentication;
            if (![ctx canEvaluatePolicy:policy error:&canEvalError]) {
                LOGE("macOS LocalAuthentication unavailable: %s",
                     canEvalError ? canEvalError.localizedDescription.UTF8String
                                  : "unknown error");
                OPENSSL_cleanse(out_pin, out_cap);
                return false;
            }
        }

        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        __block BOOL authOk = NO;
        __block NSString *authErrStr = nil;

        [ctx evaluatePolicy:policy
            localizedReason:@"unlock your phone with Apple Touch ID"
                      reply:^(BOOL success, NSError *error) {
            authOk = success;
            if (!success && error) {
                authErrStr = error.localizedDescription;
            }
            dispatch_semaphore_signal(sem);
        }];

        dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
        [ctx invalidate];

        if (!authOk) {
            LOGW("Touch ID phone unlock cancelled: %s",
                 authErrStr ? authErrStr.UTF8String : "user cancelled");
            OPENSSL_cleanse(out_pin, out_cap);
            return false;
        }

        if (has_pin) {
            *has_pin = true;
        }
        return true;
    }
}

static _Atomic bool s_unlock_in_progress = false;

void
sc_tls_macos_unlock_device_async(struct sc_controller *controller) {
    if (!controller) {
        LOGW("Cannot unlock device: controller not available");
        return;
    }

    bool expected = false;
    if (!atomic_compare_exchange_strong(&s_unlock_in_progress, &expected, true)) {
        LOGD("Touch ID unlock already in progress, ignoring duplicate trigger");
        return;
    }

    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0), ^{
        char pin[64];
        bool has_pin = false;
        bool ok = sc_tls_macos_lookup_device_pin(pin, sizeof(pin), &has_pin);
        if (!ok) {
            atomic_store(&s_unlock_in_progress, false);
            return;
        }
        if (!has_pin || strlen(pin) == 0) {
            LOGW("No device PIN configured in ~/.config/scrcpy-tls/pin.");
            LOGW("To set your PIN, run in terminal: ./scripts/scrcpy-tls-pair.sh set-pin");
            atomic_store(&s_unlock_in_progress, false);
            return;
        }

        LOGI("Touch ID verified. Injecting unlock sequence to phone...");

        bool keep_display_off = !atomic_load(&controller->display_power_on);

        void (^inject_key)(enum android_keycode, NSTimeInterval) =
            ^(enum android_keycode kc, NSTimeInterval delay_after) {
                struct sc_control_msg msg;
                memset(&msg, 0, sizeof(msg));
                msg.type = SC_CONTROL_MSG_TYPE_INJECT_KEYCODE;
                msg.inject_keycode.keycode = kc;
                msg.inject_keycode.metastate = 0;
                msg.inject_keycode.repeat = 0;

                msg.inject_keycode.action = AKEY_EVENT_ACTION_DOWN;
                sc_controller_push_msg(controller, &msg);
                [NSThread sleepForTimeInterval:0.02];

                msg.inject_keycode.action = AKEY_EVENT_ACTION_UP;
                sc_controller_push_msg(controller, &msg);

                if (delay_after > 0) {
                    [NSThread sleepForTimeInterval:delay_after];
                }
            };

        // 1. Wakeup display
        inject_key(AKEYCODE_WAKEUP, 0.10);

        // 2. Dismiss Keyguard via IWindowManager (bypasses swipe curtain if unauthenticated)
        struct sc_control_msg msg_dismiss;
        memset(&msg_dismiss, 0, sizeof(msg_dismiss));
        msg_dismiss.type = SC_CONTROL_MSG_TYPE_DISMISS_KEYGUARD;
        sc_controller_push_msg(controller, &msg_dismiss);
        [NSThread sleepForTimeInterval:0.15];

        // 3. Enter key summons the Primary PIN Bouncer (Android "Confirm key" trigger)
        // This dismisses the lockscreen media card/alternate bouncer and focuses the PIN pad.
        // Wait 0.45s for Android's SceneFramework transition animation to finish and focus.
        inject_key(AKEYCODE_ENTER, 0.45);

        // 4. Inject each PIN digit
        size_t len = strlen(pin);
        for (size_t i = 0; i < len; ++i) {
            char c = pin[i];
            enum android_keycode kc = AKEYCODE_UNKNOWN;
            if (c >= '0' && c <= '9') {
                kc = (enum android_keycode)(AKEYCODE_0 + (c - '0'));
            } else if (c >= 'a' && c <= 'z') {
                kc = (enum android_keycode)(AKEYCODE_A + (c - 'a'));
            } else if (c >= 'A' && c <= 'Z') {
                kc = (enum android_keycode)(AKEYCODE_A + (c - 'A'));
            }

            if (kc != AKEYCODE_UNKNOWN) {
                inject_key(kc, 0.03);
            }
        }

        [NSThread sleepForTimeInterval:0.10];

        // 5. Enter / Submit
        inject_key(AKEYCODE_ENTER, 0.25);

        // 6. Re-apply display power off only if display-off was desired
        if (keep_display_off) {
            struct sc_control_msg msg_power_off;
            memset(&msg_power_off, 0, sizeof(msg_power_off));
            msg_power_off.type = SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER;
            msg_power_off.set_display_power.on = false;
            if (!sc_controller_push_msg(controller, &msg_power_off)) {
                LOGW("Could not re-apply 'set display power' off after unlock");
            }
        }

        // 7. Cleanse PIN in memory immediately
        OPENSSL_cleanse(pin, sizeof(pin));
        atomic_store(&s_unlock_in_progress, false);

        LOGI("Phone unlocked successfully via Touch ID!");
    });
}
