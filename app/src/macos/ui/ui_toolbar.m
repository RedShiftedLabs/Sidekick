#import "ui_toolbar.h"
#import <QuartzCore/QuartzCore.h>

@implementation MirrorGuardDraggableToolbar
- (void)mouseDown:(NSEvent *)event {
    [self.window performWindowDragWithEvent:event];
}
@end

@implementation MirrorGuardToolbarController {
    NSTimer *_initialHideTimer;
}

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle {
    self = [super init];
    if (self) {
        _window = window;
        _deviceTitle = [deviceTitle copy];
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

    // Tracking view covers top 64pt of window to reveal toolbar on hover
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

    // Start with toolbar visible for 2.2 seconds, then smoothly hide unless hovered
    _toolbar.alphaValue = 1.0;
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

    // Center: Device Name & Title Label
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
                                                   action:@selector(onDisplayPowerToggleClicked:)];
    powerBtn.toolTip = @"Toggle Physical Phone Screen Off/On (Cmd+O / Cmd+Shift+O)";
    [_toolbar addSubview:powerBtn];
    rightEdge -= (actionBtnSize + actionSpacing);

    // Unlock with Touch ID
    NSButton *unlockBtn = [self createActionButtonWithIcon:@"touchid"
                                                  fallback:@"U"
                                                     frame:NSMakeRect(rightEdge - actionBtnSize,
                                                                      (_toolbar.bounds.size.height - actionBtnSize) / 2.0,
                                                                      actionBtnSize, actionBtnSize)
                                                    action:@selector(onUnlockActionClicked:)];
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
    (void)event;
    [self invalidateTimer];
    [self showToolbarAnimated];
}

- (void)mouseExited:(NSEvent *)event {
    (void)event;
    // Only hide if the cursor is truly outside the top tracking region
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
    __weak MirrorGuardDraggableToolbar *weakToolbar = _toolbar;
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.20;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
        weakToolbar.animator.alphaValue = 1.0;
    }];
}

- (void)hideToolbarAnimated {
    __weak MirrorGuardDraggableToolbar *weakToolbar = _toolbar;
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.35;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
        weakToolbar.animator.alphaValue = 0.0;
    }];
}

- (void)updateLayoutWithBounds:(NSRect)bounds {
    CGFloat toolbarHeight = 36.0;
    CGFloat toolbarWidth = MIN(390.0, bounds.size.width - 24.0);
    _toolbar.frame = NSMakeRect((bounds.size.width - toolbarWidth) / 2.0,
                                bounds.size.height - toolbarHeight - 10.0,
                                toolbarWidth,
                                toolbarHeight);

    _topTrackingView.frame = NSMakeRect(0, bounds.size.height - 64.0, bounds.size.width, 64.0);
}

#pragma mark - Button Actions

- (void)onCloseClicked:(id)sender {
    (void)sender;
    if (self.onClose) {
        self.onClose();
    }
}

- (void)onMinClicked:(id)sender {
    (void)sender;
    if (self.onMinimize) {
        self.onMinimize();
    }
}

- (void)onZoomClicked:(id)sender {
    (void)sender;
    if (self.onZoom) {
        self.onZoom();
    }
}

- (void)onDisplayPowerToggleClicked:(id)sender {
    (void)sender;
    if (self.onDisplayPowerToggle) {
        self.onDisplayPowerToggle();
    }
}

- (void)onUnlockActionClicked:(id)sender {
    (void)sender;
    if (self.onUnlock) {
        self.onUnlock();
    }
}

- (void)onBackClicked:(id)sender {
    (void)sender;
    if (self.onBack) {
        self.onBack();
    }
}

- (void)onHomeClicked:(id)sender {
    (void)sender;
    if (self.onHome) {
        self.onHome();
    }
}

- (void)onAppSwitchClicked:(id)sender {
    (void)sender;
    if (self.onAppSwitch) {
        self.onAppSwitch();
    }
}

@end
