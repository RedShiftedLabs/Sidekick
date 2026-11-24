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
        _deviceTitle = [deviceTitle copy] ?: @"Device";
        _currentTier = HANDOVER_TIER_1_USB;
        _physicalDisplayOn = YES;
    }
    return self;
}

- (void)dealloc {
    [self tearDown];
    _onPowerClicked = nil;
    _onUnlockClicked = nil;
    _onVolumeDownClicked = nil;
    _onVolumeUpClicked = nil;
    _onScreenshotClicked = nil;
    _onBackClicked = nil;
    _onHomeClicked = nil;
    _onAppSwitchClicked = nil;
    _onExpandNotificationsClicked = nil;
    _onPhoneFilesClicked = nil;
    _onCloseClicked = nil;
    _onMinimizeClicked = nil;
    _onToggleFullScreenClicked = nil;
}

- (void)tearDown {
    if (_statusItem) {
        [[NSStatusBar systemStatusBar] removeStatusItem:_statusItem];
        _statusItem = nil;
    }
}

- (NSString *)symbolNameForTier:(enum handover_tier)tier {
    switch (tier) {
        case HANDOVER_TIER_1_USB:
            return @"cable.connector";
        case HANDOVER_TIER_2_HOTSPOT:
            return @"wifi";
        case HANDOVER_TIER_3_WEBRTC:
            return @"globe";
        default:
            return @"iphone.and.arrow.forward";
    }
}

- (NSString *)titleForTier:(enum handover_tier)tier {
    switch (tier) {
        case HANDOVER_TIER_1_USB:
            return @"Wired USB (Tier 1)";
        case HANDOVER_TIER_2_HOTSPOT:
            return @"5 GHz Hotspot (Tier 2)";
        case HANDOVER_TIER_3_WEBRTC:
            return @"WebRTC (Tier 3)";
        default:
            return @"Connected";
    }
}

- (void)updateStatusIcon {
    if (!_statusItem || !_statusItem.button) {
        return;
    }

    NSImage *icon = nil;
    if (@available(macOS 11.0, *)) {
        icon = [NSImage imageWithSystemSymbolName:@"iphone" accessibilityDescription:_deviceTitle];
        if (!icon) {
            icon = [NSImage imageWithSystemSymbolName:@"iphone.and.arrow.forward" accessibilityDescription:_deviceTitle];
        }
    }

    if (icon) {
        icon.template = YES;
        _statusItem.button.image = icon;
        _statusItem.button.title = @"";
    } else {
        _statusItem.button.image = nil;
        _statusItem.button.title = @"📱";
    }
    _statusItem.button.toolTip = [NSString stringWithFormat:@"%@ • %@", _deviceTitle, [self titleForTier:_currentTier]];
}

- (void)updateTier:(enum handover_tier)tier {
    if (tier == HANDOVER_TIER_NONE) {
        return;
    }
    _currentTier = tier;
    dispatch_async(dispatch_get_main_queue(), ^{
        [self updateStatusIcon];
        [self refreshMenu];
    });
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

    [self updateStatusIcon];
    [self refreshMenu];
}

- (NSMenuItem *)createItemWithTitle:(NSString *)title
                             action:(SEL)action
                      keyEquivalent:(NSString *)keyEquivalent
                       modifierMask:(NSEventModifierFlags)modifierMask
                             symbol:(NSString *)symbolName {
    NSMenuItem *item = [[NSMenuItem alloc] initWithTitle:title action:action keyEquivalent:keyEquivalent ?: @""];
    if (keyEquivalent && keyEquivalent.length > 0) {
        item.keyEquivalentModifierMask = modifierMask;
    }
    item.target = self;
    if (symbolName) {
        if (@available(macOS 11.0, *)) {
            NSImage *img = [NSImage imageWithSystemSymbolName:symbolName accessibilityDescription:title];
            if (img) {
                img.template = YES;
                item.image = img;
            }
        }
    }
    return item;
}

- (void)refreshMenu {
    if (!_statusItem) {
        return;
    }

    @autoreleasepool {
        NSMenu *statusMenu = [[NSMenu alloc] initWithTitle:_deviceTitle ?: @"Sidekick"];

        // 1. Header: Device & Tier Status
        NSString *tierTitle = [self titleForTier:_currentTier];
        NSMenuItem *headerItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"● %@ (%@)", _deviceTitle ?: @"Device", tierTitle]
                                                            action:nil
                                                     keyEquivalent:@""];
        headerItem.enabled = NO;
        if (@available(macOS 11.0, *)) {
            NSImage *tierIcon = [NSImage imageWithSystemSymbolName:[self symbolNameForTier:_currentTier]
                                          accessibilityDescription:tierTitle];
            if (tierIcon) {
                tierIcon.template = YES;
                headerItem.image = tierIcon;
            }
        }
        [statusMenu addItem:headerItem];

        // Google user display if signed in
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
            NSMenuItem *accountDisplayItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"   Signed in: %@", userEmail]
                                                                        action:nil
                                                                 keyEquivalent:@""];
            accountDisplayItem.enabled = NO;
            [statusMenu addItem:accountDisplayItem];
        }

        [statusMenu addItem:[NSMenuItem separatorItem]];

        NSEventModifierFlags cmd = NSEventModifierFlagCommand;
        NSEventModifierFlags cmdShift = NSEventModifierFlagCommand | NSEventModifierFlagShift;
        NSEventModifierFlags cmdCtrl = NSEventModifierFlagCommand | NSEventModifierFlagControl;

        // 2. Device Quick Controls
        [statusMenu addItem:[self createItemWithTitle:@"Phone Files…"
                                               action:@selector(onPhoneFilesItemClicked:)
                                        keyEquivalent:@"f"
                                         modifierMask:cmdShift
                                               symbol:@"folder.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"Take Screenshot"
                                               action:@selector(onScreenshotItemClicked:)
                                        keyEquivalent:@"s"
                                         modifierMask:cmdShift
                                               symbol:@"camera.viewfinder"]];

        [statusMenu addItem:[self createItemWithTitle:@"Unlock Device (Touch ID)"
                                               action:@selector(onUnlockItemClicked:)
                                        keyEquivalent:@"u"
                                         modifierMask:cmd
                                               symbol:@"lock.fill"]];

        NSString *powerTitle = _physicalDisplayOn ? @"Turn Phone Display Off" : @"Turn Phone Display On";
        [statusMenu addItem:[self createItemWithTitle:powerTitle
                                               action:@selector(onPowerItemClicked:)
                                        keyEquivalent:@"o"
                                         modifierMask:_physicalDisplayOn ? cmd : cmdShift
                                               symbol:@"power"]];

        [statusMenu addItem:[self createItemWithTitle:@"Volume Up"
                                               action:@selector(onVolumeUpItemClicked:)
                                        keyEquivalent:@"+"
                                         modifierMask:cmd
                                               symbol:@"speaker.wave.3.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"Volume Down"
                                               action:@selector(onVolumeDownItemClicked:)
                                        keyEquivalent:@"-"
                                         modifierMask:cmd
                                               symbol:@"speaker.wave.1.fill"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 3. Navigation Controls
        [statusMenu addItem:[self createItemWithTitle:@"Home"
                                               action:@selector(onHomeItemClicked:)
                                        keyEquivalent:@"h"
                                         modifierMask:cmdShift
                                               symbol:@"house.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"Back"
                                               action:@selector(onBackItemClicked:)
                                        keyEquivalent:@"["
                                         modifierMask:cmd
                                               symbol:@"chevron.backward"]];

        [statusMenu addItem:[self createItemWithTitle:@"App Switcher (Recents)"
                                               action:@selector(onAppSwitchItemClicked:)
                                        keyEquivalent:@"r"
                                         modifierMask:cmdShift
                                               symbol:@"square.stack.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"Notification Shade"
                                               action:@selector(onExpandNotificationsItemClicked:)
                                        keyEquivalent:@"n"
                                         modifierMask:cmdShift
                                               symbol:@"bell.fill"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 4. Cloud Sync & Settings
        [statusMenu addItem:[self createItemWithTitle:@"Google Account & Cloud Sync…"
                                               action:@selector(onAccountClicked:)
                                        keyEquivalent:@""
                                         modifierMask:0
                                               symbol:@"person.crop.circle"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 5. Window Management
        [statusMenu addItem:[self createItemWithTitle:@"Bring to Front"
                                               action:@selector(onBringToFront:)
                                        keyEquivalent:@""
                                         modifierMask:0
                                               symbol:@"arrow.up.forward.app"]];

        [statusMenu addItem:[self createItemWithTitle:@"Toggle Full Screen"
                                               action:@selector(onToggleFullScreenItemClicked:)
                                        keyEquivalent:@"f"
                                         modifierMask:cmdCtrl
                                               symbol:@"arrow.up.left.and.arrow.down.right"]];

        [statusMenu addItem:[self createItemWithTitle:@"Minimize Window"
                                               action:@selector(onMinimizeItemClicked:)
                                        keyEquivalent:@"m"
                                         modifierMask:cmd
                                               symbol:@"minus"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 6. Quit
        [statusMenu addItem:[self createItemWithTitle:[NSString stringWithFormat:@"Quit %@", _deviceTitle ?: @"Sidekick"]
                                               action:@selector(onCloseItemClicked:)
                                        keyEquivalent:@"q"
                                         modifierMask:cmd
                                               symbol:@"xmark.circle.fill"]];

        _statusItem.menu = statusMenu;
    }
}

#pragma mark - Action Forwarding

- (void)onBringToFront:(id)sender {
    (void)sender;
    [NSApp activateIgnoringOtherApps:YES];
    [_window makeKeyAndOrderFront:nil];
}

- (void)onScreenshotItemClicked:(id)sender {
    (void)sender;
    if (self.onScreenshotClicked) {
        self.onScreenshotClicked();
    }
}

- (void)onUnlockItemClicked:(id)sender {
    (void)sender;
    if (self.onUnlockClicked) {
        self.onUnlockClicked();
    }
}

- (void)onPowerItemClicked:(id)sender {
    (void)sender;
    if (self.onPowerClicked) {
        self.onPowerClicked();
    }
}

- (void)onVolumeUpItemClicked:(id)sender {
    (void)sender;
    if (self.onVolumeUpClicked) {
        self.onVolumeUpClicked();
    }
}

- (void)onVolumeDownItemClicked:(id)sender {
    (void)sender;
    if (self.onVolumeDownClicked) {
        self.onVolumeDownClicked();
    }
}

- (void)onHomeItemClicked:(id)sender {
    (void)sender;
    if (self.onHomeClicked) {
        self.onHomeClicked();
    }
}

- (void)onBackItemClicked:(id)sender {
    (void)sender;
    if (self.onBackClicked) {
        self.onBackClicked();
    }
}

- (void)onAppSwitchItemClicked:(id)sender {
    (void)sender;
    if (self.onAppSwitchClicked) {
        self.onAppSwitchClicked();
    }
}

- (void)onExpandNotificationsItemClicked:(id)sender {
    (void)sender;
    if (self.onExpandNotificationsClicked) {
        self.onExpandNotificationsClicked();
    }
}

- (void)onPhoneFilesItemClicked:(id)sender {
    (void)sender;
    if (self.onPhoneFilesClicked) {
        self.onPhoneFilesClicked();
    }
}

- (void)onToggleFullScreenItemClicked:(id)sender {
    (void)sender;
    if (self.onToggleFullScreenClicked) {
        self.onToggleFullScreenClicked();
    } else {
        [_window toggleFullScreen:nil];
    }
}

- (void)onMinimizeItemClicked:(id)sender {
    (void)sender;
    if (self.onMinimizeClicked) {
        self.onMinimizeClicked();
    } else {
        [_window miniaturize:nil];
    }
}

- (void)onCloseItemClicked:(id)sender {
    (void)sender;
    if (self.onCloseClicked) {
        self.onCloseClicked();
    } else {
        [_window performClose:nil];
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
