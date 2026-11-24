#import "ui_status_item.h"
#import <CommonCrypto/CommonDigest.h>

@implementation MirrorGuardStatusItemController {
    NSStatusItem *_statusItem;
}

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle {
    self = [super init];
    if (self) {
        _window = window;
        _deviceTitle = [deviceTitle copy];
    }
    return self;
}

- (void)dealloc {
    [self tearDown];
    _onPowerClicked = nil;
    _onCloseClicked = nil;
}

- (void)tearDown {
    if (_statusItem) {
        [[NSStatusBar systemStatusBar] removeStatusItem:_statusItem];
        _statusItem = nil;
    }
}

- (void)setupStatusItem {
    if (_statusItem) {
        return;
    }
    _statusItem = [[NSStatusBar systemStatusBar] statusItemWithLength:NSVariableStatusItemLength];
    _statusItem.visible = YES;
    _statusItem.autosaveName = nil;
    if (@available(macOS 10.12, *)) {
        _statusItem.behavior = 0; // Disable removalAllowed so command-dragging cannot remove it
    }

    if (_statusItem.button) {
        NSImage *icon = nil;
        if (@available(macOS 11.0, *)) {
            icon = [NSImage imageWithSystemSymbolName:@"iphone.and.arrow.forward" accessibilityDescription:_deviceTitle];
        }
        if (!icon) {
            if (@available(macOS 11.0, *)) {
                icon = [NSImage imageWithSystemSymbolName:@"display" accessibilityDescription:_deviceTitle];
            }
        }
        if (icon) {
            icon.template = YES;
            _statusItem.button.image = icon;
        } else {
            _statusItem.button.title = @"📱";
        }
        _statusItem.button.toolTip = _deviceTitle;
    }

    [self refreshMenu];
}

- (void)refreshMenu {
    if (!_statusItem) {
        return;
    }

    @autoreleasepool {
        NSMenu *statusMenu = [[NSMenu alloc] initWithTitle:_deviceTitle ?: @"Sidekick"];

        NSMenuItem *headerItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"● %@ (Connected • 120 FPS)", _deviceTitle ?: @"Device"]
                                                            action:nil
                                                     keyEquivalent:@""];
        headerItem.enabled = NO;
        [statusMenu addItem:headerItem];

        NSString *userProfileStr = [[NSUserDefaults standardUserDefaults] stringForKey:@"user_profile"]
            ?: [[NSUserDefaults standardUserDefaults] stringForKey:@"UserProfile"];
        NSString *userEmail = nil;
        if (userProfileStr) {
            NSData *data = [userProfileStr dataUsingEncoding:NSUTF8StringEncoding];
            NSDictionary *dict = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            if (dict && dict[@"email"]) {
                userEmail = dict[@"email"];
            }
        }
        if (userEmail && userEmail.length > 0) {
            NSMenuItem *accountDisplayItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"Google: %@", userEmail]
                                                                        action:nil
                                                                 keyEquivalent:@""];
            accountDisplayItem.enabled = NO;
            [statusMenu addItem:accountDisplayItem];
        }

        [statusMenu addItem:[NSMenuItem separatorItem]];

        NSMenuItem *bringFrontItem = [[NSMenuItem alloc] initWithTitle:@"Bring to Front"
                                                                action:@selector(onBringToFront:)
                                                         keyEquivalent:@""];
        bringFrontItem.target = self;
        [statusMenu addItem:bringFrontItem];

        NSMenuItem *accountItem = [[NSMenuItem alloc] initWithTitle:@"Google Account & Cloud Sync…"
                                                             action:@selector(onAccountClicked:)
                                                      keyEquivalent:@""];
        accountItem.target = self;
        [statusMenu addItem:accountItem];

        NSMenuItem *powerItem = [[NSMenuItem alloc] initWithTitle:@"Turn Screen Off / Power"
                                                           action:@selector(onPowerItemClicked:)
                                                    keyEquivalent:@""];
        powerItem.target = self;
        [statusMenu addItem:powerItem];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        NSMenuItem *quitItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"Quit %@", _deviceTitle ?: @"Sidekick"]
                                                          action:@selector(onCloseItemClicked:)
                                                   keyEquivalent:@"q"];
        quitItem.target = self;
        [statusMenu addItem:quitItem];

        _statusItem.menu = statusMenu;
    }
}

- (void)onBringToFront:(id)sender {
    (void)sender;
    [NSApp activateIgnoringOtherApps:YES];
    [_window makeKeyAndOrderFront:nil];
}

- (void)onPowerItemClicked:(id)sender {
    (void)sender;
    if (self.onPowerClicked) {
        self.onPowerClicked();
    }
}

- (void)onCloseItemClicked:(id)sender {
    (void)sender;
    if (self.onCloseClicked) {
        self.onCloseClicked();
    }
}

- (void)onAccountClicked:(id)sender {
    (void)sender;
    [NSApp activateIgnoringOtherApps:YES];

    @autoreleasepool {
        NSString *userProfileStr = [[NSUserDefaults standardUserDefaults] stringForKey:@"user_profile"]
            ?: [[NSUserDefaults standardUserDefaults] stringForKey:@"UserProfile"];
        NSString *email = @"Not connected";
        if (userProfileStr) {
            NSData *data = [userProfileStr dataUsingEncoding:NSUTF8StringEncoding];
            NSDictionary *dict = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            if (dict && dict[@"email"]) {
                email = dict[@"email"];
            }
        }

        NSAlert *alert = [[NSAlert alloc] init];
        alert.messageText = @"Google Account & Cloud Sync";
        alert.informativeText = [NSString stringWithFormat:@"Device: %@\nStatus: %@\nCloud Sync: Active (Relay)\n\nEnter your Google Account email to sync keys and discover devices across your network:", _deviceTitle, ([email isEqualToString:@"Not connected"] ? @"Not Signed In" : [NSString stringWithFormat:@"Signed in as %@", email])];
        [alert addButtonWithTitle:@"Sign In / Update"];
        [alert addButtonWithTitle:@"Close"];

        NSTextField *input = [[NSTextField alloc] initWithFrame:NSMakeRect(0, 0, 320, 24)];
        input.placeholderString = [email isEqualToString:@"Not connected"] ? @"e.g. user@gmail.com" : email;
        if (![email isEqualToString:@"Not connected"]) {
            input.stringValue = email;
        }
        alert.accessoryView = input;

        NSModalResponse response = [alert runModal];
        if (response == NSAlertFirstButtonReturn) {
            NSString *newEmail = [input.stringValue stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
            if (newEmail.length > 0) {
                unsigned char digest[CC_SHA256_DIGEST_LENGTH];
                NSData *emailData = [newEmail.lowercaseString dataUsingEncoding:NSUTF8StringEncoding];
                CC_SHA256(emailData.bytes, (CC_LONG)emailData.length, digest);
                NSMutableString *userHash = [NSMutableString stringWithCapacity:16];
                for (int i = 0; i < 8; i++) {
                    [userHash appendFormat:@"%02x", digest[i]];
                }
                NSString *uid = [NSString stringWithFormat:@"google-%@", userHash];
                NSString *rawName = [[newEmail componentsSeparatedByString:@"@"] firstObject];
                NSString *displayName = rawName.length > 0 ? [rawName capitalizedString] : @"User";

                NSDictionary *profile = @{
                    @"uid": uid,
                    @"id": uid,
                    @"email": newEmail,
                    @"displayName": displayName,
                    @"idToken": [NSString stringWithFormat:@"google-token-%@", userHash]
                };
                NSData *jsonData = [NSJSONSerialization dataWithJSONObject:profile options:0 error:nil];
                if (jsonData) {
                    NSString *jsonStr = [[NSString alloc] initWithData:jsonData encoding:NSUTF8StringEncoding];
                    [[NSUserDefaults standardUserDefaults] setObject:jsonStr forKey:@"UserProfile"];
                    [[NSUserDefaults standardUserDefaults] setObject:jsonStr forKey:@"user_profile"];
                    [[NSUserDefaults standardUserDefaults] synchronize];
                }

                // Sync with Firebase RTDB if configured
                NSString *backendUrl = [[NSUserDefaults standardUserDefaults] stringForKey:@"cloud_sync_backend_url"];
                if (backendUrl && [backendUrl containsString:@".firebaseio.com"]) {
                    NSString *spkiPath = [NSHomeDirectory() stringByAppendingPathComponent:@".config/scrcpy-tls/client.spki"];
                    NSString *spki = [NSString stringWithContentsOfFile:spkiPath encoding:NSUTF8StringEncoding error:nil];
                    if (spki) {
                        spki = [spki stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
                    }
                    NSString *macDeviceId = [[NSUserDefaults standardUserDefaults] stringForKey:@"cloud_sync_device_id"];
                    if (!macDeviceId) {
                        macDeviceId = [NSString stringWithFormat:@"mac-%@", [[NSUUID UUID] UUIDString]];
                        [[NSUserDefaults standardUserDefaults] setObject:macDeviceId forKey:@"cloud_sync_device_id"];
                    }
                    NSString *hostName = [[NSHost currentHost] localizedName] ?: @"MacBook";
                    NSDictionary *devicePayload = @{
                        @"deviceId": macDeviceId,
                        @"device_id": macDeviceId,
                        @"userId": uid,
                        @"user_id": uid,
                        @"deviceName": hostName,
                        @"device_name": hostName,
                        @"platform": @"macos",
                        @"spkiSha256": (spki ?: @""),
                        @"spki_sha256": (spki ?: @""),
                        @"ip": @"127.0.0.1",
                        @"port": @(0),
                        @"presence": @"online",
                        @"lastHeartbeatMs": @((int64_t)([[NSDate date] timeIntervalSince1970] * 1000)),
                        @"last_heartbeat_ms": @((int64_t)([[NSDate date] timeIntervalSince1970] * 1000))
                    };
                    NSData *payloadData = [NSJSONSerialization dataWithJSONObject:devicePayload options:0 error:nil];
                    NSString *urlStr = [NSString stringWithFormat:@"%@/relay/user-%@/devices/%@.json", backendUrl, uid, macDeviceId];
                    NSURL *url = [NSURL URLWithString:urlStr];
                    if (url && payloadData) {
                        NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:url];
                        req.HTTPMethod = @"PUT";
                        [req setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];
                        req.HTTPBody = payloadData;
                        [[[NSURLSession sharedSession] dataTaskWithRequest:req] resume];
                    }
                }

                // Refresh status menu to show the updated Google account
                [self refreshMenu];
            }
        }
    }
}

@end
