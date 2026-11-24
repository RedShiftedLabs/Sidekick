#import "ui_macos.h"
#import "ui_internal.h"
#import "ui_toolbar.h"
#import "ui_hud.h"
#import "ui_status_item.h"
#import "ui_menu.h"
#import "ui_display_view.h"
#import "ui_input_bridge.h"

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "controller.h"
#include "control_msg.h"
#include "screen.h"
#pragma clang diagnostic pop

#include "macos/auth/tls_auth_macos.h"
#include "util/log.h"
#include "events.h"

static const char kOverlayControllerKey = 'c';
static __weak NSWindow *s_activeMirrorWindow = nil;
static MirrorDisplayView *s_activeDisplayView = nil;
static MirrorInputBridge *s_activeInputBridge = nil;
static BOOL s_nativeDisplayActive = NO;
static struct sc_screen *s_attachedScreen = NULL;

typedef NS_ENUM(NSInteger, ActiveEdgeGesture) {
    ActiveEdgeGestureNone = 0,
    ActiveEdgeGestureLeft,
    ActiveEdgeGestureRight,
    ActiveEdgeGestureTop,
};

@interface MirrorGuardEdgeIndicatorView : NSVisualEffectView
@property (nonatomic, assign) BOOL isLeftEdge;
@property (nonatomic, strong) NSImageView *chevronView;

- (instancetype)initWithEdge:(BOOL)isLeftEdge;
- (void)updateWithY:(CGFloat)centerY progress:(CGFloat)progress;
- (void)pulse;
- (void)dismissAnimated;
@end

@implementation MirrorGuardEdgeIndicatorView

- (instancetype)initWithEdge:(BOOL)isLeftEdge {
    self = [super initWithFrame:NSZeroRect];
    if (self) {
        _isLeftEdge = isLeftEdge;
        self.wantsLayer = YES;
        self.material = NSVisualEffectMaterialHUDWindow;
        self.blendingMode = NSVisualEffectBlendingModeWithinWindow;
        self.state = NSVisualEffectStateActive;
        self.layer.masksToBounds = YES;
        self.layer.cornerCurve = kCACornerCurveContinuous;
        self.layer.cornerRadius = 14.0;
        self.layer.borderWidth = 0.75;
        self.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.15].CGColor;
        self.layer.shadowColor = [NSColor whiteColor].CGColor;
        self.layer.shadowOffset = CGSizeZero;
        self.layer.shadowRadius = 8.0;
        self.layer.shadowOpacity = 0.0;
        self.alphaValue = 0.0;

        _chevronView = [[NSImageView alloc] initWithFrame:NSMakeRect(0, 0, 16, 16)];
        NSString *symbol = @"chevron.backward";
        if (@available(macOS 11.0, *)) {
            _chevronView.image = [NSImage imageWithSystemSymbolName:symbol accessibilityDescription:nil];
        }
        _chevronView.contentTintColor = [NSColor colorWithWhite:0.95 alpha:1.0];
        _chevronView.imageScaling = NSImageScaleProportionallyDown;
        [self addSubview:_chevronView];
    }
    return self;
}

- (NSView *)hitTest:(NSPoint)point {
    (void)point;
    return nil;
}

- (void)updateWithY:(CGFloat)centerY progress:(CGFloat)progress {
    if (!self.superview) {
        return;
    }
    CGFloat clampedProgress = MIN(1.0, MAX(0.0, progress));
    CGFloat indicatorHeight = 56.0;
    CGFloat maxExtension = 24.0;
    CGFloat width = 6.0 + clampedProgress * (maxExtension - 6.0);

    NSRect parentBounds = self.superview.bounds;
    CGFloat x = _isLeftEdge ? 0.0 : (parentBounds.size.width - width);
    CGFloat y = centerY - (indicatorHeight / 2.0);

    self.frame = NSMakeRect(x, y, width, indicatorHeight);
    self.layer.cornerRadius = width / 2.0;
    self.layer.shadowOpacity = 0.45 * clampedProgress;

    _chevronView.frame = NSMakeRect((width - 16.0) / 2.0, (indicatorHeight - 16.0) / 2.0, 16.0, 16.0);
    _chevronView.alphaValue = clampedProgress;
    self.alphaValue = clampedProgress;
}

- (void)pulse {
    CAKeyframeAnimation *pulse = [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
    pulse.values = @[@1.0, @1.22, @1.0];
    pulse.duration = 0.22;
    pulse.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
    [self.layer addAnimation:pulse forKey:@"pulse"];
}

- (void)dismissAnimated {
    __weak MirrorGuardEdgeIndicatorView *weakSelf = self;
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.18;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseIn];
        weakSelf.animator.alphaValue = 0.0;
    } completionHandler:^{
        MirrorGuardEdgeIndicatorView *strongSelf = weakSelf;
        if (strongSelf) {
            strongSelf.frame = NSZeroRect;
        }
    }];
}

@end

@interface MirrorGuardOverlayController : NSObject
@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) NSString *deviceTitle;

@property (nonatomic, strong) MirrorDisplayView *displayView;
@property (nonatomic, strong) MirrorInputBridge *inputBridge;

@property (nonatomic, strong) MirrorGuardToolbarController *toolbarController;
@property (nonatomic, strong) MirrorGuardStatusItemController *statusItemController;
@property (nonatomic, assign) BOOL physicalDisplayOn;

@property (nonatomic, strong) MirrorGuardEdgeIndicatorView *leftEdgeIndicator;
@property (nonatomic, strong) MirrorGuardEdgeIndicatorView *rightEdgeIndicator;
@property (nonatomic, strong) id gestureMonitor;

@property (nonatomic, assign) ActiveEdgeGesture activeEdgeGesture;
@property (nonatomic, assign) NSPoint gestureStartPoint;
@property (nonatomic, assign) BOOL gestureTriggered;
@property (nonatomic, assign) BOOL gestureTouchCancelled;

- (instancetype)initWithWindow:(NSWindow *)window
                    controller:(struct sc_controller *)controller
                         title:(NSString *)title;

- (void)updateLayout;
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
            _deviceTitle = [title copy];
        } else {
            _deviceTitle = get_default_device_name();
        }
        [self setupUI];
        [self setupGestures];
    }
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
    if (_gestureMonitor) {
        [NSEvent removeMonitor:_gestureMonitor];
        _gestureMonitor = nil;
    }
    [_statusItemController tearDown];
    if (s_activeDisplayView == _displayView) {
        s_activeDisplayView = nil;
    }
    if (s_activeInputBridge == _inputBridge) {
        s_activeInputBridge = nil;
    }
    if (_displayView) {
        [_displayView clearDisplay];
        [_displayView removeFromSuperview];
        _displayView = nil;
    }
    _inputBridge = nil;
    _toolbarController = nil;
    _statusItemController = nil;
    _leftEdgeIndicator = nil;
    _rightEdgeIndicator = nil;
    s_nativeDisplayActive = NO;
    s_attachedScreen = NULL;

    // Restore any hidden SDL views
    if (_window && _window.contentView) {
        for (NSView *sub in _window.contentView.subviews) {
            sub.hidden = NO;
        }
    }
}

- (void)handleWindowDidResignKey:(NSNotification *)notification {
    (void)notification;
    [_inputBridge cancelActiveTrackpadTouches];
}

- (void)setupUI {
    if (!_window || !_window.contentView) {
        return;
    }

    _window.title = _deviceTitle;
    [[NSProcessInfo processInfo] setProcessName:_deviceTitle];
    setup_app_menu(_deviceTitle, self);

    _statusItemController = [[MirrorGuardStatusItemController alloc] initWithWindow:_window
                                                                        deviceTitle:_deviceTitle];
    _statusItemController.physicalDisplayOn = _physicalDisplayOn;
    __weak MirrorGuardOverlayController *weakSelf = self;
    _statusItemController.onPowerClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onDisplayPowerToggle:nil];
        }
    };
    _statusItemController.onUnlockClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onUnlockClicked:nil];
        }
    };
    _statusItemController.onVolumeDownClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onVolumeDownClicked:nil];
        }
    };
    _statusItemController.onVolumeUpClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onVolumeUpClicked:nil];
        }
    };
    _statusItemController.onScreenshotClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onScreenshotClicked:nil];
        }
    };
    _statusItemController.onBackClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onBackClicked:nil];
        }
    };
    _statusItemController.onHomeClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onHomeClicked:nil];
        }
    };
    _statusItemController.onAppSwitchClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onAppSwitchClicked:nil];
        }
    };
    _statusItemController.onExpandNotificationsClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onExpandNotificationsClicked:nil];
        }
    };
    _statusItemController.onCloseClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onCloseClicked:nil];
        }
    };
    _statusItemController.onMinimizeClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf miniaturize:nil];
        }
    };
    _statusItemController.onToggleFullScreenClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf toggleFullScreen:nil];
        }
    };
    [_statusItemController setupStatusItem];

    apply_app_icon();

    // Edge-to-edge video with smoothly clipped continuous rounded corners (radius 24pt)
    NSView *contentView = _window.contentView;
    contentView.wantsLayer = YES;
    contentView.layer.masksToBounds = YES;
    contentView.layer.cornerRadius = 24.0;
    contentView.layer.cornerCurve = kCACornerCurveContinuous;
    contentView.layer.borderWidth = 1.0;
    contentView.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.15].CGColor;

    // Direct AVSampleBufferDisplayLayer video rendering & windowing view
    for (NSView *sub in contentView.subviews) {
        if ([sub isKindOfClass:[MirrorDisplayView class]]) {
            _displayView = (MirrorDisplayView *)sub;
            _inputBridge = _displayView.inputBridge;
            break;
        }
    }

    if (!_displayView) {
        _displayView = [[MirrorDisplayView alloc] initWithFrame:contentView.bounds];
        _displayView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        [contentView addSubview:_displayView positioned:NSWindowBelow relativeTo:nil];

        _inputBridge = [[MirrorInputBridge alloc] initWithDisplayView:_displayView
                                                         inputManager:(s_attachedScreen ? &s_attachedScreen->im : NULL)
                                                           controller:_controller
                                                               screen:s_attachedScreen];
        _displayView.inputBridge = _inputBridge;
    }

    s_activeDisplayView = _displayView;
    s_activeInputBridge = _inputBridge;
    s_nativeDisplayActive = YES;

    // Give display view first responder focus for native event forwarding
    [_window makeFirstResponder:_displayView];

    _window.opaque = NO;
    _window.backgroundColor = [NSColor clearColor];
    _window.hasShadow = YES;
    [_window invalidateShadow];
}

- (void)setupGestures {
    _leftEdgeIndicator = [[MirrorGuardEdgeIndicatorView alloc] initWithEdge:YES];
    _rightEdgeIndicator = [[MirrorGuardEdgeIndicatorView alloc] initWithEdge:NO];

    NSView *contentView = _window.contentView;
    [contentView addSubview:_leftEdgeIndicator positioned:NSWindowAbove relativeTo:nil];
    [contentView addSubview:_rightEdgeIndicator positioned:NSWindowAbove relativeTo:nil];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleWindowDidResignKey:)
                                                 name:NSWindowDidResignKeyNotification
                                               object:_window];

    __weak MirrorGuardOverlayController *weakSelf = self;
    _gestureMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:(NSEventMaskLeftMouseDown |
                                                                    NSEventMaskLeftMouseDragged |
                                                                    NSEventMaskLeftMouseUp)
                                                            handler:^NSEvent *(NSEvent *event) {
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (!strongSelf || event.window != strongSelf.window) {
            return event;
        }
        return [strongSelf processGestureEvent:event];
    }];
}

- (NSEvent *)processGestureEvent:(NSEvent *)event {
    NSView *contentView = _window.contentView;
    if (!contentView) {
        return event;
    }

    NSPoint loc = [contentView convertPoint:event.locationInWindow fromView:nil];
    NSRect bounds = contentView.bounds;

    switch (event.type) {
        case NSEventTypeLeftMouseDown: {
            CGFloat edgeMargin = 22.0;
            if (loc.x <= edgeMargin) {
                _activeEdgeGesture = ActiveEdgeGestureLeft;
                _gestureStartPoint = loc;
                _gestureTriggered = NO;
                _gestureTouchCancelled = NO;
            } else if (loc.x >= bounds.size.width - edgeMargin) {
                _activeEdgeGesture = ActiveEdgeGestureRight;
                _gestureStartPoint = loc;
                _gestureTriggered = NO;
                _gestureTouchCancelled = NO;
            } else if (loc.y >= bounds.size.height - edgeMargin) {
                _activeEdgeGesture = ActiveEdgeGestureTop;
                _gestureStartPoint = loc;
                _gestureTriggered = NO;
                _gestureTouchCancelled = NO;
            } else {
                _activeEdgeGesture = ActiveEdgeGestureNone;
            }
            return event;
        }

        case NSEventTypeLeftMouseDragged: {
            if (_activeEdgeGesture == ActiveEdgeGestureLeft) {
                CGFloat dx = loc.x - _gestureStartPoint.x;
                CGFloat dy = loc.y - _gestureStartPoint.y;

                // Abort edge gesture if vertical movement dominates so scrolling works near edge
                if (!_gestureTouchCancelled && fabs(dy) > fabs(dx) && fabs(dy) > 6.0) {
                    _activeEdgeGesture = ActiveEdgeGestureNone;
                    [_leftEdgeIndicator dismissAnimated];
                    return event;
                }

                if (dx > 4.0 && fabs(dx) >= fabs(dy)) {
                    if (!_gestureTouchCancelled && dx > 8.0) {
                        _gestureTouchCancelled = YES;
                        cancel_touch(self.controller);
                    }
                    CGFloat progress = MIN(1.0, dx / 40.0);
                    [_leftEdgeIndicator updateWithY:_gestureStartPoint.y progress:progress];
                    if (dx >= 40.0 && !_gestureTriggered) {
                        _gestureTriggered = YES;
                        [[NSHapticFeedbackManager defaultPerformer]
                            performFeedbackPattern:NSHapticFeedbackPatternAlignment
                                   performanceTime:NSHapticFeedbackPerformanceTimeNow];
                        [_leftEdgeIndicator pulse];
                    } else if (dx < 30.0 && _gestureTriggered) {
                        _gestureTriggered = NO;
                    }
                    return nil;
                }
            } else if (_activeEdgeGesture == ActiveEdgeGestureRight) {
                CGFloat dx = _gestureStartPoint.x - loc.x;
                CGFloat dy = loc.y - _gestureStartPoint.y;

                if (!_gestureTouchCancelled && fabs(dy) > fabs(dx) && fabs(dy) > 6.0) {
                    _activeEdgeGesture = ActiveEdgeGestureNone;
                    [_rightEdgeIndicator dismissAnimated];
                    return event;
                }

                if (dx > 4.0 && fabs(dx) >= fabs(dy)) {
                    if (!_gestureTouchCancelled && dx > 8.0) {
                        _gestureTouchCancelled = YES;
                        cancel_touch(self.controller);
                    }
                    CGFloat progress = MIN(1.0, dx / 40.0);
                    [_rightEdgeIndicator updateWithY:_gestureStartPoint.y progress:progress];
                    if (dx >= 40.0 && !_gestureTriggered) {
                        _gestureTriggered = YES;
                        [[NSHapticFeedbackManager defaultPerformer]
                            performFeedbackPattern:NSHapticFeedbackPatternAlignment
                                   performanceTime:NSHapticFeedbackPerformanceTimeNow];
                        [_rightEdgeIndicator pulse];
                    } else if (dx < 30.0 && _gestureTriggered) {
                        _gestureTriggered = NO;
                    }
                    return nil;
                }
            } else if (_activeEdgeGesture == ActiveEdgeGestureTop) {
                CGFloat dx = loc.x - _gestureStartPoint.x;
                CGFloat dy = _gestureStartPoint.y - loc.y; // Downward drag

                if (!_gestureTouchCancelled && fabs(dx) > fabs(dy) && fabs(dx) > 6.0) {
                    _activeEdgeGesture = ActiveEdgeGestureNone;
                    return event;
                }

                if (dy > 4.0 && fabs(dy) >= fabs(dx)) {
                    if (!_gestureTouchCancelled && dy > 8.0) {
                        _gestureTouchCancelled = YES;
                        cancel_touch(self.controller);
                    }
                    if (dy >= 40.0 && !_gestureTriggered) {
                        _gestureTriggered = YES;
                        [[NSHapticFeedbackManager defaultPerformer]
                            performFeedbackPattern:NSHapticFeedbackPatternAlignment
                                   performanceTime:NSHapticFeedbackPerformanceTimeNow];
                    } else if (dy < 30.0 && _gestureTriggered) {
                        _gestureTriggered = NO;
                    }
                    return nil;
                }
            }
            return event;
        }

        case NSEventTypeLeftMouseUp: {
            if (_activeEdgeGesture != ActiveEdgeGestureNone) {
                ActiveEdgeGesture finishedGesture = _activeEdgeGesture;
                BOOL wasTriggered = _gestureTriggered;
                BOOL touchWasCancelled = _gestureTouchCancelled;

                _activeEdgeGesture = ActiveEdgeGestureNone;
                _gestureTriggered = NO;
                _gestureTouchCancelled = NO;

                [_leftEdgeIndicator dismissAnimated];
                [_rightEdgeIndicator dismissAnimated];

                if (wasTriggered) {
                    [[NSHapticFeedbackManager defaultPerformer]
                        performFeedbackPattern:NSHapticFeedbackPatternGeneric
                               performanceTime:NSHapticFeedbackPerformanceTimeNow];
                    if (finishedGesture == ActiveEdgeGestureLeft || finishedGesture == ActiveEdgeGestureRight) {
                        inject_single_keycode(self.controller, AKEYCODE_BACK);
                    } else if (finishedGesture == ActiveEdgeGestureTop) {
                        expand_notification_panel(self.controller);
                    }
                    return nil;
                } else if (touchWasCancelled) {
                    return nil;
                }
            }
            return event;
        }

        default:
            return event;
    }
}

- (BOOL)isFullScreen {
    return (_window.styleMask & NSWindowStyleMaskFullScreen) != 0;
}

- (void)ensureOverlaysOnTop {
    NSView *contentView = _window.contentView;
    if (!contentView || contentView.subviews.count <= 1) {
        return;
    }

    // Hide any SDL-managed views (like SDL3_cocoametalview) so they don't occlude or intercept clicks
    for (NSView *sub in contentView.subviews) {
        if (sub != _displayView &&
            sub != _leftEdgeIndicator &&
            sub != _rightEdgeIndicator &&
            sub != _toolbarController.topTrackingView &&
            sub != _toolbarController.toolbar) {
            if (!sub.hidden) {
                sub.hidden = YES;
            }
        }
    }

    if (_displayView && _displayView.superview == contentView) {
        [contentView addSubview:_displayView positioned:NSWindowBelow relativeTo:nil];
    }
    if (_leftEdgeIndicator && _leftEdgeIndicator.superview == contentView) {
        [contentView addSubview:_leftEdgeIndicator positioned:NSWindowAbove relativeTo:nil];
    }
    if (_rightEdgeIndicator && _rightEdgeIndicator.superview == contentView) {
        [contentView addSubview:_rightEdgeIndicator positioned:NSWindowAbove relativeTo:nil];
    }

    if (_toolbarController.topTrackingView && _toolbarController.topTrackingView.superview == contentView) {
        [contentView addSubview:_toolbarController.topTrackingView positioned:NSWindowAbove relativeTo:nil];
    }
    if (_toolbarController.toolbar && _toolbarController.toolbar.superview == contentView) {
        [contentView addSubview:_toolbarController.toolbar positioned:NSWindowAbove relativeTo:nil];
    }
}

- (void)updateLayout {
    if (!_window || !_window.contentView) {
        return;
    }

    NSView *contentView = _window.contentView;

    BOOL isFullScreen = [self isFullScreen];
    if (isFullScreen) {
        contentView.layer.cornerRadius = 0.0;
        contentView.layer.borderWidth = 0.0;
    } else {
        contentView.layer.cornerRadius = 24.0;
        contentView.layer.cornerCurve = kCACornerCurveContinuous;
        contentView.layer.borderWidth = 1.0;
        contentView.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.15].CGColor;
    }

    // Keep traffic lights hidden
    for (int i = 0; i < 3; ++i) {
        NSButton *btn = [_window standardWindowButton:(NSWindowButton)i];
        if (btn) {
            btn.hidden = YES;
        }
    }

    [self ensureOverlaysOnTop];

    [_window invalidateShadow];
}

#pragma mark - Window Management & Standard Shortcuts

- (void)performClose:(id)sender {
    [self onCloseClicked:sender];
}

- (void)miniaturize:(id)sender {
    (void)sender;
    [_window miniaturize:nil];
}

- (void)toggleFullScreen:(id)sender {
    (void)sender;
    [_window toggleFullScreen:nil];
}

- (void)zoom:(id)sender {
    (void)sender;
    [_window zoom:nil];
}

#pragma mark - Actions

- (void)onCloseClicked:(id)sender {
    (void)sender;
    SDL_Event quit_event;
    quit_event.type = SDL_EVENT_QUIT;
    SDL_PushEvent(&quit_event);
}

- (void)onMinClicked:(id)sender {
    [self miniaturize:sender];
}

- (void)onZoomClicked:(id)sender {
    [self zoom:sender];
}

- (void)onAppSwitchClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_APP_SWITCH);
}

- (void)onHomeClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_HOME);
}

- (void)onBackClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_BACK);
}

- (void)onPowerClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_POWER);
}

- (void)onVolumeDownClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_VOLUME_DOWN);
}

- (void)onVolumeUpClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_VOLUME_UP);
}

- (void)onScreenshotClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_SYSRQ);

    // Visual screenshot flash feedback
    NSView *contentView = _window.contentView;
    if (contentView) {
        NSView *flashView = [[NSView alloc] initWithFrame:contentView.bounds];
        flashView.wantsLayer = YES;
        flashView.layer.backgroundColor = [NSColor whiteColor].CGColor;
        flashView.alphaValue = 0.65;
        [contentView addSubview:flashView positioned:NSWindowAbove relativeTo:nil];
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
            ctx.duration = 0.22;
            flashView.animator.alphaValue = 0.0;
        } completionHandler:^{
            [flashView removeFromSuperview];
        }];
    }
}

- (void)onDisplayPowerOff:(id)sender {
    (void)sender;
    _physicalDisplayOn = NO;
    set_display_power(self.controller, false);
    _statusItemController.physicalDisplayOn = NO;
    [_statusItemController refreshMenu];
    LOGI("Physical phone display turned OFF (Cmd+O)");
}

- (void)onDisplayPowerOn:(id)sender {
    (void)sender;
    _physicalDisplayOn = YES;
    set_display_power(self.controller, true);
    _statusItemController.physicalDisplayOn = YES;
    [_statusItemController refreshMenu];
    LOGI("Physical phone display turned ON (Cmd+Shift+O)");
}

- (void)onDisplayPowerToggle:(id)sender {
    (void)sender;
    _physicalDisplayOn = !_physicalDisplayOn;
    set_display_power(self.controller, _physicalDisplayOn);
    _statusItemController.physicalDisplayOn = _physicalDisplayOn;
    [_statusItemController refreshMenu];
    LOGI("Physical phone display toggled %s", _physicalDisplayOn ? "ON" : "OFF");
}

- (void)onExpandNotificationsClicked:(id)sender {
    (void)sender;
    if (self.controller) {
        expand_notification_panel(self.controller);
    }
}

- (void)onUnlockClicked:(id)sender {
    (void)sender;
    if (self.controller) {
        sc_tls_macos_unlock_device_async(self.controller);
    }
}

@end

void
ui_macos_configure_window(SDL_Window *window,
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

    // Frameless Floating Glass Window:
    // Remove gray titlebar chrome
    unsigned long mask = win.styleMask;
    unsigned long full_size_mask = 1UL << 15; // NSWindowStyleMaskFullSizeContentView
    if (!(mask & full_size_mask)) {
        win.styleMask = mask | full_size_mask;
    }
    win.titlebarAppearsTransparent = YES;
    win.titleVisibility = NSWindowTitleHidden;
    if (@available(macOS 11.0, *)) {
        win.titlebarSeparatorStyle = NSTitlebarSeparatorStyleNone;
    }

    // Pure Minimalist: No on-screen window traffic light buttons (window management via Cmd+W, Cmd+M, Cmd+Ctrl+F)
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
        overlay.inputBridge.controller = controller;
        [overlay updateLayout];
    }
    s_activeMirrorWindow = win;
    apply_app_icon();
}

void
ui_macos_update_window(SDL_Window *window) {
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
    apply_app_icon();
}

void
ui_macos_apply_app_icon(void) {
    apply_app_icon();
}

void
ui_macos_show_handover_hud(enum handover_tier tier) {
    if (tier == HANDOVER_TIER_NONE) {
        return;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        @autoreleasepool {
            show_handover_hud(tier, s_activeMirrorWindow);
        }
    });
}

bool
ui_macos_is_native_display_active(void) {
    return s_nativeDisplayActive && (s_activeDisplayView != nil);
}

void
ui_macos_render_pixel_buffer(void *pixel_buffer, int orientation) {
    if (!pixel_buffer) {
        return;
    }
    CVPixelBufferRef pb = (CVPixelBufferRef)pixel_buffer;
    if ([NSThread isMainThread]) {
        @autoreleasepool {
            if (s_activeDisplayView) {
                int ori = (orientation != 0) ? orientation : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
                [s_activeDisplayView enqueuePixelBuffer:pb orientation:ori];
            }
        }
    } else {
        CVPixelBufferRetain(pb);
        dispatch_async(dispatch_get_main_queue(), ^{
            @autoreleasepool {
                if (s_activeDisplayView) {
                    int ori = (orientation != 0) ? orientation : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
                    [s_activeDisplayView enqueuePixelBuffer:pb orientation:ori];
                }
                CVPixelBufferRelease(pb);
            }
        });
    }
}

void
ui_macos_render_software_frame(const void *avframe, int orientation) {
    if (!avframe) {
        return;
    }
    void (^renderBlock)(void) = ^{
        @autoreleasepool {
            if (s_activeDisplayView) {
                int ori = (orientation != 0) ? orientation : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
                [s_activeDisplayView enqueueSoftwareFrame:avframe orientation:ori];
            }
        }
    };
    if ([NSThread isMainThread]) {
        renderBlock();
    } else {
        dispatch_async(dispatch_get_main_queue(), renderBlock);
    }
}

void
ui_macos_update_content_rect(const SDL_FRect *rect) {
    if (!rect) {
        return;
    }
    NSRect r = NSMakeRect(rect->x, rect->y, rect->w, rect->h);
    void (^updateBlock)(void) = ^{
        @autoreleasepool {
            if (s_activeDisplayView) {
                [s_activeDisplayView updateContentRect:r];
            }
        }
    };
    if ([NSThread isMainThread]) {
        updateBlock();
    } else {
        dispatch_async(dispatch_get_main_queue(), updateBlock);
    }
}

void
ui_macos_attach_display(struct sc_screen *screen) {
    s_attachedScreen = screen;
    if (s_activeInputBridge) {
        s_activeInputBridge.inputManager = screen ? &screen->im : NULL;
        s_activeInputBridge.screen = screen;
    }
    if (screen && screen->window) {
        const char *title = SDL_GetWindowTitle(screen->window);
        ui_macos_configure_window(screen->window, screen->controller, title);
    }
}
