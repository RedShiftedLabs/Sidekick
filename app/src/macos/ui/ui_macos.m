#import "ui_macos.h"
#import "ui_app_launcher.h"
#import "ui_display_view.h"
#import "ui_haptics.h"
#import "ui_hud.h"
#import "ui_input_bridge.h"
#import "ui_internal.h"
#import "ui_menu.h"
#import "ui_phone_files.h"
#import "ui_spring.h"
#import "ui_status_item.h"
#import "ui_window_effects.h"

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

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
static atomic_bool s_nativeDisplayActiveAtomic = false;
static atomic_bool s_frameRenderScheduled = false;
static struct sc_screen *s_attachedScreen = NULL;
static sc_macos_input_handler_fn s_inputHandler = NULL;
static sc_macos_frame_render_fn s_frameRenderHandler = NULL;
static struct sc_macos_host_callbacks s_hostCallbacks = {0};
static BOOL s_noStatusItem = NO;
static BOOL s_initialPhysicalDisplayOn = YES;

typedef NS_ENUM(NSInteger, ActiveEdgeGesture) {
  ActiveEdgeGestureNone = 0,
  ActiveEdgeGestureLeft,
  ActiveEdgeGestureRight,
  ActiveEdgeGestureTop,
  ActiveEdgeGestureBottom,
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
@property(nonatomic, strong)
    MirrorGuardStatusItemController *statusItemController;
@property(nonatomic, strong)
    MirrorPhoneFilesPopoverController *phoneFilesController;
@property(nonatomic, strong)
    MirrorAppLauncherPopoverController *appLauncherController;
@property(nonatomic, strong) MirrorWindowPiPController *pipController;
@property(nonatomic, assign) BOOL physicalDisplayOn;

@property(nonatomic, strong) MirrorGuardEdgeIndicatorView *leftEdgeIndicator;
@property(nonatomic, strong) MirrorGuardEdgeIndicatorView *rightEdgeIndicator;
@property(nonatomic, strong) MirrorBottomEdgeIndicatorView *bottomEdgeIndicator;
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
    _physicalDisplayOn = s_initialPhysicalDisplayOn;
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
  _statusItemController = nil;
  [_phoneFilesController detachController];
  [_phoneFilesController close];
  _phoneFilesController = nil;
  [_appLauncherController detachController];
  [_appLauncherController close];
  _appLauncherController = nil;
  _pipController = nil;
  _leftEdgeIndicator = nil;
  _rightEdgeIndicator = nil;
  _bottomEdgeIndicator = nil;
  s_nativeDisplayActive = NO;
  atomic_store_explicit(&s_nativeDisplayActiveAtomic, false, memory_order_release);
  atomic_store_explicit(&s_frameRenderScheduled, false, memory_order_release);
  s_attachedScreen = NULL;
  s_frameRenderHandler = NULL;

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
#ifndef SC_TEST
  if (!ui_macos_is_hosted_mode()) {
    [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
  }
#endif
  setup_app_menu(_deviceTitle, self);
#ifndef SC_TEST
  if (!ui_macos_is_hosted_mode()) {
    [NSApp activateIgnoringOtherApps:YES];
  }
#endif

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
  _statusItemController.onAppLauncherClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onAppSearchClicked:nil];
    }
  };
  _statusItemController.onMuteToggleClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onMuteToggleClicked:nil];
    }
  };
  _statusItemController.onRecordToggleClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onRecordToggleClicked:nil];
    }
  };
  _statusItemController.onPiPToggleClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onPiPToggleClicked:nil];
    }
  };
  _statusItemController.onRotateClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onRotateClicked:nil];
    }
  };
  _statusItemController.onTelemetryToggleClicked = ^{
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      [strongSelf onTelemetryToggleClicked:nil];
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
  if (!ui_macos_is_hosted_mode()) {
    [_statusItemController setupStatusItem];
  } else {
    [_statusItemController tearDown];
    _statusItemController = nil;
  }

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
  atomic_store_explicit(&s_nativeDisplayActiveAtomic, true, memory_order_release);

  // Give display view first responder focus for native event forwarding
  [_window makeFirstResponder:_displayView];

  _pipController = [[MirrorWindowPiPController alloc] initWithWindow:_window];
  _pipController.onPiPChanged = ^(BOOL isPiP) {
    MirrorGuardOverlayController *strongSelf = weakSelf;
    if (strongSelf) {
      strongSelf.statusItemController.isPiP = isPiP;
      [strongSelf.statusItemController refreshMenu];
    }
  };

  _window.opaque = NO;
  _window.backgroundColor = [NSColor clearColor];
  _window.hasShadow = YES;
  [_window invalidateShadow];
}

- (void)setupGestures {
  _leftEdgeIndicator = [[MirrorGuardEdgeIndicatorView alloc] initWithEdge:YES];
  _rightEdgeIndicator = [[MirrorGuardEdgeIndicatorView alloc] initWithEdge:NO];
  _bottomEdgeIndicator = [[MirrorBottomEdgeIndicatorView alloc] initWithFrame:NSZeroRect];

  NSView *contentView = _window.contentView;
  [contentView addSubview:_leftEdgeIndicator
               positioned:NSWindowAbove
               relativeTo:nil];
  [contentView addSubview:_rightEdgeIndicator
               positioned:NSWindowAbove
               relativeTo:nil];
  [contentView addSubview:_bottomEdgeIndicator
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
    } else if (loc.y <= edgeMargin) {
      _activeEdgeGesture = ActiveEdgeGestureBottom;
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
    } else if (_activeEdgeGesture == ActiveEdgeGestureBottom) {
      CGFloat dx = loc.x - _gestureStartPoint.x;
      CGFloat dy = loc.y - _gestureStartPoint.y; // Upward drag

      if (!_gestureTouchCancelled && fabs(dx) > fabs(dy) && fabs(dx) > 6.0) {
        _activeEdgeGesture = ActiveEdgeGestureNone;
        [_bottomEdgeIndicator dismissAnimated];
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
        CGFloat progress = MIN(1.0, dy / 52.0);
        BOOL isRecents = (dy >= 76.0);
        [_bottomEdgeIndicator updateWithProgress:progress isRecents:isRecents];
        if (dy >= 40.0 && !_gestureTriggered) {
          _gestureTriggered = YES;
          ui_haptics_play_tap();
          [_bottomEdgeIndicator pulse];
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
      [_bottomEdgeIndicator dismissAnimated];

      if (wasTriggered) {
        ui_haptics_play_tap();
        if (finishedGesture == ActiveEdgeGestureLeft ||
            finishedGesture == ActiveEdgeGestureRight) {
          inject_single_keycode(self.controller, AKEYCODE_BACK);
        } else if (finishedGesture == ActiveEdgeGestureTop) {
          expand_notification_panel(self.controller);
        } else if (finishedGesture == ActiveEdgeGestureBottom) {
          CGFloat dy = loc.y - _gestureStartPoint.y;
          inject_single_keycode(self.controller,
                                (dy >= 76.0) ? AKEYCODE_APP_SWITCH : AKEYCODE_HOME);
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
        sub != _rightEdgeIndicator && sub != _bottomEdgeIndicator &&
        ![NSStringFromClass([sub class]) isEqualToString:@"MirrorTransferHudView"] &&
        ![NSStringFromClass([sub class]) isEqualToString:@"MirrorTelemetryPillView"]) {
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
  if (_bottomEdgeIndicator && _bottomEdgeIndicator.superview == contentView) {
    [contentView addSubview:_bottomEdgeIndicator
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
  if (_window.isMiniaturized) {
    [_window deminiaturize:nil];
  }
  if (_pipController.isPiPMode) {
    [_pipController exitPiPWithoutAnimation];
  }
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
  if (!_window || !_window.contentView) {
    open_app_search(self.controller);
    return;
  }
  if (!_appLauncherController) {
    _appLauncherController = [[MirrorAppLauncherPopoverController alloc] initWithController:self.controller];
    __weak MirrorGuardOverlayController *weakSelf = self;
    _appLauncherController.onLaunchVirtualDisplay = ^(NSString *packageName, NSString *appName) {
      (void)appName;
      if (packageName.length == 0) {
        return;
      }
      NSString *exePath = [NSBundle mainBundle].executablePath;
      if (!exePath) {
        return;
      }
      NSMutableArray<NSString *> *args = [NSMutableArray array];
      NSArray<NSString *> *procArgs = [NSProcessInfo processInfo].arguments;
      BOOL hasAdbSelector = NO;
      for (NSUInteger i = 1; i < procArgs.count; ++i) {
        NSString *arg = procArgs[i];
        if ([arg hasPrefix:@"--serial="] || [arg isEqualToString:@"--serial"] ||
            [arg isEqualToString:@"-s"] || [arg isEqualToString:@"--select-usb"] ||
            [arg isEqualToString:@"-d"] || [arg isEqualToString:@"--select-tcpip"] ||
            [arg isEqualToString:@"-e"]) {
          hasAdbSelector = YES;
          [args addObject:arg];
          if (([arg isEqualToString:@"--serial"] || [arg isEqualToString:@"-s"]) &&
              i + 1 < procArgs.count && ![procArgs[i + 1] hasPrefix:@"-"]) {
            [args addObject:procArgs[++i]];
          }
        }
      }

      if (!hasAdbSelector) {
        NSString *adbFlag = nil;
        NSArray<NSString *> *candidates = @[
          @"/opt/homebrew/bin/adb",
          @"/usr/local/bin/adb",
          [NSHomeDirectory() stringByAppendingPathComponent:@"Library/Android/sdk/platform-tools/adb"],
        ];
        NSString *adbBin = nil;
        for (NSString *cand in candidates) {
          if ([[NSFileManager defaultManager] isExecutableFileAtPath:cand]) {
            adbBin = cand;
            break;
          }
        }
        if (adbBin) {
          NSTask *probeUsb = [[NSTask alloc] init];
          probeUsb.executableURL = [NSURL fileURLWithPath:adbBin];
          probeUsb.arguments = @[ @"-d", @"get-state" ];
          probeUsb.standardOutput = [NSFileHandle fileHandleWithNullDevice];
          probeUsb.standardError = [NSFileHandle fileHandleWithNullDevice];
          if ([probeUsb launchAndReturnError:nil]) {
            [probeUsb waitUntilExit];
            if (probeUsb.terminationStatus == 0) {
              adbFlag = @"--select-usb";
            }
          }
          if (!adbFlag) {
            NSTask *probeTcp = [[NSTask alloc] init];
            probeTcp.executableURL = [NSURL fileURLWithPath:adbBin];
            probeTcp.arguments = @[ @"-e", @"get-state" ];
            probeTcp.standardOutput = [NSFileHandle fileHandleWithNullDevice];
            probeTcp.standardError = [NSFileHandle fileHandleWithNullDevice];
            if ([probeTcp launchAndReturnError:nil]) {
              [probeTcp waitUntilExit];
              if (probeTcp.terminationStatus == 0) {
                adbFlag = @"--select-tcpip";
              }
            }
          }
        }
        if (!adbFlag) {
          MirrorGuardOverlayController *strongSelf = weakSelf;
          show_error_toast_hud(@"Virtual Display requires USB or Wireless ADB",
                               strongSelf ? strongSelf.window : nil);
          return;
        }
        [args addObject:adbFlag];
      }

      [args addObject:@"--new-display"];
      [args addObject:@"--no-turn-screen-off"];
      [args addObject:@"--no-audio"];
      [args addObject:@"--no-status-item"];
      [args addObject:[NSString stringWithFormat:@"--start-app=%@", packageName]];
      NSTask *task = [[NSTask alloc] init];
      task.executableURL = [NSURL fileURLWithPath:exePath];
      task.arguments = args;
      NSError *launchErr = nil;
      if (![task launchAndReturnError:&launchErr]) {
        MirrorGuardOverlayController *strongSelf = weakSelf;
        show_error_toast_hud(@"Failed to launch Virtual Display",
                             strongSelf ? strongSelf.window : nil);
      }
    };
  } else {
    _appLauncherController.controller = self.controller;
  }
  [_appLauncherController togglePopoverRelativeToView:_window.contentView];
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
  [self captureScreenshotToPath:nil];
}

- (void)captureScreenshotToPath:(NSString *)optionalPath {
  NSString *savedPath = nil;
  BOOL ok = _displayView
                ? [_displayView captureScreenshotToPath:optionalPath outSavedPath:&savedPath]
                : NO;
  if (!ok) {
    inject_single_keycode(self.controller, AKEYCODE_SYSRQ);
  } else if (savedPath.length > 0) {
    show_received_file_hud(savedPath, _window);
  }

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

- (void)onMuteToggleClicked:(id)sender {
  (void)sender;
  if (!s_hostCallbacks.set_audio_muted || !s_hostCallbacks.is_audio_muted) {
    return;
  }
  BOOL nextMuted = !s_hostCallbacks.is_audio_muted(s_hostCallbacks.userdata);
  s_hostCallbacks.set_audio_muted(nextMuted, s_hostCallbacks.userdata);
  _statusItemController.isMuted = nextMuted;
  [_statusItemController refreshMenu];
  show_status_toast_hud(nextMuted ? @"Audio Muted" : @"Audio Unmuted", _window);
}

- (void)onRecordToggleClicked:(id)sender {
  (void)sender;
  if (!s_hostCallbacks.toggle_recording) {
    return;
  }
  BOOL wasRecording = s_hostCallbacks.is_recording
                          ? (s_hostCallbacks.is_recording(s_hostCallbacks.userdata) ? YES : NO)
                          : _statusItemController.isRecording;
  char pathBuf[512] = {0};
  bool nowRecording = s_hostCallbacks.toggle_recording(pathBuf, sizeof(pathBuf), s_hostCallbacks.userdata);
  _statusItemController.isRecording = nowRecording ? YES : NO;
  [_statusItemController refreshMenu];
  if (nowRecording) {
    show_status_toast_hud(@"Recording Started", _window);
  } else if (!wasRecording) {
    show_error_toast_hud(@"Could not start recording", _window);
  } else if (pathBuf[0] != '\0') {
    NSString *saved = [NSString stringWithUTF8String:pathBuf];
    NSDictionary *attrs = saved.length > 0
        ? [[NSFileManager defaultManager] attributesOfItemAtPath:saved error:nil]
        : nil;
    if (saved.length > 0 && [attrs fileSize] > 0) {
      show_received_file_hud(saved, _window);
    } else {
      show_error_toast_hud(@"Recording aborted (no frames)", _window);
    }
  } else {
    show_error_toast_hud(@"Recording aborted (no frames)", _window);
  }
}

- (void)onPiPToggleClicked:(id)sender {
  (void)sender;
  [_pipController togglePiP];
}

- (void)onTelemetryToggleClicked:(id)sender {
  (void)sender;
  toggle_telemetry_overlay(_window);
}

- (void)onRotateClicked:(id)sender {
  (void)sender;
  if (!self.controller) {
    return;
  }
  struct sc_control_msg msg = {
      .type = SC_CONTROL_MSG_TYPE_ROTATE_DEVICE,
  };
  sc_controller_push_msg(self.controller, &msg);
}

- (void)onDisplayPowerOff:(id)sender {
  (void)sender;
  if (!self.controller) {
    return;
  }
  _physicalDisplayOn = NO;
  _statusItemController.physicalDisplayOn = NO;
  [_statusItemController refreshMenu];
  set_display_power(self.controller, false);
  LOGI("Physical phone display turned OFF (Cmd+O)");
}

- (void)onDisplayPowerOn:(id)sender {
  (void)sender;
  if (!self.controller) {
    return;
  }
  _physicalDisplayOn = YES;
  _statusItemController.physicalDisplayOn = YES;
  [_statusItemController refreshMenu];
  set_display_power(self.controller, true);
  LOGI("Physical phone display turned ON (Cmd+Shift+O)");
}

- (void)onDisplayPowerToggle:(id)sender {
  (void)sender;
  if (!self.controller) {
    return;
  }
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
    atomic_store_explicit(&s_nativeDisplayActiveAtomic, s_nativeDisplayActive ? true : false, memory_order_release);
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
    atomic_store_explicit(&s_nativeDisplayActiveAtomic, false, memory_order_release);
    atomic_store_explicit(&s_frameRenderScheduled, false, memory_order_release);
    s_nativeDisplayActive = NO;
    s_frameRenderHandler = NULL;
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

void ui_macos_set_frame_render_handler(sc_macos_frame_render_fn handler) {
  s_frameRenderHandler = handler;
}

void ui_macos_schedule_frame_render(void) {
  if (!atomic_load_explicit(&s_nativeDisplayActiveAtomic, memory_order_acquire)) {
    return;
  }
  bool expected = false;
  if (atomic_compare_exchange_strong_explicit(&s_frameRenderScheduled, &expected, true,
                                              memory_order_acq_rel,
                                              memory_order_acquire)) {
    dispatch_async(dispatch_get_main_queue(), ^{
      atomic_store_explicit(&s_frameRenderScheduled, false, memory_order_release);
      @autoreleasepool {
        if (s_attachedScreen && s_frameRenderHandler &&
            ui_macos_is_native_display_active()) {
          s_frameRenderHandler(s_attachedScreen);
        }
      }
    });
  }
}

void ui_macos_set_host_callbacks(const struct sc_macos_host_callbacks *cbs) {
  if (cbs) {
    s_hostCallbacks = *cbs;
  } else {
    memset(&s_hostCallbacks, 0, sizeof(s_hostCallbacks));
  }
}

void ui_macos_set_no_status_item(bool no_status_item) {
  s_noStatusItem = no_status_item ? YES : NO;
}

void ui_macos_set_initial_display_power(bool on) {
  s_initialPhysicalDisplayOn = on ? YES : NO;
}

bool ui_macos_is_hosted_mode(void) {
  if (s_noStatusItem) {
    return true;
  }
  const char *env = getenv("SIDEKICK_HOSTED");
  return env && strcmp(env, "1") == 0;
}

void ui_macos_show_clipboard_hud(bool from_phone) {
  show_clipboard_hud(from_phone ? YES : NO, s_activeMirrorWindow);
}

void ui_macos_capture_screenshot(const char *optional_path) {
  NSString *pathCopy = optional_path ? [NSString stringWithUTF8String:optional_path] : nil;
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      if (!win) {
        return;
      }
      MirrorGuardOverlayController *overlay =
          objc_getAssociatedObject(win, &kOverlayControllerKey);
      if (overlay) {
        [overlay captureScreenshotToPath:pathCopy];
      }
    }
  });
}

void ui_macos_toggle_pip(void) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      MirrorGuardOverlayController *overlay =
          win ? objc_getAssociatedObject(win, &kOverlayControllerKey) : nil;
      if (overlay) {
        [overlay.pipController togglePiP];
      }
    }
  });
}

void ui_macos_set_pip(bool enabled) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      MirrorGuardOverlayController *overlay =
          win ? objc_getAssociatedObject(win, &kOverlayControllerKey) : nil;
      if (overlay) {
        [overlay.pipController setPiPEnabled:enabled ? YES : NO];
      }
    }
  });
}

void ui_macos_toggle_app_launcher(void) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      MirrorGuardOverlayController *overlay =
          win ? objc_getAssociatedObject(win, &kOverlayControllerKey) : nil;
      if (overlay) {
        [overlay onAppSearchClicked:nil];
      }
    }
  });
}

void ui_macos_open_app_launcher(void) {
  ui_macos_toggle_app_launcher();
}

void ui_macos_open_phone_files(void) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      MirrorGuardOverlayController *overlay =
          win ? objc_getAssociatedObject(win, &kOverlayControllerKey) : nil;
      if (overlay) {
        [overlay onPhoneFilesClicked:nil];
      }
    }
  });
}

void ui_macos_toggle_display_power(void) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = s_activeMirrorWindow;
      MirrorGuardOverlayController *overlay =
          win ? objc_getAssociatedObject(win, &kOverlayControllerKey) : nil;
      if (overlay) {
        [overlay onDisplayPowerToggle:nil];
      }
    }
  });
}

void ui_macos_toggle_telemetry(void) {
  toggle_telemetry_overlay(s_activeMirrorWindow);
}

void ui_macos_update_telemetry(double fps, double bitrate_kbps, double rtt_ms,
                               const char *tier_label) {
  NSString *label = tier_label ? [NSString stringWithUTF8String:tier_label] : nil;
  update_telemetry_overlay(fps, bitrate_kbps, rtt_ms, label, s_activeMirrorWindow);
}

void ui_macos_on_device_vibrate(bool active) {
  ui_haptics_on_device_vibrate(active);
}

bool ui_macos_is_device_vibrating(void) {
  return ui_haptics_is_device_vibrating();
}

uint64_t ui_macos_device_vibrate_pulse_count(void) {
  return ui_haptics_device_vibrate_pulse_count();
}

void ui_macos_flush_device_vibrate_for_test(void) {
  ui_haptics_flush_device_vibrate_for_test();
}
