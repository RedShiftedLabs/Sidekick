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
    _onRotateClicked = nil;
    _onVolumeDownClicked = nil;
    _onVolumeUpClicked = nil;
    _onMuteToggleClicked = nil;
    _onScreenshotClicked = nil;
    _onRecordToggleClicked = nil;
    _onPiPToggleClicked = nil;
    _onTelemetryToggleClicked = nil;
    _onAppLauncherClicked = nil;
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

        [statusMenu addItem:[NSMenuItem separatorItem]];

        NSEventModifierFlags cmd = NSEventModifierFlagCommand;
        NSEventModifierFlags cmdShift = NSEventModifierFlagCommand | NSEventModifierFlagShift;
        NSEventModifierFlags optCmd = NSEventModifierFlagCommand | NSEventModifierFlagOption;
        NSEventModifierFlags cmdCtrl = NSEventModifierFlagCommand | NSEventModifierFlagControl;

        // 2. Quick Tools & Apps
        [statusMenu addItem:[self createItemWithTitle:@"App Launcher…"
                                               action:@selector(onAppLauncherItemClicked:)
                                        keyEquivalent:@"k"
                                         modifierMask:cmd
                                               symbol:@"square.grid.2x2"]];

        [statusMenu addItem:[self createItemWithTitle:@"Phone Files…"
                                               action:@selector(onPhoneFilesItemClicked:)
                                        keyEquivalent:@"f"
                                         modifierMask:cmdShift
                                               symbol:@"folder.fill"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 3. Media & Capture
        [statusMenu addItem:[self createItemWithTitle:@"Take Screenshot"
                                               action:@selector(onScreenshotItemClicked:)
                                        keyEquivalent:@"s"
                                         modifierMask:cmd
                                               symbol:@"camera.viewfinder"]];

        NSString *recordTitle = _isRecording ? @"Stop Recording" : @"Record Screen";
        [statusMenu addItem:[self createItemWithTitle:recordTitle
                                               action:@selector(onRecordItemClicked:)
                                        keyEquivalent:@"r"
                                         modifierMask:cmdShift
                                               symbol:_isRecording ? @"stop.circle.fill" : @"record.circle"]];

        NSString *muteTitle = _isMuted ? @"Unmute Audio" : @"Mute Audio";
        [statusMenu addItem:[self createItemWithTitle:muteTitle
                                               action:@selector(onMuteItemClicked:)
                                        keyEquivalent:@"m"
                                         modifierMask:optCmd
                                               symbol:_isMuted ? @"speaker.slash.fill" : @"speaker.wave.2.fill"]];

        NSString *pipTitle = _isPiP ? @"Exit Floating PiP" : @"Floating PiP";
        [statusMenu addItem:[self createItemWithTitle:pipTitle
                                               action:@selector(onPiPItemClicked:)
                                        keyEquivalent:@"p"
                                         modifierMask:cmdShift
                                               symbol:_isPiP ? @"pip.exit" : @"pip.enter"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 4. Device Controls
        [statusMenu addItem:[self createItemWithTitle:@"Unlock Device (Touch ID)"
                                               action:@selector(onUnlockItemClicked:)
                                        keyEquivalent:@"u"
                                         modifierMask:cmd
                                               symbol:@"touchid"]];

        NSString *powerTitle = _physicalDisplayOn ? @"Turn Phone Display Off" : @"Turn Phone Display On";
        [statusMenu addItem:[self createItemWithTitle:powerTitle
                                               action:@selector(onPowerItemClicked:)
                                        keyEquivalent:@"o"
                                         modifierMask:_physicalDisplayOn ? cmd : cmdShift
                                               symbol:@"display"]];

        [statusMenu addItem:[self createItemWithTitle:@"Rotate Screen"
                                               action:@selector(onRotateItemClicked:)
                                        keyEquivalent:@"r"
                                         modifierMask:cmd
                                               symbol:@"rotate.right"]];

        [statusMenu addItem:[self createItemWithTitle:@"Live Telemetry"
                                               action:@selector(onTelemetryItemClicked:)
                                        keyEquivalent:@"i"
                                         modifierMask:optCmd
                                               symbol:@"waveform.path.ecg"]];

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

        // 5. Navigation Controls
        [statusMenu addItem:[self createItemWithTitle:@"Back"
                                               action:@selector(onBackItemClicked:)
                                        keyEquivalent:@"["
                                         modifierMask:cmd
                                               symbol:@"chevron.backward"]];

        [statusMenu addItem:[self createItemWithTitle:@"Home"
                                               action:@selector(onHomeItemClicked:)
                                        keyEquivalent:@"h"
                                         modifierMask:cmdShift
                                               symbol:@"house.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"App Switcher (Recents)"
                                               action:@selector(onAppSwitchItemClicked:)
                                        keyEquivalent:@"a"
                                         modifierMask:cmdShift
                                               symbol:@"square.stack.fill"]];

        [statusMenu addItem:[self createItemWithTitle:@"Notification Shade"
                                               action:@selector(onExpandNotificationsItemClicked:)
                                        keyEquivalent:@"n"
                                         modifierMask:cmdShift
                                               symbol:@"bell.fill"]];

        [statusMenu addItem:[NSMenuItem separatorItem]];

        // 4. Window Management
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
    if (_window.isMiniaturized) {
        [_window deminiaturize:nil];
    }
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

- (void)onAppLauncherItemClicked:(id)sender {
    (void)sender;
    if (self.onAppLauncherClicked) {
        self.onAppLauncherClicked();
    }
}

- (void)onRecordItemClicked:(id)sender {
    (void)sender;
    if (self.onRecordToggleClicked) {
        self.onRecordToggleClicked();
    }
}

- (void)onMuteItemClicked:(id)sender {
    (void)sender;
    if (self.onMuteToggleClicked) {
        self.onMuteToggleClicked();
    }
}

- (void)onPiPItemClicked:(id)sender {
    (void)sender;
    if (self.onPiPToggleClicked) {
        self.onPiPToggleClicked();
    }
}

- (void)onRotateItemClicked:(id)sender {
    (void)sender;
    if (self.onRotateClicked) {
        self.onRotateClicked();
    }
}

- (void)onTelemetryItemClicked:(id)sender {
    (void)sender;
    if (self.onTelemetryToggleClicked) {
        self.onTelemetryToggleClicked();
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

@end
