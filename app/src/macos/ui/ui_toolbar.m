#import "ui_toolbar.h"
#import "ui_spring.h"
#import "ui_haptics.h"
#import <QuartzCore/QuartzCore.h>

@interface MirrorGuardSpringButton : NSButton
@end

@implementation MirrorGuardSpringButton

- (void)ensureCenteredAnchorPoint {
    if (!self.layer) {
        return;
    }
    CGPoint targetAnchor = CGPointMake(0.5, 0.5);
    if (!CGPointEqualToPoint(self.layer.anchorPoint, targetAnchor)) {
        NSRect frame = self.frame;
        self.layer.anchorPoint = targetAnchor;
        self.layer.position = CGPointMake(NSMidX(frame), NSMidY(frame));
    }
}

- (void)mouseDown:(NSEvent *)event {
    (void)event;
    if (!self.enabled) {
        return;
    }
    [self ensureCenteredAnchorPoint];
    sc_spring_animate_layer(self.layer, @"transform.scale", @0.90, ScSpringPresetMicroPress, nil);
    ui_haptics_play_tap();

    BOOL inside = YES;
    while (YES) {
        NSEvent *next = [self.window nextEventMatchingMask:(NSEventMaskLeftMouseDragged | NSEventMaskLeftMouseUp)];
        if (!next) {
            break;
        }
        NSPoint pt = [self convertPoint:next.locationInWindow fromView:nil];
        inside = NSPointInRect(pt, self.bounds);
        if (next.type == NSEventTypeLeftMouseUp) {
            break;
        }
    }

    sc_spring_animate_layer(self.layer, @"transform.scale", @1.0, ScSpringPresetDefault, nil);
    if (inside && self.action) {
        [NSApp sendAction:self.action to:self.target from:self];
    }
}

@end

@implementation MirrorGuardDraggableToolbar
- (void)mouseDown:(NSEvent *)event {
    [self.window performWindowDragWithEvent:event];
}
@end

@implementation MirrorGuardToolbarController {
    NSTimer *_initialHideTimer;
    NSTextField *_titleLabel;
    NSButton *_closeBtn;
    NSButton *_minBtn;
    NSButton *_zoomBtn;

    MirrorGuardSpringButton *_appLauncherBtn;
    MirrorGuardSpringButton *_appSwitchBtn;
    MirrorGuardSpringButton *_homeBtn;
    MirrorGuardSpringButton *_backBtn;
    MirrorGuardSpringButton *_screenshotBtn;
    MirrorGuardSpringButton *_recordBtn;
    MirrorGuardSpringButton *_muteBtn;
    MirrorGuardSpringButton *_pipBtn;
    MirrorGuardSpringButton *_unlockBtn;
    MirrorGuardSpringButton *_powerBtn;
    MirrorGuardSpringButton *_overflowBtn;

    NSArray<MirrorGuardSpringButton *> *_fullModeButtons;
    BOOL _isVisible;
}

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle {
    self = [super init];
    if (self) {
        _window = window;
        _deviceTitle = [deviceTitle copy];
        _isVisible = YES;
        [self setupViews];
    }
    return self;
}

- (void)dealloc {
    [self invalidateTimer];
    _onClose = nil;
    _onMinimize = nil;
    _onZoom = nil;
    _onDisplayPowerToggle = nil;
    _onUnlock = nil;
    _onBack = nil;
    _onHome = nil;
    _onAppSwitch = nil;
    _onMuteToggle = nil;
    _onScreenshot = nil;
    _onRecordToggle = nil;
    _onPiPToggle = nil;
    _onAppLauncher = nil;
}

- (void)invalidateTimer {
    if (_initialHideTimer) {
        [_initialHideTimer invalidate];
        _initialHideTimer = nil;
    }
}

- (void)setupViews {
    if (!_window || !_window.contentView) {
        return;
    }

    NSView *contentView = _window.contentView;
    NSRect contentBounds = contentView.bounds;

    CGFloat toolbarHeight = 36.0;
    CGFloat toolbarWidth = MIN(500.0, MAX(180.0, contentBounds.size.width - 24.0));
    NSRect toolbarFrame = NSMakeRect((contentBounds.size.width - toolbarWidth) / 2.0,
                                     contentBounds.size.height - toolbarHeight - 10.0,
                                     toolbarWidth,
                                     toolbarHeight);

    _toolbar = [[MirrorGuardDraggableToolbar alloc] initWithFrame:toolbarFrame];
    _toolbar.material = sc_prefers_reduced_transparency()
                            ? NSVisualEffectMaterialWindowBackground
                            : NSVisualEffectMaterialHUDWindow;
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
    [self updateLayoutWithBounds:contentBounds];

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

    _toolbar.layer.opacity = 1.0f;
    __weak MirrorGuardToolbarController *weakSelf = self;
    _initialHideTimer = [NSTimer scheduledTimerWithTimeInterval:2.2
                                                        repeats:NO
                                                          block:^(NSTimer * _Nonnull timer) {
        (void)timer;
        MirrorGuardToolbarController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf hideToolbarAnimated];
        }
    }];
}

- (void)populateToolbarControls {
    CGFloat btnSize = 12.0;
    CGFloat spacing = 6.0;
    CGFloat startX = 14.0;
    CGFloat btnY = (_toolbar.bounds.size.height - btnSize) / 2.0;

    _closeBtn = [self createCircleButtonWithFrame:NSMakeRect(startX, btnY, btnSize, btnSize)
                                            color:[NSColor colorWithSRGBRed:1.0 green:0.37 blue:0.34 alpha:1.0]
                                           action:@selector(onCloseClicked:)];
    [_toolbar addSubview:_closeBtn];

    _minBtn = [self createCircleButtonWithFrame:NSMakeRect(startX + btnSize + spacing, btnY, btnSize, btnSize)
                                          color:[NSColor colorWithSRGBRed:1.0 green:0.74 blue:0.18 alpha:1.0]
                                         action:@selector(onMinClicked:)];
    [_toolbar addSubview:_minBtn];

    _zoomBtn = [self createCircleButtonWithFrame:NSMakeRect(startX + (btnSize + spacing) * 2, btnY, btnSize, btnSize)
                                           color:[NSColor colorWithSRGBRed:0.15 green:0.79 blue:0.25 alpha:1.0]
                                          action:@selector(onZoomClicked:)];
    [_toolbar addSubview:_zoomBtn];

    _titleLabel = [NSTextField labelWithString:_deviceTitle ?: @"Device"];
    _titleLabel.font = [NSFont systemFontOfSize:11.5 weight:NSFontWeightSemibold];
    _titleLabel.textColor = [NSColor colorWithWhite:0.92 alpha:1.0];
    _titleLabel.alignment = NSTextAlignmentCenter;
    _titleLabel.lineBreakMode = NSLineBreakByTruncatingTail;
    [_toolbar addSubview:_titleLabel];

    _appLauncherBtn = [self createActionButtonWithIcon:@"square.grid.2x2" fallback:@"Apps" action:@selector(onAppLauncherClicked:)];
    _appLauncherBtn.toolTip = @"App Launcher (⌘K)";

    _appSwitchBtn = [self createActionButtonWithIcon:@"square.on.square" fallback:@"=" action:@selector(onAppSwitchClicked:)];
    _appSwitchBtn.toolTip = @"App Switcher (⇧⌘A)";

    _homeBtn = [self createActionButtonWithIcon:@"circle" fallback:@"O" action:@selector(onHomeClicked:)];
    _homeBtn.toolTip = @"Home (⇧⌘H)";

    _backBtn = [self createActionButtonWithIcon:@"chevron.backward" fallback:@"<" action:@selector(onBackClicked:)];
    _backBtn.toolTip = @"Back (⌘[)";

    _screenshotBtn = [self createActionButtonWithIcon:@"camera" fallback:@"S" action:@selector(onScreenshotClicked:)];
    _screenshotBtn.toolTip = @"Take Screenshot (⌘S)";

    _recordBtn = [self createActionButtonWithIcon:@"record.circle" fallback:@"R" action:@selector(onRecordClicked:)];
    _recordBtn.toolTip = @"Record Screen (⇧⌘R)";

    _muteBtn = [self createActionButtonWithIcon:@"speaker.wave.2.fill" fallback:@"M" action:@selector(onMuteClicked:)];
    _muteBtn.toolTip = @"Mute Audio (⌥⌘M)";

    _pipBtn = [self createActionButtonWithIcon:@"pip.enter" fallback:@"PiP" action:@selector(onPiPClicked:)];
    _pipBtn.toolTip = @"Floating PiP (⇧⌘P)";

    _unlockBtn = [self createActionButtonWithIcon:@"touchid" fallback:@"U" action:@selector(onUnlockActionClicked:)];
    _unlockBtn.toolTip = @"Unlock Phone with Touch ID (⌘U)";

    _powerBtn = [self createActionButtonWithIcon:@"display" fallback:@"P" action:@selector(onDisplayPowerToggleClicked:)];
    _powerBtn.toolTip = @"Turn Phone Display Off/On (⌘O / ⇧⌘O)";

    _overflowBtn = [self createActionButtonWithIcon:@"ellipsis.circle" fallback:@"•••" action:@selector(onOverflowClicked:)];
    _overflowBtn.toolTip = @"More Actions";

    _fullModeButtons = @[
        _appLauncherBtn, _appSwitchBtn, _homeBtn, _backBtn,
        _screenshotBtn, _recordBtn, _muteBtn, _pipBtn, _unlockBtn, _powerBtn
    ];

    for (MirrorGuardSpringButton *btn in _fullModeButtons) {
        [_toolbar addSubview:btn];
    }
    [_toolbar addSubview:_overflowBtn];
}

- (NSButton *)createCircleButtonWithFrame:(NSRect)frame
                                    color:(NSColor *)color
                                   action:(SEL)action {
    MirrorGuardSpringButton *btn = [[MirrorGuardSpringButton alloc] initWithFrame:frame];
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

- (MirrorGuardSpringButton *)createActionButtonWithIcon:(NSString *)symbolName
                                               fallback:(NSString *)fallback
                                                 action:(SEL)action {
    MirrorGuardSpringButton *btn = [[MirrorGuardSpringButton alloc] initWithFrame:NSMakeRect(0, 0, 22.0, 22.0)];
    btn.bordered = NO;
    btn.wantsLayer = YES;
    btn.layer.cornerRadius = 6.0;
    btn.layer.cornerCurve = kCACornerCurveContinuous;

    [self applySymbol:symbolName fallback:fallback toButton:btn tint:[NSColor colorWithWhite:0.92 alpha:0.95]];

    btn.target = self;
    btn.action = action;
    return btn;
}

- (void)applySymbol:(NSString *)symbolName
           fallback:(NSString *)fallback
           toButton:(NSButton *)btn
               tint:(NSColor *)tint {
    NSImage *img = nil;
    if (@available(macOS 11.0, *)) {
        img = [NSImage imageWithSystemSymbolName:symbolName accessibilityDescription:symbolName];
    }
    if (img) {
        btn.image = img;
        btn.imagePosition = NSImageOnly;
        btn.imageScaling = NSImageScaleProportionallyDown;
        btn.contentTintColor = tint;
    } else {
        btn.title = fallback;
        btn.font = [NSFont systemFontOfSize:11.0 weight:NSFontWeightMedium];
        btn.contentTintColor = tint;
    }
}

- (void)setMuted:(BOOL)muted {
    _isMuted = muted;
    NSString *sym = muted ? @"speaker.slash.fill" : @"speaker.wave.2.fill";
    NSColor *tint = muted ? [NSColor systemOrangeColor] : [NSColor colorWithWhite:0.92 alpha:0.95];
    [self applySymbol:sym fallback:(muted ? @"X" : @"M") toButton:_muteBtn tint:tint];
    _muteBtn.toolTip = muted ? @"Unmute Audio (⌥⌘M)" : @"Mute Audio (⌥⌘M)";
}

- (void)setRecording:(BOOL)recording {
    _isRecording = recording;
    NSString *sym = recording ? @"stop.circle.fill" : @"record.circle";
    NSColor *tint = recording ? [NSColor systemRedColor] : [NSColor colorWithWhite:0.92 alpha:0.95];
    [self applySymbol:sym fallback:(recording ? @"[]" : @"R") toButton:_recordBtn tint:tint];
    _recordBtn.toolTip = recording ? @"Stop Recording (⇧⌘R)" : @"Record Screen (⇧⌘R)";
}

- (void)setPiP:(BOOL)pip {
    _isPiP = pip;
    NSString *sym = pip ? @"pip.exit" : @"pip.enter";
    NSColor *tint = pip ? [NSColor systemBlueColor] : [NSColor colorWithWhite:0.92 alpha:0.95];
    [self applySymbol:sym fallback:@"PiP" toButton:_pipBtn tint:tint];
    _pipBtn.toolTip = pip ? @"Exit Floating PiP (⇧⌘P)" : @"Floating PiP (⇧⌘P)";
}

- (void)mouseEntered:(NSEvent *)event {
    (void)event;
    [self invalidateTimer];
    [self showToolbarAnimated];
}

- (void)mouseExited:(NSEvent *)event {
    (void)event;
    if (!_window || !_topTrackingView) {
        return;
    }
    NSPoint mouseLoc = [_window mouseLocationOutsideOfEventStream];
    NSRect trackingWindowRect = [_topTrackingView convertRect:_topTrackingView.bounds toView:nil];
    if (!NSPointInRect(mouseLoc, trackingWindowRect)) {
        [self hideToolbarAnimated];
    }
}

- (void)showToolbarAnimated {
    if (_isVisible && _toolbar.layer.opacity >= 0.99f) {
        return;
    }
    _isVisible = YES;
    _toolbar.hidden = NO;
    sc_spring_animate_layer(_toolbar.layer, @"opacity", @1.0, ScSpringPresetDefault, nil);
    sc_spring_animate_layer(_toolbar.layer, @"transform.scale", @1.0, ScSpringPresetDefault, nil);
}

- (void)hideToolbarAnimated {
    _isVisible = NO;
    __weak MirrorGuardDraggableToolbar *weakToolbar = _toolbar;
    sc_spring_animate_layer(_toolbar.layer, @"opacity", @0.0, ScSpringPresetDefault, ^(BOOL finished) {
        (void)finished;
        MirrorGuardDraggableToolbar *strongToolbar = weakToolbar;
        if (strongToolbar && !self->_isVisible) {
            strongToolbar.hidden = YES;
        }
    });
}

- (void)updateLayoutWithBounds:(NSRect)bounds {
    CGFloat toolbarHeight = 36.0;
    BOOL narrowMode = (bounds.size.width < 420.0);
    CGFloat maxToolbarWidth = narrowMode ? 240.0 : 500.0;
    CGFloat toolbarWidth = MIN(maxToolbarWidth, MAX(170.0, bounds.size.width - 24.0));

    _toolbar.frame = NSMakeRect((bounds.size.width - toolbarWidth) / 2.0,
                                bounds.size.height - toolbarHeight - 10.0,
                                toolbarWidth,
                                toolbarHeight);

    _topTrackingView.frame = NSMakeRect(0, bounds.size.height - 64.0, bounds.size.width, 64.0);

    CGFloat btnSize = 12.0;
    CGFloat spacing = 6.0;
    CGFloat startX = 14.0;
    CGFloat btnY = (toolbarHeight - btnSize) / 2.0;
    _closeBtn.frame = NSMakeRect(startX, btnY, btnSize, btnSize);
    _minBtn.frame = NSMakeRect(startX + btnSize + spacing, btnY, btnSize, btnSize);
    _zoomBtn.frame = NSMakeRect(startX + (btnSize + spacing) * 2, btnY, btnSize, btnSize);

    CGFloat leftReserved = startX + (btnSize + spacing) * 3 + 8.0;
    CGFloat actionBtnSize = 22.0;
    CGFloat actionSpacing = 4.0;
    CGFloat rightEdge = toolbarWidth - 10.0;

    if (narrowMode) {
        for (MirrorGuardSpringButton *btn in _fullModeButtons) {
            btn.hidden = (btn != _pipBtn);
        }
        _overflowBtn.hidden = NO;

        CGFloat actionY = (toolbarHeight - actionBtnSize) / 2.0;
        _overflowBtn.frame = NSMakeRect(rightEdge - actionBtnSize, actionY, actionBtnSize, actionBtnSize);
        rightEdge -= (actionBtnSize + actionSpacing);

        _pipBtn.frame = NSMakeRect(rightEdge - actionBtnSize, actionY, actionBtnSize, actionBtnSize);
        rightEdge -= (actionBtnSize + 6.0);
    } else {
        _overflowBtn.hidden = YES;
        CGFloat actionY = (toolbarHeight - actionBtnSize) / 2.0;
        // Layout from right to left
        NSArray<MirrorGuardSpringButton *> *rightToLeft = @[
            _powerBtn, _unlockBtn, _pipBtn, _muteBtn, _recordBtn,
            _screenshotBtn, _backBtn, _homeBtn, _appSwitchBtn, _appLauncherBtn
        ];
        for (MirrorGuardSpringButton *btn in rightToLeft) {
            btn.hidden = NO;
            btn.frame = NSMakeRect(rightEdge - actionBtnSize, actionY, actionBtnSize, actionBtnSize);
            rightEdge -= (actionBtnSize + actionSpacing);
        }
        rightEdge -= 4.0;
    }

    CGFloat titleWidth = MAX(0.0, rightEdge - leftReserved);
    _titleLabel.hidden = (titleWidth < 36.0);
    _titleLabel.frame = NSMakeRect(leftReserved, (toolbarHeight - 18.0) / 2.0, titleWidth, 18.0);
}

#pragma mark - Overflow Menu

- (void)onOverflowClicked:(id)sender {
    (void)sender;
    NSMenu *menu = [[NSMenu alloc] initWithTitle:@"Actions"];
    [self addMenuItem:@"App Launcher (⌘K)" action:@selector(onAppLauncherClicked:) toMenu:menu];
    [self addMenuItem:@"Take Screenshot (⌘S)" action:@selector(onScreenshotClicked:) toMenu:menu];
    [self addMenuItem:(_isRecording ? @"Stop Recording (⇧⌘R)" : @"Record Screen (⇧⌘R)") action:@selector(onRecordClicked:) toMenu:menu];
    [self addMenuItem:(_isMuted ? @"Unmute Audio (⌥⌘M)" : @"Mute Audio (⌥⌘M)") action:@selector(onMuteClicked:) toMenu:menu];
    [menu addItem:[NSMenuItem separatorItem]];
    [self addMenuItem:@"Back (⌘[)" action:@selector(onBackClicked:) toMenu:menu];
    [self addMenuItem:@"Home (⇧⌘H)" action:@selector(onHomeClicked:) toMenu:menu];
    [self addMenuItem:@"App Switcher (⇧⌘A)" action:@selector(onAppSwitchClicked:) toMenu:menu];
    [menu addItem:[NSMenuItem separatorItem]];
    [self addMenuItem:@"Unlock with Touch ID (⌘U)" action:@selector(onUnlockActionClicked:) toMenu:menu];
    [self addMenuItem:@"Turn Phone Display Off/On (⌘O)" action:@selector(onDisplayPowerToggleClicked:) toMenu:menu];

    NSPoint loc = NSMakePoint(0, _overflowBtn.bounds.size.height + 4.0);
    [menu popUpMenuPositioningItem:nil atLocation:loc inView:_overflowBtn];
}

- (void)addMenuItem:(NSString *)title action:(SEL)action toMenu:(NSMenu *)menu {
    NSMenuItem *item = [[NSMenuItem alloc] initWithTitle:title action:action keyEquivalent:@""];
    item.target = self;
    [menu addItem:item];
}

#pragma mark - Button Actions

- (void)onCloseClicked:(id)sender { (void)sender; if (self.onClose) self.onClose(); }
- (void)onMinClicked:(id)sender { (void)sender; if (self.onMinimize) self.onMinimize(); }
- (void)onZoomClicked:(id)sender { (void)sender; if (self.onZoom) self.onZoom(); }
- (void)onDisplayPowerToggleClicked:(id)sender { (void)sender; if (self.onDisplayPowerToggle) self.onDisplayPowerToggle(); }
- (void)onUnlockActionClicked:(id)sender { (void)sender; if (self.onUnlock) self.onUnlock(); }
- (void)onBackClicked:(id)sender { (void)sender; if (self.onBack) self.onBack(); }
- (void)onHomeClicked:(id)sender { (void)sender; if (self.onHome) self.onHome(); }
- (void)onAppSwitchClicked:(id)sender { (void)sender; if (self.onAppSwitch) self.onAppSwitch(); }
- (void)onMuteClicked:(id)sender { (void)sender; if (self.onMuteToggle) self.onMuteToggle(); }
- (void)onScreenshotClicked:(id)sender { (void)sender; if (self.onScreenshot) self.onScreenshot(); }
- (void)onRecordClicked:(id)sender { (void)sender; if (self.onRecordToggle) self.onRecordToggle(); }
- (void)onPiPClicked:(id)sender { (void)sender; if (self.onPiPToggle) self.onPiPToggle(); }
- (void)onAppLauncherClicked:(id)sender { (void)sender; if (self.onAppLauncher) self.onAppLauncher(); }

@end
