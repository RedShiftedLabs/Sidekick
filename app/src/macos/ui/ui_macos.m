#import "ui_macos.h"
#import "ui_display_view.h"
#import "ui_hud.h"
#import "ui_input_bridge.h"
#import "ui_internal.h"
#import "ui_menu.h"
#import "ui_phone_files.h"
#import "ui_status_item.h"
#import "ui_toolbar.h"

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <dlfcn.h>
#include <stdatomic.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "control_msg.h"
#include "controller.h"
#include "screen.h"
#pragma clang diagnostic pop

#include <libavutil/frame.h>
#include "events.h"
#include "macos/auth/tls_auth_macos.h"
#include "util/log.h"

static const char kOverlayControllerKey = 'c';
static __weak NSWindow *s_activeMirrorWindow = nil;
static MirrorDisplayView *s_activeDisplayView = nil;
static MirrorInputBridge *s_activeInputBridge = nil;
static BOOL s_nativeDisplayActive = NO;
static struct sc_screen *s_attachedScreen = NULL;
static sc_macos_input_handler_fn s_inputHandler = NULL;

typedef NS_ENUM(NSInteger, ActiveEdgeGesture) {
  ActiveEdgeGestureNone = 0,
  ActiveEdgeGestureLeft,
  ActiveEdgeGestureRight,
  ActiveEdgeGestureTop,
};

@interface MirrorGuardEdgeIndicatorView : NSVisualEffectView
@property(nonatomic, assign) BOOL isLeftEdge;
@property(nonatomic, strong) NSImageView *chevronView;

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
    self.layer.shadowOpacity = 0.0f;
    self.alphaValue = 0.0;

    _chevronView = [[NSImageView alloc] initWithFrame:NSMakeRect(0, 0, 16, 16)];
    NSString *symbol = @"chevron.backward";
    if (@available(macOS 11.0, *)) {
      _chevronView.image = [NSImage imageWithSystemSymbolName:symbol
                                     accessibilityDescription:nil];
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
  self.layer.shadowOpacity = (float)(0.45 * clampedProgress);

  _chevronView.frame = NSMakeRect((width - 16.0) / 2.0,
                                  (indicatorHeight - 16.0) / 2.0, 16.0, 16.0);
  _chevronView.alphaValue = clampedProgress;
  self.alphaValue = clampedProgress;
}

- (void)pulse {
  CAKeyframeAnimation *pulse =
      [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
  pulse.values = @[ @1.0, @1.22, @1.0 ];
  pulse.duration = 0.22;
  pulse.timingFunction = [CAMediaTimingFunction
      functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
  [self.layer addAnimation:pulse forKey:@"pulse"];
}

- (void)dismissAnimated {
  __weak MirrorGuardEdgeIndicatorView *weakSelf = self;
  [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
    ctx.duration = 0.18;
    ctx.timingFunction =
        [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseIn];
    weakSelf.animator.alphaValue = 0.0;
  }
      completionHandler:^{
        MirrorGuardEdgeIndicatorView *strongSelf = weakSelf;
        if (strongSelf) {
          strongSelf.frame = NSZeroRect;
        }
      }];
}

@end

@interface MirrorGuardOverlayController : NSObject
@property(nonatomic, weak) NSWindow *window;
@property(nonatomic, assign) struct sc_controller *controller;
@property(nonatomic, copy) NSString *deviceTitle;

@property(nonatomic, strong) MirrorDisplayView *displayView;
@property(nonatomic, strong) MirrorInputBridge *inputBridge;

@property(nonatomic, strong) MirrorGuardToolbarController *toolbarController;
@property(nonatomic, strong)
    MirrorGuardStatusItemController *statusItemController;
@property(nonatomic, strong)
    MirrorPhoneFilesPopoverController *phoneFilesController;
@property(nonatomic, assign) BOOL physicalDisplayOn;

@property(nonatomic, strong) MirrorGuardEdgeIndicatorView *leftEdgeIndicator;
@property(nonatomic, strong) MirrorGuardEdgeIndicatorView *rightEdgeIndicator;
@property(nonatomic, strong) id gestureMonitor;

@property(nonatomic, assign) ActiveEdgeGesture activeEdgeGesture;
@property(nonatomic, assign) NSPoint gestureStartPoint;
@property(nonatomic, assign) BOOL gestureTriggered;
@property(nonatomic, assign) BOOL gestureTouchCancelled;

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
    if (title.length > 0 && ![title hasPrefix:@"s-"] &&
        ![title isEqualToString:@"scrcpy"]) {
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
  _controller = NULL;
  if (_inputBridge) {
    _inputBridge.controller = NULL;
    _inputBridge.inputManager = NULL;
    _inputBridge.inputHandler = NULL;
    _inputBridge.screen = NULL;
  }
  _inputBridge = nil;
  _toolbarController = nil;
  _statusItemController = nil;
  [_phoneFilesController detachController];
  [_phoneFilesController close];
  _phoneFilesController = nil;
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
  [_inputBridge handleWindowDidResignKey];
}

- (void)setupUI {
  if (!_window || !_window.contentView) {
    return;
  }

  _window.title = _deviceTitle;
  [[NSProcessInfo processInfo] setProcessName:_deviceTitle];
  setup_app_menu(_deviceTitle, self);

  _statusItemController =
      [[MirrorGuardStatusItemController alloc] initWithWindow:_window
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
  _statusItemController.onPhoneFilesClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onPhoneFilesClicked:nil];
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

  // Edge-to-edge video with smoothly clipped continuous rounded corners (radius
  // 24pt)
  NSView *contentView = _window.contentView;
  contentView.wantsLayer = YES;
  contentView.layer.masksToBounds = YES;
  contentView.layer.cornerRadius = 24.0;
  contentView.layer.cornerCurve = kCACornerCurveContinuous;
  contentView.layer.borderWidth = 1.0;
  contentView.layer.borderColor =
      [NSColor colorWithWhite:1.0 alpha:0.15].CGColor;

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
    [contentView addSubview:_displayView
                 positioned:NSWindowBelow
                 relativeTo:nil];

    _inputBridge = [[MirrorInputBridge alloc]
        initWithDisplayView:_displayView
               inputManager:(s_attachedScreen ? &s_attachedScreen->im : NULL)
                 controller:_controller
                     screen:s_attachedScreen];
    _inputBridge.inputHandler = s_inputHandler;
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
  [contentView addSubview:_leftEdgeIndicator
               positioned:NSWindowAbove
               relativeTo:nil];
  [contentView addSubview:_rightEdgeIndicator
               positioned:NSWindowAbove
               relativeTo:nil];

  [[NSNotificationCenter defaultCenter]
      addObserver:self
         selector:@selector(handleWindowDidResignKey:)
             name:NSWindowDidResignKeyNotification
           object:_window];

  __weak MirrorGuardOverlayController *weakSelf = self;
  _gestureMonitor = [NSEvent
      addLocalMonitorForEventsMatchingMask:(NSEventMaskLeftMouseDown |
                                            NSEventMaskLeftMouseDragged |
                                            NSEventMaskLeftMouseUp)
                                   handler:^NSEvent *(NSEvent *event) {
                                     MirrorGuardOverlayController *strongSelf =
                                         weakSelf;
                                     if (!strongSelf ||
                                         event.window != strongSelf.window) {
                                       return event;
                                     }
                                     return
                                         [strongSelf processGestureEvent:event];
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

      // Abort edge gesture if vertical movement dominates so scrolling works
      // near edge
      if (!_gestureTouchCancelled && fabs(dy) > fabs(dx) && fabs(dy) > 6.0) {
        _activeEdgeGesture = ActiveEdgeGestureNone;
        [_leftEdgeIndicator dismissAnimated];
        return event;
      }

      if (dx > 4.0 && fabs(dx) >= fabs(dy)) {
        if (!_gestureTouchCancelled && dx > 8.0) {
          _gestureTouchCancelled = YES;
          if (self.inputBridge) {
            [self.inputBridge cancelLeftMouseTouchAtViewPoint:loc];
          } else {
            cancel_touch(self.controller);
          }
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
          if (self.inputBridge) {
            [self.inputBridge cancelLeftMouseTouchAtViewPoint:loc];
          } else {
            cancel_touch(self.controller);
          }
        }
        CGFloat progress = MIN(1.0, dx / 40.0);
        [_rightEdgeIndicator updateWithY:_gestureStartPoint.y
                                progress:progress];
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
          if (self.inputBridge) {
            [self.inputBridge cancelLeftMouseTouchAtViewPoint:loc];
          } else {
            cancel_touch(self.controller);
          }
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
        if (finishedGesture == ActiveEdgeGestureLeft ||
            finishedGesture == ActiveEdgeGestureRight) {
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

  // Hide any SDL-managed views (like SDL3_cocoametalview) so they don't occlude
  // or intercept clicks
  for (NSView *sub in contentView.subviews) {
    if (sub != _displayView && sub != _leftEdgeIndicator &&
        sub != _rightEdgeIndicator &&
        sub != _toolbarController.topTrackingView &&
        sub != _toolbarController.toolbar &&
        ![NSStringFromClass([sub class]) isEqualToString:@"MirrorTransferHudView"]) {
      if (!sub.hidden) {
        sub.hidden = YES;
      }
    }
  }

  if (_displayView && _displayView.superview == contentView) {
    [contentView addSubview:_displayView
                 positioned:NSWindowBelow
                 relativeTo:nil];
  }
  if (_leftEdgeIndicator && _leftEdgeIndicator.superview == contentView) {
    [contentView addSubview:_leftEdgeIndicator
                 positioned:NSWindowAbove
                 relativeTo:nil];
  }
  if (_rightEdgeIndicator && _rightEdgeIndicator.superview == contentView) {
    [contentView addSubview:_rightEdgeIndicator
                 positioned:NSWindowAbove
                 relativeTo:nil];
  }

  if (_toolbarController.topTrackingView &&
      _toolbarController.topTrackingView.superview == contentView) {
    [contentView addSubview:_toolbarController.topTrackingView
                 positioned:NSWindowAbove
                 relativeTo:nil];
  }
  if (_toolbarController.toolbar &&
      _toolbarController.toolbar.superview == contentView) {
    [contentView addSubview:_toolbarController.toolbar
                 positioned:NSWindowAbove
                 relativeTo:nil];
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
    contentView.layer.borderColor =
        [NSColor colorWithWhite:1.0 alpha:0.15].CGColor;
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

- (void)onLastAppClicked:(id)sender {
  (void)sender;
  switch_to_last_app(self.controller);
}

- (void)onAppSearchClicked:(id)sender {
  (void)sender;
  open_app_search(self.controller);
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
    }
        completionHandler:^{
          [flashView removeFromSuperview];
        }];
  }
}

- (void)onDisplayPowerOff:(id)sender {
  (void)sender;
  _physicalDisplayOn = NO;
  _statusItemController.physicalDisplayOn = NO;
  [_statusItemController refreshMenu];
  set_display_power(self.controller, false);
  LOGI("Physical phone display turned OFF (Cmd+O)");
}

- (void)onDisplayPowerOn:(id)sender {
  (void)sender;
  _physicalDisplayOn = YES;
  _statusItemController.physicalDisplayOn = YES;
  [_statusItemController refreshMenu];
  set_display_power(self.controller, true);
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

- (void)onPhoneFilesClicked:(id)sender {
  (void)sender;
  if (!_window || !_window.contentView) {
    return;
  }
  if (!_phoneFilesController) {
    _phoneFilesController = [[MirrorPhoneFilesPopoverController alloc] initWithController:self.controller];
  } else {
    _phoneFilesController.controller = self.controller;
  }
  [_phoneFilesController togglePopoverRelativeToView:_window.contentView];
}

@end

void ui_macos_configure_window(SDL_Window *window,
                               struct sc_controller *controller,
                               const char *title) {
  if (!window) {
    return;
  }

  SDL_PropertiesID props = SDL_GetWindowProperties(window);
  void *nswindow_ptr =
      SDL_GetPointerProperty(props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
  if (!nswindow_ptr) {
    return;
  }

  NSWindow *win = (__bridge NSWindow *)nswindow_ptr;

  // Frameless Floating Glass Window:
  // Remove gray titlebar chrome
  unsigned long mask = win.styleMask;
  unsigned long full_size_mask = 1UL
                                 << 15; // NSWindowStyleMaskFullSizeContentView
  if (!(mask & full_size_mask)) {
    win.styleMask = mask | full_size_mask;
  }
  win.titlebarAppearsTransparent = YES;
  win.titleVisibility = NSWindowTitleHidden;
  if (@available(macOS 11.0, *)) {
    win.titlebarSeparatorStyle = NSTitlebarSeparatorStyleNone;
  }

  // Pure Minimalist: No on-screen window traffic light buttons (window
  // management via Cmd+W, Cmd+M, Cmd+Ctrl+F)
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
    if (title && strlen(title) > 0 && strncmp(title, "s-", 2) != 0 &&
        strcmp(title, "scrcpy") != 0) {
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
    overlay.inputBridge.inputHandler = s_inputHandler;
    overlay.phoneFilesController.controller = controller;
    s_activeDisplayView = overlay.displayView;
    s_activeInputBridge = overlay.inputBridge;
    s_nativeDisplayActive = (overlay.displayView != nil);
    [overlay updateLayout];
    if (overlay.displayView && win.firstResponder != overlay.displayView) {
      [win makeFirstResponder:overlay.displayView];
    }
  }
  s_activeMirrorWindow = win;
  apply_app_icon();
}

void ui_macos_update_window(SDL_Window *window) {
  if (!window) {
    return;
  }

  SDL_PropertiesID props = SDL_GetWindowProperties(window);
  void *nswindow_ptr =
      SDL_GetPointerProperty(props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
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

void ui_macos_apply_app_icon(void) { apply_app_icon(); }

void ui_macos_show_handover_hud(enum handover_tier tier) {
  if (tier == HANDOVER_TIER_NONE) {
    return;
  }
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      show_handover_hud(tier, s_activeMirrorWindow);
    }
  });
}

void ui_macos_show_transfer_hud(const char *filename, float progress,
                                enum sc_transfer_hud_status status) {
  @autoreleasepool {
    NSString *name =
        filename ? [NSString stringWithUTF8String:filename] : @"file";
    show_transfer_hud(name, progress, status, s_activeMirrorWindow);
  }
}

void ui_macos_show_received_file_hud(const char *saved_path) {
  if (!saved_path) {
    return;
  }
  @autoreleasepool {
    NSString *path = [NSString stringWithUTF8String:saved_path];
    if (path.length > 0) {
      show_received_file_hud(path, s_activeMirrorWindow);
    }
  }
}

bool ui_macos_is_native_display_active(void) {
  return s_nativeDisplayActive && (s_activeDisplayView != nil);
}

void ui_macos_render_pixel_buffer(void *pixel_buffer, int orientation) {
  if (!pixel_buffer) {
    return;
  }
  CVPixelBufferRef pb = (CVPixelBufferRef)pixel_buffer;
  if ([NSThread isMainThread]) {
    @autoreleasepool {
      if (s_activeDisplayView) {
        int ori =
            (orientation >= 0)
                ? orientation
                : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
        [s_activeDisplayView enqueuePixelBuffer:pb orientation:ori];
      }
    }
  } else {
    CVPixelBufferRetain(pb);
    dispatch_async(dispatch_get_main_queue(), ^{
      @autoreleasepool {
        if (s_activeDisplayView) {
          int ori =
              (orientation >= 0)
                  ? orientation
                  : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
          [s_activeDisplayView enqueuePixelBuffer:pb orientation:ori];
        }
        CVPixelBufferRelease(pb);
      }
    });
  }
}

void ui_macos_render_software_frame(const void *avframe, int orientation) {
  if (!avframe) {
    return;
  }
  if ([NSThread isMainThread]) {
    @autoreleasepool {
      if (s_activeDisplayView) {
        int ori =
            (orientation >= 0)
                ? orientation
                : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
        [s_activeDisplayView enqueueSoftwareFrame:avframe orientation:ori];
      }
    }
  } else {
    __block AVFrame *cloned = av_frame_clone((const AVFrame *)avframe);
    if (!cloned) {
      return;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
      @autoreleasepool {
        if (s_activeDisplayView) {
          int ori =
              (orientation >= 0)
                  ? orientation
                  : (s_attachedScreen ? (int)s_attachedScreen->orientation : 0);
          [s_activeDisplayView enqueueSoftwareFrame:cloned orientation:ori];
        }
        av_frame_free(&cloned);
      }
    });
  }
}

void ui_macos_update_content_rect(const SDL_FRect *rect) {
  if (!rect) {
    return;
  }
  SDL_FRect sdlRect = *rect;
  int orientation =
      s_attachedScreen ? (int)s_attachedScreen->orientation : -1;
  void (^updateBlock)(void) = ^{
    @autoreleasepool {
      if (s_activeDisplayView) {
        CGFloat viewH = s_activeDisplayView.bounds.size.height;
        CGFloat appkitY = (viewH > 0.0)
                              ? MAX(0.0, viewH - (sdlRect.y + sdlRect.h))
                              : sdlRect.y;
        NSRect r = NSMakeRect(sdlRect.x, appkitY, sdlRect.w, sdlRect.h);
        [s_activeDisplayView updateContentRect:r orientation:orientation];
      }
    }
  };
  if ([NSThread isMainThread]) {
    updateBlock();
  } else {
    dispatch_async(dispatch_get_main_queue(), updateBlock);
  }
}

void ui_macos_attach_display(struct sc_screen *screen,
                             sc_macos_input_handler_fn input_handler) {
  s_attachedScreen = screen;
  s_inputHandler = input_handler;
  if (s_activeInputBridge) {
    s_activeInputBridge.inputManager = screen ? &screen->im : NULL;
    s_activeInputBridge.inputHandler = input_handler;
    s_activeInputBridge.screen = screen;
  }
  if (!screen) {
    s_nativeDisplayActive = NO;
    NSWindow *win = s_activeMirrorWindow;
    if (win) {
      MirrorGuardOverlayController *overlay =
          objc_getAssociatedObject(win, &kOverlayControllerKey);
      if (overlay) {
        overlay.controller = NULL;
        overlay.inputBridge.controller = NULL;
        overlay.inputBridge.inputManager = NULL;
        overlay.inputBridge.inputHandler = NULL;
        overlay.inputBridge.screen = NULL;
        [overlay.phoneFilesController detachController];
        [overlay.phoneFilesController close];
      }
      objc_setAssociatedObject(win, &kOverlayControllerKey, nil,
                               OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
    s_activeMirrorWindow = nil;
    s_activeDisplayView = nil;
    s_activeInputBridge = nil;
    ui_macos_on_device_vibrate(false);
    return;
  }
  if (screen->window) {
    const char *title = SDL_GetWindowTitle(screen->window);
    ui_macos_configure_window(screen->window, screen->controller, title);
  }
}

typedef CFArrayRef (*MTDeviceCreateListFn)(void);
typedef void *(*MTDeviceCreateDefaultFn)(void);
typedef bool (*MTDeviceSupportsActuationFn)(void *);
typedef int32_t (*MTDeviceGetDeviceIDFn)(void *, uint64_t *);
typedef CFTypeRef (*MTActuatorCreateFromDeviceIDFn)(uint64_t);
typedef int32_t (*MTActuatorOpenFn)(CFTypeRef);
typedef int32_t (*MTActuatorCloseFn)(CFTypeRef);
typedef int32_t (*MTActuatorActuateFn)(CFTypeRef, int32_t, uint32_t, float, float);

struct sc_mt_actuator_api {
  bool loaded;
  MTDeviceCreateListFn createList;
  MTDeviceCreateDefaultFn createDefault;
  MTDeviceSupportsActuationFn supportsActuation;
  MTDeviceGetDeviceIDFn getDeviceID;
  MTActuatorCreateFromDeviceIDFn createFromDeviceID;
  MTActuatorOpenFn open;
  MTActuatorCloseFn close;
  MTActuatorActuateFn actuate;
};

static struct sc_mt_actuator_api s_mtApi;
static CFMutableArrayRef s_mtActuators = NULL;
static bool s_mtActuatorsOpen = false;
static dispatch_queue_t s_hapticQueue = nil;
static dispatch_source_t s_vibrateTimer = nil;
static NSUInteger s_vibrateTicks = 0;
static atomic_uint_fast64_t s_vibratePulseCount = 0;
// Short UI taps/gestures on Pixel stay active ~65-88ms due to HAL latency;
// wait 110ms before starting continuous 100Hz streaming so brief tasks emit
// a single crisp Mac-style pulse while sustained waves stream seamlessly.
static const uint64_t kDeviceVibrateSustainDelayNs = 110ULL * NSEC_PER_MSEC;
static const uint64_t kDeviceVibrateStreamIntervalNs = 6500ULL * NSEC_PER_USEC;
static const uint64_t kDeviceVibrateStreamLeewayNs = 250ULL * NSEC_PER_USEC;
static const NSUInteger kDeviceVibrateMaxTicks = 4600; // ~30s safety cap
static const int32_t kMtActuationTapId = 3;   // Crisp 7ms Mac Light Gaussian pulse
static const float kMtTapAmpScale = 0.85f;
static const float kMtTapDurScale = 1.0f;
static const int32_t kMtActuationSineId = 15; // Smooth 8ms 100Hz sine segment
static const float kMtContinuousAmpScale = 0.90f;
static const float kMtContinuousDurScale = 1.33f;

static void ensure_mt_actuator_api(void) {
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(
        DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0);
    s_hapticQueue = dispatch_queue_create("com.sidekick.mac.haptic", attr);
    void *mt = dlopen("/System/Library/PrivateFrameworks/"
                      "MultitouchSupport.framework/MultitouchSupport",
                      RTLD_LAZY);
    if (!mt) {
      LOGW("MultitouchSupport.framework unavailable; falling back to "
           "NSHapticFeedbackManager");
      return;
    }
    s_mtApi.createList = (MTDeviceCreateListFn)dlsym(mt, "MTDeviceCreateList");
    s_mtApi.createDefault =
        (MTDeviceCreateDefaultFn)dlsym(mt, "MTDeviceCreateDefault");
    s_mtApi.supportsActuation =
        (MTDeviceSupportsActuationFn)dlsym(mt, "MTDeviceSupportsActuation");
    s_mtApi.getDeviceID =
        (MTDeviceGetDeviceIDFn)dlsym(mt, "MTDeviceGetDeviceID");
    s_mtApi.createFromDeviceID = (MTActuatorCreateFromDeviceIDFn)dlsym(
        mt, "MTActuatorCreateFromDeviceID");
    s_mtApi.open = (MTActuatorOpenFn)dlsym(mt, "MTActuatorOpen");
    s_mtApi.close = (MTActuatorCloseFn)dlsym(mt, "MTActuatorClose");
    s_mtApi.actuate = (MTActuatorActuateFn)dlsym(mt, "MTActuatorActuate");
    s_mtApi.loaded = s_mtApi.supportsActuation && s_mtApi.getDeviceID &&
                     s_mtApi.createFromDeviceID && s_mtApi.open &&
                     s_mtApi.close && s_mtApi.actuate &&
                     (s_mtApi.createList || s_mtApi.createDefault);
    if (!s_mtApi.loaded) {
      LOGW("MultitouchSupport actuator symbols missing; falling back to "
           "NSHapticFeedbackManager");
    }
  });
}

static void refresh_mt_actuators_on_queue(void) {
  if (!s_mtApi.loaded) {
    return;
  }
  if (s_mtActuators) {
    CFRelease(s_mtActuators);
    s_mtActuators = NULL;
  }
  s_mtActuators = CFArrayCreateMutable(kCFAllocatorDefault, 0,
                                       &kCFTypeArrayCallBacks);
  if (!s_mtActuators) {
    return;
  }

  CFArrayRef list = s_mtApi.createList ? s_mtApi.createList() : NULL;
  if (list) {
    CFIndex count = CFArrayGetCount(list);
    for (CFIndex i = 0; i < count; ++i) {
      void *dev = (void *)CFArrayGetValueAtIndex(list, i);
      if (!dev || !s_mtApi.supportsActuation(dev)) {
        continue;
      }
      uint64_t devId = 0;
      if (s_mtApi.getDeviceID(dev, &devId) == 0 && devId != 0) {
        CFTypeRef act = s_mtApi.createFromDeviceID(devId);
        if (act) {
          CFArrayAppendValue(s_mtActuators, act);
          CFRelease(act);
        }
      }
    }
    CFRelease(list);
  } else if (s_mtApi.createDefault) {
    void *dev = s_mtApi.createDefault();
    if (dev) {
      if (s_mtApi.supportsActuation(dev)) {
        uint64_t devId = 0;
        if (s_mtApi.getDeviceID(dev, &devId) == 0 && devId != 0) {
          CFTypeRef act = s_mtApi.createFromDeviceID(devId);
          if (act) {
            CFArrayAppendValue(s_mtActuators, act);
            CFRelease(act);
          }
        }
      }
      CFRelease((CFTypeRef)dev);
    }
  }

  static bool loggedOnce = false;
  if (!loggedOnce) {
    loggedOnce = true;
    CFIndex n = CFArrayGetCount(s_mtActuators);
    if (n > 0) {
      LOGI("Initialized direct Force Touch trackpad actuator (%ld device(s))",
           (long)n);
    } else {
      LOGI("No Force Touch MTActuator found; using NSHapticFeedbackManager "
           "fallback");
    }
  }
}

static void close_mt_actuators_on_queue(void) {
  if (!s_mtApi.loaded || !s_mtActuators || !s_mtActuatorsOpen) {
    s_mtActuatorsOpen = false;
    return;
  }
  CFIndex count = CFArrayGetCount(s_mtActuators);
  for (CFIndex i = 0; i < count; ++i) {
    CFTypeRef act = CFArrayGetValueAtIndex(s_mtActuators, i);
    if (act) {
      s_mtApi.close(act);
    }
  }
  s_mtActuatorsOpen = false;
}

static bool open_mt_actuators_on_queue(void) {
  if (!s_mtApi.loaded) {
    return false;
  }
  if (!s_mtActuators) {
    refresh_mt_actuators_on_queue();
  }
  if (!s_mtActuators) {
    return false;
  }
  if (s_mtActuatorsOpen) {
    return CFArrayGetCount(s_mtActuators) > 0;
  }
  bool anyOpen = false;
  CFIndex count = CFArrayGetCount(s_mtActuators);
  for (CFIndex i = 0; i < count; ++i) {
    CFTypeRef act = CFArrayGetValueAtIndex(s_mtActuators, i);
    if (act && s_mtApi.open(act) == 0) {
      anyOpen = true;
    }
  }
  s_mtActuatorsOpen = anyOpen;
  return anyOpen;
}

static bool actuate_open_mt_array_once(CFArrayRef actuators, int32_t actId,
                                       float ampScale, float durScale) {
  bool anySuccess = false;
  CFIndex count = actuators ? CFArrayGetCount(actuators) : 0;
  for (CFIndex i = 0; i < count; ++i) {
    CFTypeRef act = CFArrayGetValueAtIndex(actuators, i);
    if (act && s_mtApi.actuate(act, actId, 0, ampScale, durScale) == 0) {
      anySuccess = true;
    }
  }
  return anySuccess;
}

static bool actuate_mt_waveform_on_queue(int32_t actId, float ampScale,
                                         float durScale) {
  if (!open_mt_actuators_on_queue()) {
    return false;
  }
  if (actuate_open_mt_array_once(s_mtActuators, actId, ampScale, durScale)) {
    return true;
  }
  close_mt_actuators_on_queue();
  refresh_mt_actuators_on_queue();
  if (!open_mt_actuators_on_queue()) {
    return false;
  }
  return actuate_open_mt_array_once(s_mtActuators, actId, ampScale, durScale);
}

static void perform_fallback_haptic_on_main(bool isTap) {
  NSHapticFeedbackPattern pattern = isTap ? NSHapticFeedbackPatternAlignment
                                          : NSHapticFeedbackPatternGeneric;
  [[NSHapticFeedbackManager defaultPerformer]
      performFeedbackPattern:pattern
             performanceTime:NSHapticFeedbackPerformanceTimeNow];
}

static void emit_tap_pulse_on_queue(void) {
  if (!actuate_mt_waveform_on_queue(kMtActuationTapId, kMtTapAmpScale,
                                    kMtTapDurScale)) {
    dispatch_async(dispatch_get_main_queue(), ^{
      perform_fallback_haptic_on_main(true);
    });
  }
  atomic_fetch_add(&s_vibratePulseCount, 1);
}

static void emit_stream_segment_on_queue(NSUInteger tick) {
  if (!actuate_mt_waveform_on_queue(kMtActuationSineId, kMtContinuousAmpScale,
                                    kMtContinuousDurScale)) {
    if ((tick % 6) == 0) {
      dispatch_async(dispatch_get_main_queue(), ^{
        perform_fallback_haptic_on_main(false);
      });
    }
  }
  atomic_fetch_add(&s_vibratePulseCount, 1);
}

static void stop_device_vibrate_on_queue(void) {
  if (s_vibrateTimer) {
    dispatch_source_cancel(s_vibrateTimer);
    s_vibrateTimer = nil;
  }
  s_vibrateTicks = 0;
  close_mt_actuators_on_queue();
}

static void apply_device_vibrate_on_queue(bool active) {
  if (!active) {
    stop_device_vibrate_on_queue();
    return;
  }
  if (s_vibrateTimer) {
    // Already active; extend sustain without cutting off ongoing wave.
    s_vibrateTicks = 0;
    return;
  }

  emit_tap_pulse_on_queue();
  s_vibrateTicks = 0;

  dispatch_source_t timer =
      dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, s_hapticQueue);
  if (!timer) {
    return;
  }
  dispatch_source_set_timer(
      timer,
      dispatch_time(DISPATCH_TIME_NOW, (int64_t)kDeviceVibrateSustainDelayNs),
      kDeviceVibrateStreamIntervalNs, kDeviceVibrateStreamLeewayNs);
  dispatch_source_set_event_handler(timer, ^{
    s_vibrateTicks++;
    if (s_vibrateTicks > kDeviceVibrateMaxTicks) {
      stop_device_vibrate_on_queue();
      return;
    }
    emit_stream_segment_on_queue(s_vibrateTicks);
  });
  s_vibrateTimer = timer;
  dispatch_resume(timer);
}

void ui_macos_on_device_vibrate(bool active) {
  ensure_mt_actuator_api();
  if (!s_hapticQueue) {
    return;
  }
  dispatch_async(s_hapticQueue, ^{
    apply_device_vibrate_on_queue(active);
  });
}

bool ui_macos_is_device_vibrating(void) {
  ensure_mt_actuator_api();
  if (!s_hapticQueue) {
    return false;
  }
  __block bool active = false;
  dispatch_sync(s_hapticQueue, ^{
    active = (s_vibrateTimer != nil);
  });
  return active;
}

uint64_t ui_macos_device_vibrate_pulse_count(void) {
  return (uint64_t)atomic_load(&s_vibratePulseCount);
}

void ui_macos_flush_device_vibrate_for_test(void) {
  ensure_mt_actuator_api();
  if (s_hapticQueue) {
    dispatch_sync(s_hapticQueue, ^{
    });
  }
}
