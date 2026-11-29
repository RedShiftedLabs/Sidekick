#import "ui_window_effects.h"
#import "ui_spring.h"
#import "ui_haptics.h"
#import <QuartzCore/QuartzCore.h>

@implementation MirrorBottomEdgeIndicatorView {
    NSView *_pillView;
    NSTextField *_hintLabel;
}

- (instancetype)initWithFrame:(NSRect)frameRect {
    self = [super initWithFrame:frameRect];
    if (self) {
        self.wantsLayer = YES;
        self.material = NSVisualEffectMaterialHUDWindow;
        self.blendingMode = NSVisualEffectBlendingModeWithinWindow;
        self.state = NSVisualEffectStateActive;
        self.layer.masksToBounds = YES;
        self.layer.cornerCurve = kCACornerCurveContinuous;
        self.layer.cornerRadius = 12.0;
        self.layer.borderWidth = 0.75;
        self.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.2].CGColor;
        self.alphaValue = 0.0;

        _pillView = [[NSView alloc] initWithFrame:NSZeroRect];
        _pillView.wantsLayer = YES;
        _pillView.layer.backgroundColor = [NSColor colorWithWhite:1.0 alpha:0.85].CGColor;
        _pillView.layer.cornerRadius = 2.0;
        [self addSubview:_pillView];

        _hintLabel = [NSTextField labelWithString:@"Home"];
        _hintLabel.font = [NSFont systemFontOfSize:10.5 weight:NSFontWeightSemibold];
        _hintLabel.textColor = [NSColor whiteColor];
        _hintLabel.alignment = NSTextAlignmentCenter;
        [self addSubview:_hintLabel];
    }
    return self;
}

- (NSView *)hitTest:(NSPoint)point {
    (void)point;
    return nil;
}

- (void)updateWithProgress:(CGFloat)progress isRecents:(BOOL)isRecents {
    if (!self.superview) {
        return;
    }
    CGFloat clamped = MIN(1.0, MAX(0.0, progress));
    NSRect parentBounds = self.superview.bounds;
    CGFloat width = 96.0 + clamped * 28.0;
    CGFloat height = 24.0 + clamped * 12.0;
    CGFloat x = (parentBounds.size.width - width) * 0.5;
    CGFloat y = 8.0 + clamped * 14.0;

    self.frame = NSMakeRect(x, y, width, height);
    self.layer.cornerRadius = height * 0.5;
    _pillView.frame = NSMakeRect((width - 36.0) * 0.5, 6.0, 36.0, 3.5);
    _hintLabel.stringValue = isRecents ? @"Recents" : @"Home";
    _hintLabel.frame = NSMakeRect(8.0, 11.0, width - 16.0, 16.0);
    _hintLabel.alphaValue = clamped;
    self.alphaValue = clamped;
}

- (void)pulse {
    sc_spring_animate_layer(self.layer, @"transform.scale", @1.08, ScSpringPresetMicroPress, ^(BOOL finished) {
        (void)finished;
        sc_spring_animate_layer(self.layer, @"transform.scale", @1.0, ScSpringPresetDefault, nil);
    });
}

- (void)dismissAnimated {
    __weak MirrorBottomEdgeIndicatorView *weakSelf = self;
    if (sc_prefers_reduced_motion()) {
        self.alphaValue = 0.0;
        self.frame = NSZeroRect;
        return;
    }
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.18;
        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseIn];
        weakSelf.animator.alphaValue = 0.0;
    } completionHandler:^{
        MirrorBottomEdgeIndicatorView *strongSelf = weakSelf;
        if (strongSelf) {
            strongSelf.frame = NSZeroRect;
        }
    }];
}

@end

@implementation MirrorWindowPiPController {
    NSRect _savedFrame;
    NSWindowLevel _savedLevel;
    NSWindowCollectionBehavior _savedCollectionBehavior;
    BOOL _savedMovableByWindowBackground;
    BOOL _hasSavedState;
    BOOL _pendingPiPAfterExitFullScreen;
    id _dragMonitor;
    NSPoint _lastDragPoint;
    NSTimeInterval _lastDragTime;
    CGPoint _dragVelocity;
    BOOL _trackingWindowDrag;
}

- (instancetype)initWithWindow:(NSWindow *)window {
    self = [super init];
    if (self) {
        _window = window;
        _isPiPMode = NO;
        [self installDragMonitor];
        if (window) {
            [[NSNotificationCenter defaultCenter] addObserver:self
                                                     selector:@selector(handleDidExitFullScreen:)
                                                         name:NSWindowDidExitFullScreenNotification
                                                       object:window];
        }
    }
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
    if (_dragMonitor) {
        [NSEvent removeMonitor:_dragMonitor];
        _dragMonitor = nil;
    }
    _onPiPChanged = nil;
}

- (void)installDragMonitor {
    __weak MirrorWindowPiPController *weakSelf = self;
    _dragMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:(NSEventMaskLeftMouseDown |
                                                                  NSEventMaskLeftMouseDragged |
                                                                  NSEventMaskLeftMouseUp)
                                                         handler:^NSEvent *(NSEvent *event) {
        MirrorWindowPiPController *strongSelf = weakSelf;
        if (!strongSelf || !strongSelf.isPiPMode || event.window != strongSelf.window) {
            return event;
        }
        [strongSelf trackEventForCornerFlick:event];
        return event;
    }];
}

- (void)trackEventForCornerFlick:(NSEvent *)event {
    NSPoint screenPt = [NSEvent mouseLocation];
    NSTimeInterval now = event.timestamp;
    if (event.type == NSEventTypeLeftMouseDown) {
        _trackingWindowDrag = YES;
        _lastDragPoint = screenPt;
        _lastDragTime = now;
        _dragVelocity = CGPointZero;
    } else if (event.type == NSEventTypeLeftMouseDragged && _trackingWindowDrag) {
        NSTimeInterval dt = now - _lastDragTime;
        if (dt > 0.001) {
            CGFloat vx = (screenPt.x - _lastDragPoint.x) / dt;
            CGFloat vy = (screenPt.y - _lastDragPoint.y) / dt;
            _dragVelocity = CGPointMake(_dragVelocity.x * 0.4 + vx * 0.6,
                                        _dragVelocity.y * 0.4 + vy * 0.6);
            _lastDragPoint = screenPt;
            _lastDragTime = now;
        }
    } else if (event.type == NSEventTypeLeftMouseUp && _trackingWindowDrag) {
        _trackingWindowDrag = NO;
        CGFloat speed = hypot(_dragVelocity.x, _dragVelocity.y);
        if (speed > 250.0) {
            [self handleDragEndedWithVelocity:_dragVelocity];
        }
        _dragVelocity = CGPointZero;
    }
}

- (void)togglePiP {
    [self setPiPEnabled:(!_isPiPMode && !_pendingPiPAfterExitFullScreen)];
}

- (void)handleDidExitFullScreen:(NSNotification *)notification {
    (void)notification;
    if (_pendingPiPAfterExitFullScreen) {
        _pendingPiPAfterExitFullScreen = NO;
        if (_window && (_window.styleMask & NSWindowStyleMaskFullScreen) == 0 && !_isPiPMode) {
            [self enterPiPModeNow];
        }
    }
}

- (void)enterPiPModeNow {
    if (!_window || _isPiPMode) {
        return;
    }
    _savedFrame = _window.frame;
    _savedLevel = _window.level;
    _savedCollectionBehavior = _window.collectionBehavior;
    _savedMovableByWindowBackground = _window.movableByWindowBackground;
    _hasSavedState = YES;

    _isPiPMode = YES;
    _window.level = NSFloatingWindowLevel;
    _window.collectionBehavior = _savedCollectionBehavior |
                                 NSWindowCollectionBehaviorCanJoinAllSpaces |
                                 NSWindowCollectionBehaviorFullScreenAuxiliary;
    _window.movableByWindowBackground = YES;

    NSSize curSize = _savedFrame.size;
    CGFloat aspect = (curSize.height > 0.0) ? (curSize.width / curSize.height) : (9.0 / 19.5);
    CGFloat pipWidth = MIN(260.0, MAX(180.0, curSize.width * 0.55));
    CGFloat pipHeight = round(pipWidth / MAX(0.35, aspect));

    NSScreen *screen = _window.screen ?: [NSScreen mainScreen];
    NSRect visible = screen ? screen.visibleFrame : NSMakeRect(0, 0, 1440, 900);
    CGFloat margin = 20.0;
    NSRect targetFrame = NSMakeRect(NSMaxX(visible) - pipWidth - margin,
                                    NSMinY(visible) + margin,
                                    pipWidth,
                                    pipHeight);
    [self animateWindowToFrame:targetFrame];
    ui_haptics_play_tap();

    if (_onPiPChanged) {
        _onPiPChanged(_isPiPMode);
    }
}

- (void)exitPiPWithoutAnimation {
    _pendingPiPAfterExitFullScreen = NO;
    if (!_window || !_isPiPMode) {
        return;
    }
    _isPiPMode = NO;
    if (_hasSavedState) {
        _window.level = _savedLevel;
        _window.collectionBehavior = _savedCollectionBehavior;
        _window.movableByWindowBackground = _savedMovableByWindowBackground;
        [_window setFrame:_savedFrame display:YES];
    } else {
        _window.level = NSNormalWindowLevel;
        _window.movableByWindowBackground = NO;
    }
    if (_onPiPChanged) {
        _onPiPChanged(_isPiPMode);
    }
}

- (void)setPiPEnabled:(BOOL)enabled {
    if (!_window) {
        return;
    }
    if (!enabled && _pendingPiPAfterExitFullScreen) {
        _pendingPiPAfterExitFullScreen = NO;
        return;
    }
    if (_isPiPMode == enabled) {
        return;
    }

    if (enabled) {
        if (_window.isMiniaturized) {
            [_window deminiaturize:nil];
        }
        if ((_window.styleMask & NSWindowStyleMaskFullScreen) != 0) {
            if (!_pendingPiPAfterExitFullScreen) {
                _pendingPiPAfterExitFullScreen = YES;
                [_window toggleFullScreen:nil];
            }
            return;
        }
        [self enterPiPModeNow];
    } else {
        _isPiPMode = NO;
        if (_hasSavedState) {
            _window.level = _savedLevel;
            _window.collectionBehavior = _savedCollectionBehavior;
            _window.movableByWindowBackground = _savedMovableByWindowBackground;
            [self animateWindowToFrame:_savedFrame];
        } else {
            _window.level = NSNormalWindowLevel;
            _window.movableByWindowBackground = NO;
        }
        ui_haptics_play_tap();
        if (_onPiPChanged) {
            _onPiPChanged(_isPiPMode);
        }
    }
}

- (void)handleDragEndedWithVelocity:(CGPoint)velocityPtPerSec {
    if (!_window || !_isPiPMode) {
        return;
    }
    NSRect frame = _window.frame;
    NSPoint center = NSMakePoint(NSMidX(frame), NSMidY(frame));
    NSPoint projected = sc_project_point(center, velocityPtPerSec, 0.996);
    [self snapFrame:frame towardPoint:projected animated:YES];
}

- (void)snapToNearestCornerAnimated:(BOOL)animated {
    if (!_window || !_isPiPMode) {
        return;
    }
    NSRect frame = _window.frame;
    NSPoint center = NSMakePoint(NSMidX(frame), NSMidY(frame));
    [self snapFrame:frame towardPoint:center animated:animated];
}

- (void)snapFrame:(NSRect)frame towardPoint:(NSPoint)targetCenter animated:(BOOL)animated {
    NSScreen *screen = _window.screen ?: [NSScreen mainScreen];
    NSRect visible = screen ? screen.visibleFrame : NSMakeRect(0, 0, 1440, 900);
    CGFloat margin = 20.0;

    BOOL rightSide = (targetCenter.x >= NSMidX(visible));
    BOOL topSide = (targetCenter.y >= NSMidY(visible));

    CGFloat targetX = rightSide ? (NSMaxX(visible) - frame.size.width - margin)
                                : (NSMinX(visible) + margin);
    CGFloat targetY = topSide ? (NSMaxY(visible) - frame.size.height - margin)
                              : (NSMinY(visible) + margin);

    NSRect snapped = NSMakeRect(targetX, targetY, frame.size.width, frame.size.height);
    if (animated && !sc_prefers_reduced_motion()) {
        [self animateWindowToFrame:snapped];
    } else {
        [_window setFrame:snapped display:YES];
    }
}

- (void)animateWindowToFrame:(NSRect)targetFrame {
    if (!_window) {
        return;
    }
    if (sc_prefers_reduced_motion()) {
        [_window setFrame:targetFrame display:YES];
        return;
    }
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.28;
        ctx.timingFunction = [CAMediaTimingFunction functionWithControlPoints:0.22f :1.0f :0.36f :1.0f];
        [_window.animator setFrame:targetFrame display:YES];
    }];
}

@end
