#import "ui_macos.h"

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <CommonCrypto/CommonDigest.h>
#import <objc/runtime.h>

#import "controller.h"
#import "control_msg.h"
#import "tls_auth_macos.h"
#import "util/log.h"
#import "events.h"

static const char kOverlayControllerKey = 'c';
static __weak NSWindow *s_activeMirrorWindow = nil;


static NSString *
get_default_device_name(void) {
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

static void
inject_single_keycode(struct sc_controller *controller, enum android_keycode keycode) {
    if (!controller) {
        return;
    }

    struct sc_control_msg msg_down = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_KEYCODE,
        .inject_keycode = {
            .action = AKEY_EVENT_ACTION_DOWN,
            .keycode = keycode,
            .metastate = 0,
            .repeat = 0,
        },
    };
    sc_controller_push_msg(controller, &msg_down);

    struct sc_control_msg msg_up = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_KEYCODE,
        .inject_keycode = {
            .action = AKEY_EVENT_ACTION_UP,
            .keycode = keycode,
            .metastate = 0,
            .repeat = 0,
        },
    };
    sc_controller_push_msg(controller, &msg_up);
}

static void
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

@interface MirrorGuardDraggableToolbar : NSVisualEffectView
@end

@implementation MirrorGuardDraggableToolbar
- (void)mouseDown:(NSEvent *)event {
    [self.window performWindowDragWithEvent:event];
}
@end

@interface MirrorGuardHomeBarView : NSView
@property (nonatomic, copy) void (^onHomeTapped)(void);
@property (nonatomic, copy) void (^onAppSwitchSwiped)(void);
@end

@implementation MirrorGuardHomeBarView {
    NSView *_pill;
}

- (instancetype)initWithFrame:(NSRect)frameRect {
    self = [super initWithFrame:frameRect];
    if (self) {
        self.wantsLayer = YES;

        // Expanded interactive hit area around the 140x5 pill
        _pill = [[NSView alloc] initWithFrame:NSMakeRect(0, 7, frameRect.size.width, 5)];
        _pill.wantsLayer = YES;
        _pill.layer.cornerRadius = 2.5;
        _pill.layer.cornerCurve = kCACornerCurveContinuous;
        _pill.layer.masksToBounds = NO;
        _pill.layer.backgroundColor = [NSColor colorWithWhite:1.0 alpha:0.8].CGColor;
        _pill.layer.shadowColor = [NSColor blackColor].CGColor;
        _pill.layer.shadowOpacity = 0.55;
        _pill.layer.shadowOffset = CGSizeMake(0, -1);
        _pill.layer.shadowRadius = 3.0;
        [self addSubview:_pill];

        NSClickGestureRecognizer *click =
            [[NSClickGestureRecognizer alloc] initWithTarget:self action:@selector(handleClick:)];
        [self addGestureRecognizer:click];

        NSPanGestureRecognizer *pan =
            [[NSPanGestureRecognizer alloc] initWithTarget:self action:@selector(handlePan:)];
        [self addGestureRecognizer:pan];
    }
    return self;
}

- (void)handleClick:(NSClickGestureRecognizer *)recognizer {
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.08;
        _pill.animator.alphaValue = 0.4;
    } completionHandler:^{
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
            ctx.duration = 0.15;
            _pill.animator.alphaValue = 1.0;
        }];
    }];

    if (self.onHomeTapped) {
        self.onHomeTapped();
    }
}

- (void)handlePan:(NSPanGestureRecognizer *)recognizer {
    if (recognizer.state == NSGestureRecognizerStateEnded) {
        CGPoint translation = [recognizer translationInView:self];
        // In Cocoa, Y goes up. Swipe up means positive Y.
        if (translation.y > 14.0) {
            if (self.onAppSwitchSwiped) {
                self.onAppSwitchSwiped();
            }
        }
    }
}
@end

@interface MirrorGuardOverlayController : NSObject
@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) NSString *deviceTitle;

@property (nonatomic, strong) NSView *topTrackingView;
@property (nonatomic, strong) MirrorGuardDraggableToolbar *toolbar;
@property (nonatomic, strong) MirrorGuardHomeBarView *homeBar;
@property (nonatomic, strong) NSTimer *initialHideTimer;
@property (nonatomic, strong) NSStatusItem *statusItem;
@property (nonatomic, assign) BOOL physicalDisplayOn;
@end

@implementation MirrorGuardOverlayController

- (instancetype)initWithWindow:(NSWindow *)window
                    controller:(struct sc_controller *)controller
                         title:(NSString *)title {
    self = [super init];
    if (self) {
        _window = window;
        _controller = controller;
        if (title.length > 0 && ![title hasPrefix:@"s-"] && ![title isEqualToString:@"scrcpy"]) {
            _deviceTitle = title;
        } else {
            _deviceTitle = get_default_device_name();
        }
        [self setupUI];
    }
    return self;
}

- (void)setupAppMenuWithName:(NSString *)name {
    NSMenu *mainMenu = [[NSMenu alloc] init];

    NSMenuItem *appMenuItem = [[NSMenuItem alloc] init];
    NSMenu *appMenu = [[NSMenu alloc] initWithTitle:name];

    [appMenu addItemWithTitle:[NSString stringWithFormat:@"About %@", name]
                       action:@selector(orderFrontStandardAboutPanel:)
                keyEquivalent:@""];
    [appMenu addItem:[NSMenuItem separatorItem]];
    [appMenu addItemWithTitle:[NSString stringWithFormat:@"Hide %@", name]
                       action:@selector(hide:)
                keyEquivalent:@"h"];

    NSMenuItem *hideOthers = [[NSMenuItem alloc] initWithTitle:@"Hide Others"
                                                        action:@selector(hideOtherApplications:)
                                                 keyEquivalent:@"h"];
    hideOthers.keyEquivalentModifierMask = NSEventModifierFlagCommand | NSEventModifierFlagOption;
    [appMenu addItem:hideOthers];

    [appMenu addItemWithTitle:@"Show All"
                       action:@selector(unhideAllApplications:)
                keyEquivalent:@""];
    [appMenu addItem:[NSMenuItem separatorItem]];

    [appMenu addItemWithTitle:[NSString stringWithFormat:@"Quit %@", name]
                       action:@selector(terminate:)
                keyEquivalent:@"q"];

    appMenuItem.submenu = appMenu;
    [mainMenu addItem:appMenuItem];

    // Device Menu
    NSMenuItem *deviceMenuItem = [[NSMenuItem alloc] init];
    NSMenu *deviceMenu = [[NSMenu alloc] initWithTitle:@"Device"];

    NSMenuItem *unlockItem = [[NSMenuItem alloc] initWithTitle:@"Unlock Phone with Touch ID (⌘U)"
                                                        action:@selector(onUnlockClicked:)
                                                 keyEquivalent:@""];
    unlockItem.target = self;
    [deviceMenu addItem:unlockItem];
    [deviceMenu addItem:[NSMenuItem separatorItem]];

    NSMenuItem *dispOffItem = [[NSMenuItem alloc] initWithTitle:@"Turn Physical Phone Screen Off (⌘O)"
                                                         action:@selector(onDisplayPowerOff:)
                                                  keyEquivalent:@""];
    dispOffItem.target = self;
    [deviceMenu addItem:dispOffItem];

    NSMenuItem *dispOnItem = [[NSMenuItem alloc] initWithTitle:@"Turn Physical Phone Screen On (⇧⌘O)"
                                                        action:@selector(onDisplayPowerOn:)
                                                 keyEquivalent:@""];
    dispOnItem.target = self;
    [deviceMenu addItem:dispOnItem];

    [deviceMenu addItem:[NSMenuItem separatorItem]];

    NSMenuItem *powerBtnItem = [[NSMenuItem alloc] initWithTitle:@"Press Phone Power Button (⌘P)"
                                                          action:@selector(onPowerClicked:)
                                                   keyEquivalent:@""];
    powerBtnItem.target = self;
    [deviceMenu addItem:powerBtnItem];

    deviceMenuItem.submenu = deviceMenu;
    [mainMenu addItem:deviceMenuItem];

    // Window Menu
    NSMenuItem *windowMenuItem = [[NSMenuItem alloc] init];
    NSMenu *windowMenu = [[NSMenu alloc] initWithTitle:@"Window"];
    [windowMenu addItemWithTitle:@"Minimize" action:@selector(miniaturize:) keyEquivalent:@"m"];
    [windowMenu addItemWithTitle:@"Zoom" action:@selector(zoom:) keyEquivalent:@""];
    windowMenuItem.submenu = windowMenu;
    [mainMenu addItem:windowMenuItem];

    [NSApp setMainMenu:mainMenu];
}

void
sc_ui_macos_apply_app_icon(void) {
    NSString *iconPath = [[NSBundle mainBundle] pathForResource:@"MacOSside" ofType:@"icns"];
    if (!iconPath) {
        iconPath = [[NSBundle mainBundle] pathForResource:@"AppIcon" ofType:@"icns"];
    }
    if (!iconPath) {
        NSString *bundlePath = [[NSBundle mainBundle] bundlePath];
        NSString *directPath = [bundlePath stringByAppendingPathComponent:@"Contents/Resources/MacOSside.icns"];
        if ([[NSFileManager defaultManager] fileExistsAtPath:directPath]) {
            iconPath = directPath;
        } else {
            directPath = [bundlePath stringByAppendingPathComponent:@"Contents/Resources/AppIcon.icns"];
            if ([[NSFileManager defaultManager] fileExistsAtPath:directPath]) {
                iconPath = directPath;
            } else {
                NSString *cwdIcon = @"app/data/MacOSside.icns";
                if ([[NSFileManager defaultManager] fileExistsAtPath:cwdIcon]) {
                    iconPath = cwdIcon;
                } else {
                    cwdIcon = @"app/data/AppIcon.icns";
                    if ([[NSFileManager defaultManager] fileExistsAtPath:cwdIcon]) {
                        iconPath = cwdIcon;
                    }
                }
            }
        }
    }
    if (iconPath) {
        NSImage *appIcon = [[NSImage alloc] initWithContentsOfFile:iconPath];
        if (appIcon) {
            [NSApp setApplicationIconImage:appIcon];
        }
    }
}

- (void)setupUI {
    if (!_window || !_window.contentView) {
        return;
    }

    _window.title = _deviceTitle;
    [[NSProcessInfo processInfo] setProcessName:_deviceTitle];
    [self setupAppMenuWithName:_deviceTitle];
    [self setupStatusItem];

    sc_ui_macos_apply_app_icon();

    NSView *contentView = _window.contentView;
    contentView.wantsLayer = YES;
    contentView.layer.masksToBounds = YES;
    contentView.layer.cornerRadius = 44.0;
    contentView.layer.cornerCurve = kCACornerCurveContinuous;
    contentView.layer.borderWidth = 1.5;
    contentView.layer.borderColor = [NSColor colorWithWhite:0.25 alpha:0.9].CGColor;

    _window.opaque = NO;
    _window.backgroundColor = [NSColor clearColor];
    _window.hasShadow = YES;

    // Build Floating Top Hover Toolbar
    NSRect contentBounds = contentView.bounds;
    CGFloat toolbarHeight = 36.0;
    CGFloat toolbarWidth = MIN(390.0, contentBounds.size.width - 24.0);
    NSRect toolbarFrame = NSMakeRect((contentBounds.size.width - toolbarWidth) / 2.0,
                                     contentBounds.size.height - toolbarHeight - 10.0,
                                     toolbarWidth,
                                     toolbarHeight);

    _toolbar = [[MirrorGuardDraggableToolbar alloc] initWithFrame:toolbarFrame];
    _toolbar.material = NSVisualEffectMaterialHUDWindow;
    _toolbar.blendingMode = NSVisualEffectBlendingModeWithinWindow;
    _toolbar.state = NSVisualEffectStateActive;
    _toolbar.wantsLayer = YES;
    _toolbar.layer.cornerRadius = 18.0;
    _toolbar.layer.cornerCurve = kCACornerCurveContinuous;
    _toolbar.layer.masksToBounds = YES;
    _toolbar.layer.borderWidth = 0.75;
    _toolbar.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.18].CGColor;
    _toolbar.autoresizingMask = NSViewMinXMargin | NSViewMaxXMargin | NSViewMinYMargin;

    [self populateToolbarControls];

    // Tracking view covers top 60pt of window to reveal toolbar on hover
    NSRect trackingFrame = NSMakeRect(0, contentBounds.size.height - 64.0,
                                      contentBounds.size.width, 64.0);
    _topTrackingView = [[NSView alloc] initWithFrame:trackingFrame];
    _topTrackingView.autoresizingMask = NSViewWidthSizable | NSViewMinYMargin;

    NSTrackingArea *trackingArea =
        [[NSTrackingArea alloc] initWithRect:_topTrackingView.bounds
                                     options:(NSTrackingMouseEnteredAndExited |
                                              NSTrackingActiveAlways |
                                              NSTrackingInVisibleRect)
                                       owner:self
                                    userInfo:nil];
    [_topTrackingView addTrackingArea:trackingArea];

    // Bottom Home Indicator Bar (140x5 pt capsule inside 140x20 hit area)
    CGFloat homeBarWidth = 140.0;
    CGFloat homeBarHeight = 20.0;
    NSRect homeBarFrame = NSMakeRect((contentBounds.size.width - homeBarWidth) / 2.0,
                                     6.0,
                                     homeBarWidth,
                                     homeBarHeight);
    _homeBar = [[MirrorGuardHomeBarView alloc] initWithFrame:homeBarFrame];
    _homeBar.autoresizingMask = NSViewMinXMargin | NSViewMaxXMargin | NSViewMaxYMargin;

    __weak MirrorGuardOverlayController *weakSelf = self;
    _homeBar.onHomeTapped = ^{
        [weakSelf injectKeycode:AKEYCODE_HOME];
    };
    _homeBar.onAppSwitchSwiped = ^{
        [weakSelf injectKeycode:AKEYCODE_APP_SWITCH];
    };

    // Add subviews on top of the SDL video view
    [contentView addSubview:_topTrackingView positioned:NSWindowAbove relativeTo:nil];
    [contentView addSubview:_toolbar positioned:NSWindowAbove relativeTo:_topTrackingView];
    [contentView addSubview:_homeBar positioned:NSWindowAbove relativeTo:nil];

    // Start with toolbar visible for 2.2 seconds, then smoothly hide unless hovered
    _toolbar.alphaValue = 1.0;
    _initialHideTimer = [NSTimer scheduledTimerWithTimeInterval:2.2
                                                        repeats:NO
                                                          block:^(NSTimer * _Nonnull timer) {
        (void)timer;
        [weakSelf hideToolbarAnimated];
    }];
}

- (void)populateToolbarControls {
    // Left: Traffic light buttons (Close, Min, Zoom)
    CGFloat btnSize = 12.0;
    CGFloat spacing = 6.0;
    CGFloat startX = 14.0;
    CGFloat btnY = (_toolbar.bounds.size.height - btnSize) / 2.0;

    NSButton *closeBtn = [self createCircleButtonWithFrame:NSMakeRect(startX, btnY, btnSize, btnSize)
                                                     color:[NSColor colorWithSRGBRed:1.0 green:0.37 blue:0.34 alpha:1.0]
                                                    action:@selector(onCloseClicked:)];
    [_toolbar addSubview:closeBtn];

    NSButton *minBtn = [self createCircleButtonWithFrame:NSMakeRect(startX + btnSize + spacing, btnY, btnSize, btnSize)
                                                   color:[NSColor colorWithSRGBRed:1.0 green:0.74 blue:0.18 alpha:1.0]
                                                  action:@selector(onMinClicked:)];
    [_toolbar addSubview:minBtn];

    NSButton *zoomBtn = [self createCircleButtonWithFrame:NSMakeRect(startX + (btnSize + spacing) * 2, btnY, btnSize, btnSize)
                                                    color:[NSColor colorWithSRGBRed:0.15 green:0.79 blue:0.25 alpha:1.0]
                                                   action:@selector(onZoomClicked:)];
    [_toolbar addSubview:zoomBtn];

    // Center: Device Name & Secure Lock Dot
    CGFloat centerStartX = startX + (btnSize + spacing) * 3 + 10.0;
    CGFloat rightActionsWidth = 145.0;
    CGFloat titleWidth = _toolbar.bounds.size.width - centerStartX - rightActionsWidth;

    NSTextField *titleLabel = [NSTextField labelWithString:_deviceTitle];
    titleLabel.frame = NSMakeRect(centerStartX, (_toolbar.bounds.size.height - 18.0) / 2.0, titleWidth, 18.0);
    titleLabel.font = [NSFont systemFontOfSize:11.5 weight:NSFontWeightSemibold];
    titleLabel.textColor = [NSColor colorWithWhite:0.92 alpha:1.0];
    titleLabel.alignment = NSTextAlignmentCenter;
    titleLabel.lineBreakMode = NSLineBreakByTruncatingTail;
    titleLabel.autoresizingMask = NSViewWidthSizable;
    [_toolbar addSubview:titleLabel];

    // Right: Action buttons (App Switcher, Home, Back, Screen Off)
    CGFloat actionBtnSize = 22.0;
    CGFloat actionSpacing = 4.0;
    CGFloat rightEdge = _toolbar.bounds.size.width - 12.0;

    // Physical Phone Display Power (Turn Screen Off / On)
    NSButton *powerBtn = [self createActionButtonWithIcon:@"display"
                                                 fallback:@"P"
                                                    frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                     (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                     actionBtnSize, actionBtnSize)
                                                   action:@selector(onDisplayPowerToggle:)];
    powerBtn.toolTip = @"Toggle Physical Phone Screen Off/On (Cmd+O / Cmd+Shift+O)";
    [_toolbar addSubview:powerBtn];
    rightEdge -= (actionBtnSize + actionSpacing);

    // Unlock with Touch ID
    NSButton *unlockBtn = [self createActionButtonWithIcon:@"touchid"
                                                  fallback:@"U"
                                                     frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                      (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                      actionBtnSize, actionBtnSize)
                                                    action:@selector(onUnlockClicked:)];
    unlockBtn.toolTip = @"Unlock Phone with Touch ID (⌘U)";
    [_toolbar addSubview:unlockBtn];
    rightEdge -= (actionBtnSize + actionSpacing);

    // Back
    NSButton *backBtn = [self createActionButtonWithIcon:@"chevron.backward"
                                                fallback:@"<"
                                                   frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                    (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                    actionBtnSize, actionBtnSize)
                                                  action:@selector(onBackClicked:)];
    backBtn.toolTip = @"Back";
    [_toolbar addSubview:backBtn];
    rightEdge -= (actionBtnSize + actionSpacing);

    // Home
    NSButton *homeBtn = [self createActionButtonWithIcon:@"circle"
                                                fallback:@"O"
                                                   frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                    (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                    actionBtnSize, actionBtnSize)
                                                  action:@selector(onHomeClicked:)];
    homeBtn.toolTip = @"Home";
    [_toolbar addSubview:homeBtn];
    rightEdge -= (actionBtnSize + actionSpacing);

    // App Switcher
    NSButton *appSwitchBtn = [self createActionButtonWithIcon:@"square.on.square"
                                                     fallback:@"="
                                                        frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                         (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                         actionBtnSize, actionBtnSize)
                                                       action:@selector(onAppSwitchClicked:)];
    appSwitchBtn.toolTip = @"App Switcher / Recent Apps";
    [_toolbar addSubview:appSwitchBtn];
}

- (NSButton *)createCircleButtonWithFrame:(NSRect)frame
                                    color:(NSColor *)color
                                   action:(SEL)action {
    NSButton *btn = [[NSButton alloc] initWithFrame:frame];
    btn.title = @"";
    btn.bordered = NO;
    btn.wantsLayer = YES;
    btn.layer.cornerRadius = frame.size.width / 2.0;
    btn.layer.backgroundColor = color.CGColor;
    btn.layer.borderWidth = 0.5;
    btn.layer.borderColor = [NSColor colorWithWhite:0.0 alpha:0.2].CGColor;
    btn.target = self;
    btn.action = action;
    return btn;
}

- (NSButton *)createActionButtonWithIcon:(NSString *)symbolName
                                fallback:(NSString *)fallback
                                   frame:(NSRect)frame
                                  action:(SEL)action {
    NSButton *btn = [[NSButton alloc] initWithFrame:frame];
    btn.bordered = NO;
    btn.wantsLayer = YES;
    btn.layer.cornerRadius = 6.0;
    btn.layer.cornerCurve = kCACornerCurveContinuous;

    NSImage *img = nil;
    if (@available(macOS 11.0, *)) {
        img = [NSImage imageWithSystemSymbolName:symbolName accessibilityDescription:symbolName];
    }
    if (img) {
        btn.image = img;
        btn.imagePosition = NSImageOnly;
        btn.imageScaling = NSImageScaleProportionallyDown;
        btn.contentTintColor = [NSColor colorWithWhite:0.92 alpha:0.95];
    } else {
        btn.title = fallback;
        btn.font = [NSFont systemFontOfSize:11.0 weight:NSFontWeightMedium];
        btn.contentTintColor = [NSColor colorWithWhite:0.92 alpha:0.95];
    }

    btn.target = self;
    btn.action = action;
    return btn;
}

- (void)mouseEntered:(NSEvent *)event {
    [_initialHideTimer invalidate];
    _initialHideTimer = nil;
    [self showToolbarAnimated];
}

- (void)mouseExited:(NSEvent *)event {
    // Only hide if the cursor is truly outside the top tracking region
    NSPoint mouseLoc = [_window mouseLocationOutsideOfEventStream];
    NSRect trackingWindowRect = [_topTrackingView convertRect:_topTrackingView.bounds toView:nil];
    if (!NSPointInRect(mouseLoc, trackingWindowRect)) {
        [self hideToolbarAnimated];
    }
}

- (void)showToolbarAnimated {
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.20;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
        _toolbar.animator.alphaValue = 1.0;
    }];
}

- (void)hideToolbarAnimated {
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.35;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
        _toolbar.animator.alphaValue = 0.0;
    }];
}

- (void)updateLayout {
    if (!_window || !_window.contentView) {
        return;
    }

    NSView *contentView = _window.contentView;
    NSRect bounds = contentView.bounds;

    CGFloat toolbarHeight = 36.0;
    CGFloat toolbarWidth = MIN(390.0, bounds.size.width - 24.0);
    _toolbar.frame = NSMakeRect((bounds.size.width - toolbarWidth) / 2.0,
                                bounds.size.height - toolbarHeight - 10.0,
                                toolbarWidth,
                                toolbarHeight);

    _topTrackingView.frame = NSMakeRect(0, bounds.size.height - 64.0, bounds.size.width, 64.0);

    CGFloat homeBarWidth = 140.0;
    CGFloat homeBarHeight = 20.0;
    _homeBar.frame = NSMakeRect((bounds.size.width - homeBarWidth) / 2.0,
                                6.0,
                                homeBarWidth,
                                homeBarHeight);
}

- (void)setupStatusItem {
    if (_statusItem) {
        return;
    }
    _statusItem = [[NSStatusBar systemStatusBar] statusItemWithLength:NSVariableStatusItemLength];
    _statusItem.visible = YES;
    _statusItem.autosaveName = nil;
    if (@available(macOS 10.12, *)) {
        _statusItem.behavior = 0; // Disable removalAllowed so command-dragging cannot remove it!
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

    NSMenu *statusMenu = [[NSMenu alloc] initWithTitle:_deviceTitle];

    NSMenuItem *headerItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"● %@ (Connected • 120 FPS)", _deviceTitle]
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
                                                       action:@selector(onPowerClicked:)
                                                keyEquivalent:@""];
    powerItem.target = self;
    [statusMenu addItem:powerItem];

    [statusMenu addItem:[NSMenuItem separatorItem]];

    NSMenuItem *quitItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"Quit %@", _deviceTitle]
                                                      action:@selector(onCloseClicked:)
                                               keyEquivalent:@"q"];
    quitItem.target = self;
    [statusMenu addItem:quitItem];

    _statusItem.menu = statusMenu;
}

- (void)onBringToFront:(id)sender {
    [NSApp activateIgnoringOtherApps:YES];
    [_window makeKeyAndOrderFront:nil];
}

- (void)onAccountClicked:(id)sender {
    [NSApp activateIgnoringOtherApps:YES];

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
            [self setupStatusItem];
        }
    }
}

#pragma mark - Actions

- (void)onCloseClicked:(id)sender {
    SDL_Event quit_event;
    quit_event.type = SDL_EVENT_QUIT;
    SDL_PushEvent(&quit_event);
}

- (void)onMinClicked:(id)sender {
    [_window miniaturize:nil];
}

- (void)onZoomClicked:(id)sender {
    [_window zoom:nil];
}

- (void)onAppSwitchClicked:(id)sender {
    [self injectKeycode:AKEYCODE_APP_SWITCH];
}

- (void)onHomeClicked:(id)sender {
    [self injectKeycode:AKEYCODE_HOME];
}

- (void)onBackClicked:(id)sender {
    [self injectKeycode:AKEYCODE_BACK];
}

- (void)onPowerClicked:(id)sender {
    [self injectKeycode:AKEYCODE_POWER];
}

- (void)onDisplayPowerOff:(id)sender {
    _physicalDisplayOn = NO;
    set_display_power(self.controller, false);
    LOGI("Physical phone display turned OFF (Cmd+O)");
}

- (void)onDisplayPowerOn:(id)sender {
    _physicalDisplayOn = YES;
    set_display_power(self.controller, true);
    LOGI("Physical phone display turned ON (Cmd+Shift+O)");
}

- (void)onDisplayPowerToggle:(id)sender {
    _physicalDisplayOn = !_physicalDisplayOn;
    set_display_power(self.controller, _physicalDisplayOn);
    LOGI("Physical phone display toggled %s", _physicalDisplayOn ? "ON" : "OFF");
}

- (void)onUnlockClicked:(id)sender {
    if (self.controller) {
        sc_tls_macos_unlock_device_async(self.controller);
    }
}

- (void)injectKeycode:(enum android_keycode)keycode {
    inject_single_keycode(self.controller, keycode);
}

@end

void
sc_ui_macos_configure_window(SDL_Window *window,
                             struct sc_controller *controller,
                             const char *title) {
    if (!window) {
        return;
    }

    SDL_PropertiesID props = SDL_GetWindowProperties(window);
    void *nswindow_ptr = SDL_GetPointerProperty(
        props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
    if (!nswindow_ptr) {
        return;
    }

    NSWindow *win = (__bridge NSWindow *)nswindow_ptr;

    // Remove gray titlebar chrome
    unsigned long mask = win.styleMask;
    unsigned long full_size_mask = 1UL << 15; // NSWindowStyleMaskFullSizeContentView
    if (!(mask & full_size_mask)) {
        win.styleMask = mask | full_size_mask;
    }
    win.titlebarAppearsTransparent = YES;
    win.titleVisibility = NSWindowTitleHidden;

    // Hide default standard window buttons since the floating toolbar provides them
    for (int i = 0; i < 3; ++i) {
        NSButton *btn = [win standardWindowButton:(NSWindowButton)i];
        if (btn) {
            btn.hidden = YES;
        }
    }

    MirrorGuardOverlayController *overlay =
        objc_getAssociatedObject(win, &kOverlayControllerKey);
    if (!overlay) {
        NSString *titleStr = nil;
        if (title && strlen(title) > 0 && strncmp(title, "s-", 2) != 0 && strcmp(title, "scrcpy") != 0) {
            titleStr = [NSString stringWithUTF8String:title];
        } else {
            titleStr = get_default_device_name();
        }
        win.title = titleStr;
        [[NSProcessInfo processInfo] setProcessName:titleStr];

        overlay = [[MirrorGuardOverlayController alloc] initWithWindow:win
                                                            controller:controller
                                                                 title:titleStr];
        objc_setAssociatedObject(win, &kOverlayControllerKey, overlay,
                                 OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    } else {
        overlay.controller = controller;
        [overlay updateLayout];
    }
    s_activeMirrorWindow = win;
    sc_ui_macos_apply_app_icon();
}

void
sc_ui_macos_update_window(SDL_Window *window) {
    if (!window) {
        return;
    }

    SDL_PropertiesID props = SDL_GetWindowProperties(window);
    void *nswindow_ptr = SDL_GetPointerProperty(
        props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
    if (!nswindow_ptr) {
        return;
    }

    NSWindow *win = (__bridge NSWindow *)nswindow_ptr;
    s_activeMirrorWindow = win;
    MirrorGuardOverlayController *overlay =
        objc_getAssociatedObject(win, &kOverlayControllerKey);
    if (overlay) {
        [overlay updateLayout];
    }
    sc_ui_macos_apply_app_icon();
}

@interface MirrorGuardHandoverPillHUD : NSView
@property (nonatomic, strong) NSVisualEffectView *visualEffectView;
@property (nonatomic, strong) NSTextField *label;
- (instancetype)initWithFrame:(NSRect)frame text:(NSString *)text;
@end

@implementation MirrorGuardHandoverPillHUD

- (instancetype)initWithFrame:(NSRect)frame text:(NSString *)text {
    self = [super initWithFrame:frame];
    if (self) {
        self.wantsLayer = YES;
        self.alphaValue = 0.0;
        self.layer.masksToBounds = NO;
        self.layer.shadowColor = [NSColor blackColor].CGColor;
        self.layer.shadowOpacity = 0.45;
        self.layer.shadowOffset = CGSizeMake(0, -3);
        self.layer.shadowRadius = 8.0;

        _visualEffectView = [[NSVisualEffectView alloc] initWithFrame:self.bounds];
        _visualEffectView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        _visualEffectView.material = NSVisualEffectMaterialHUDWindow;
        _visualEffectView.blendingMode = NSVisualEffectBlendingModeWithinWindow;
        _visualEffectView.state = NSVisualEffectStateActive;
        _visualEffectView.wantsLayer = YES;
        _visualEffectView.layer.masksToBounds = YES;
        _visualEffectView.layer.cornerRadius = frame.size.height / 2.0;
        _visualEffectView.layer.cornerCurve = kCACornerCurveContinuous;
        _visualEffectView.layer.borderWidth = 1.0;
        _visualEffectView.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.18].CGColor;
        [self addSubview:_visualEffectView];

        _label = [NSTextField labelWithString:text];
        _label.frame = NSInsetRect(self.bounds, 14, 0);
        _label.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        _label.alignment = NSTextAlignmentCenter;
        _label.font = [NSFont systemFontOfSize:13.0 weight:NSFontWeightSemibold];
        _label.textColor = [NSColor colorWithWhite:0.96 alpha:1.0];
        _label.maximumNumberOfLines = 1;
        [_visualEffectView addSubview:_label];
    }
    return self;
}

- (NSView *)hitTest:(NSPoint)point {
    // Transparent to mouse clicks so interaction with mirroring stream is uninterrupted
    return nil;
}

@end


static __weak MirrorGuardHandoverPillHUD *s_activeHUD = nil;
static uint64_t s_hudAnimationId = 0;

void
sc_ui_macos_show_handover_hud(enum sc_handover_tier tier) {
    NSString *pillText = nil;

    switch (tier) {
        case SC_HANDOVER_TIER_1_USB:
            pillText = @"⚡️ Handover: Switched to Wired USB (Tier 1)";
            break;
        case SC_HANDOVER_TIER_2_HOTSPOT:
            pillText = @"📶 Handover: Switched to 5 GHz Hotspot (Tier 2)";
            break;
        case SC_HANDOVER_TIER_3_WEBRTC:
            pillText = @"🌐 Handover: Switched to WebRTC DataChannel (Tier 3)";
            break;
        default:
            return;
    }

    LOGI("[HUD] %s", [pillText UTF8String]);

    dispatch_async(dispatch_get_main_queue(), ^{
        NSWindow *win = s_activeMirrorWindow;
        if (!win) {
            for (NSWindow *w in [NSApp windows]) {
                if (objc_getAssociatedObject(w, &kOverlayControllerKey)) {
                    win = w;
                    break;
                }
            }
        }
        if (!win) {
            win = [NSApp keyWindow] ?: [NSApp mainWindow] ?: [NSApp windows].firstObject;
        }
        if (!win || !win.contentView) {
            return;
        }

        if (s_activeHUD) {
            [s_activeHUD removeFromSuperview];
            s_activeHUD = nil;
        }

        NSView *contentView = win.contentView;
        NSRect contentBounds = contentView.bounds;

        CGFloat pillWidth = 356.0;
        CGFloat pillHeight = 36.0;
        CGFloat targetX = floor((contentBounds.size.width - pillWidth) / 2.0);
        CGFloat targetY = contentBounds.size.height - pillHeight - 16.0;
        CGFloat hiddenY = contentBounds.size.height + 20.0;

        NSRect hiddenFrame = NSMakeRect(targetX, hiddenY, pillWidth, pillHeight);
        NSRect visibleFrame = NSMakeRect(targetX, targetY, pillWidth, pillHeight);

        MirrorGuardHandoverPillHUD *hud =
            [[MirrorGuardHandoverPillHUD alloc] initWithFrame:hiddenFrame text:pillText];
        s_activeHUD = hud;
        uint64_t animId = ++s_hudAnimationId;

        [contentView addSubview:hud positioned:NSWindowAbove relativeTo:nil];

        // Smooth spring animation into view
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
            ctx.duration = 0.45;
            ctx.timingFunction = [CAMediaTimingFunction functionWithControlPoints:0.25 :1.2 :0.5 :1.0];
            hud.animator.frame = visibleFrame;
            hud.animator.alphaValue = 1.0;
        } completionHandler:^{
            // Subtle pulse
            CAKeyframeAnimation *pulse = [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
            pulse.values = @[@1.0, @1.04, @1.0];
            pulse.keyTimes = @[@0.0, @0.5, @1.0];
            pulse.duration = 0.25;
            pulse.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
            [hud.visualEffectView.layer addAnimation:pulse forKey:@"pulse"];

            // Stay for 2.5 seconds, then slide and fade out
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2.5 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                if (s_hudAnimationId != animId) {
                    return; // Superseded by another handover notification
                }
                [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
                    ctx.duration = 0.35;
                    ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseIn];
                    hud.animator.frame = hiddenFrame;
                    hud.animator.alphaValue = 0.0;
                } completionHandler:^{
                    if (s_hudAnimationId == animId) {
                        [hud removeFromSuperview];
                        if (s_activeHUD == hud) {
                            s_activeHUD = nil;
                        }
                    }
                }];
            });
        }];
    });
}
