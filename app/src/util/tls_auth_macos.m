#import "tls_auth_macos.h"

#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#import <LocalAuthentication/LocalAuthentication.h>
#import <Security/Security.h>

#include <string.h>

#include "util/log.h"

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
        LOGE("Keychain passphrase exceeds buffer size");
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
        [ctx invalidate];

        if (!authOk) {
            LOGE("Touch ID authentication failed: %s",
                 authErrStr ? authErrStr.UTF8String : "cancelled");
            return false;
        }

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
