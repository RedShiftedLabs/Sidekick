#import "ui_trackpad_gestures.h"
#include <math.h>

// Distinct non-mouse pointer IDs so Android treats them as real touchscreen fingers
static const uint64_t kScrollPointerId    = 0x1001ULL;
static const uint64_t kPinchPointerA      = 0x1002ULL;
static const uint64_t kPinchPointerB      = 0x1003ULL;
static const uint64_t kHomeFlickPointerId = 0x1004ULL;

static const CGFloat kEdgeSnapMarginPt     = 10.0;
static const CGFloat kCmdNavThreshold      = 45.0;
static const int32_t kAndroidKeycodeHome      = 3;
static const int32_t kAndroidKeycodeBack      = 4;
static const int32_t kAndroidKeycodeAppSwitch = 187;

@implementation MirrorTrackpadGestureController {
    // Scroll-as-touch state
    BOOL _isScrollTouchActive;
    CGPoint _scrollTouchPoint;

    // Cmd + 2-finger navigation state
    CGFloat _cmdNavAccumX;
    CGFloat _cmdNavAccumY;
    BOOL _cmdNavTriggered;

    // Pinch & rotate multitouch state
    BOOL _isMagnifyActive;
    BOOL _isRotateActive;
    CGPoint _multiTouchCenter;
    CGFloat _multiTouchRadius;
    CGFloat _multiTouchAngle;
}

- (instancetype)initWithSink:(id<MirrorScrcpyInputSink>)sink {
    self = [super init];
    if (self) {
        _sink = sink;
        _useNativeHomeFlick = NO;
        _multiTouchRadius = 120.0;
        _multiTouchAngle = 0.0;
    }
    return self;
}

- (BOOL)isScrollTouchActive {
    return _isScrollTouchActive;
}

- (BOOL)isMultiTouchActive {
    return _isMagnifyActive || _isRotateActive;
}

#pragma mark - 1. Invisible Edge-Snapping for Direct Click-Drag

- (NSPoint)snappedViewPointFromViewPoint:(NSPoint)viewPoint
                            inViewBounds:(NSRect)viewBounds {
    CGFloat minX = NSMinX(viewBounds);
    CGFloat maxX = NSMaxX(viewBounds);
    CGFloat minY = NSMinY(viewBounds);
    CGFloat maxY = NSMaxY(viewBounds);

    CGFloat x = viewPoint.x;
    CGFloat y = viewPoint.y;

    if (x >= minX - kEdgeSnapMarginPt && x <= minX + kEdgeSnapMarginPt) {
        x = minX;
    } else if (x >= maxX - kEdgeSnapMarginPt && x <= maxX + kEdgeSnapMarginPt) {
        x = maxX;
    }

    // AppKit default (isFlipped == NO): y = minY is bottom, y = maxY is top
    if (y >= minY - kEdgeSnapMarginPt && y <= minY + kEdgeSnapMarginPt) {
        y = minY;
    } else if (y >= maxY - kEdgeSnapMarginPt && y <= maxY + kEdgeSnapMarginPt) {
        y = maxY;
    }

    return NSMakePoint(x, y);
}

- (CGPoint)snappedDevicePointFromViewPoint:(NSPoint)viewPoint
                              inViewBounds:(NSRect)viewBounds {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink) {
        return CGPointZero;
    }
    NSPoint snapped = [self snappedViewPointFromViewPoint:viewPoint inViewBounds:viewBounds];
    CGSize deviceSize = sink.deviceSize;
    return [self clampPoint:[self viewToDevice:snapped viewBounds:viewBounds deviceSize:deviceSize]
                     toSize:deviceSize];
}

#pragma mark - 2. Trackpad 2-Finger Scroll -> 1:1 Touch Drag & Cmd+Swipe Nav

- (void)handleScrollWheel:(NSEvent *)event inView:(NSView *)view {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink || !event || !view) {
        return;
    }

    CGSize deviceSize = sink.deviceSize;
    if (deviceSize.width <= 0.0 || deviceSize.height <= 0.0) {
        return;
    }
    NSPoint viewPoint = [view convertPoint:event.locationInWindow fromView:nil];

    // Physical mouse wheel: fall back to standard scrcpy scroll event
    if (!event.hasPreciseScrollingDeltas) {
        CGPoint pt = [self resolvedDevicePointFromViewPoint:viewPoint inView:view sink:sink];
        [sink sendScrollAtPoint:pt
                        hScroll:(float)event.scrollingDeltaX
                        vScroll:(float)event.scrollingDeltaY];
        return;
    }

    // Ignore macOS momentum coasting so Android's native fling physics runs cleanly
    if (event.momentumPhase != NSEventPhaseNone && event.phase == NSEventPhaseNone) {
        return;
    }

    // Smooth-scrolling mice can set hasPreciseScrollingDeltas=YES with no trackpad phases;
    // avoid leaving kScrollPointerId stuck DOWN with no NSEventPhaseEnded.
    if (event.phase == NSEventPhaseNone && event.momentumPhase == NSEventPhaseNone) {
        CGPoint pt = [self resolvedDevicePointFromViewPoint:viewPoint inView:view sink:sink];
        [sink sendScrollAtPoint:pt
                        hScroll:(float)event.scrollingDeltaX
                        vScroll:(float)event.scrollingDeltaY];
        return;
    }

    // Command + 2-finger swipe -> System Navigation (zero macOS conflict)
    if ((event.modifierFlags & NSEventModifierFlagCommand) != 0) {
        [self handleCommandNavigationSwipe:event];
        return;
    }

    switch (event.phase) {
        case NSEventPhaseBegan: {
            if (_isScrollTouchActive) {
                [sink sendTouchWithAction:MirrorTouchActionCancel
                                pointerId:kScrollPointerId
                                    point:_scrollTouchPoint
                                 pressure:0.0f];
                _isScrollTouchActive = NO;
            }
            _scrollTouchPoint = [self resolvedDevicePointFromViewPoint:viewPoint inView:view sink:sink];
            _isScrollTouchActive = YES;
            [sink sendTouchWithAction:MirrorTouchActionDown
                            pointerId:kScrollPointerId
                                point:_scrollTouchPoint
                             pressure:1.0f];
            if (event.scrollingDeltaX != 0.0 || event.scrollingDeltaY != 0.0) {
                CGPoint delta = [self resolvedDeviceDeltaForScrollDelta:CGPointMake(event.scrollingDeltaX, event.scrollingDeltaY)
                                                                 inView:view
                                                                   sink:sink];
                _scrollTouchPoint.x += delta.x;
                _scrollTouchPoint.y += delta.y;
                _scrollTouchPoint = [self clampPoint:_scrollTouchPoint toSize:deviceSize];
                [sink sendTouchWithAction:MirrorTouchActionMove
                                pointerId:kScrollPointerId
                                    point:_scrollTouchPoint
                                 pressure:1.0f];
            }
            break;
        }

        case NSEventPhaseChanged: {
            if (!_isScrollTouchActive) {
                _scrollTouchPoint = [self resolvedDevicePointFromViewPoint:viewPoint inView:view sink:sink];
                _isScrollTouchActive = YES;
                [sink sendTouchWithAction:MirrorTouchActionDown
                                pointerId:kScrollPointerId
                                    point:_scrollTouchPoint
                                 pressure:1.0f];
            }
            // In AppKit with Natural Scrolling ON, pushing fingers up produces negative scrollingDeltaY,
            // matching Android's top-left origin (up = negative dy).
            CGPoint delta = [self resolvedDeviceDeltaForScrollDelta:CGPointMake(event.scrollingDeltaX, event.scrollingDeltaY)
                                                             inView:view
                                                               sink:sink];
            _scrollTouchPoint.x += delta.x;
            _scrollTouchPoint.y += delta.y;
            _scrollTouchPoint = [self clampPoint:_scrollTouchPoint toSize:deviceSize];
            [sink sendTouchWithAction:MirrorTouchActionMove
                            pointerId:kScrollPointerId
                                point:_scrollTouchPoint
                             pressure:1.0f];
            break;
        }

        case NSEventPhaseEnded: {
            if (_isScrollTouchActive) {
                [sink sendTouchWithAction:MirrorTouchActionUp
                                pointerId:kScrollPointerId
                                    point:_scrollTouchPoint
                                 pressure:0.0f];
                _isScrollTouchActive = NO;
            }
            break;
        }

        case NSEventPhaseCancelled: {
            if (_isScrollTouchActive) {
                [sink sendTouchWithAction:MirrorTouchActionCancel
                                pointerId:kScrollPointerId
                                    point:_scrollTouchPoint
                                 pressure:0.0f];
                _isScrollTouchActive = NO;
            }
            break;
        }

        default:
            break;
    }
}

- (void)handleCommandNavigationSwipe:(NSEvent *)event {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink) {
        return;
    }

    if (_isScrollTouchActive || self.isMultiTouchActive) {
        [self cancelActiveTouches];
    }
    if (event.phase == NSEventPhaseBegan) {
        _cmdNavAccumX = 0.0;
        _cmdNavAccumY = 0.0;
        _cmdNavTriggered = NO;
        return;
    }

    if (event.phase == NSEventPhaseEnded || event.phase == NSEventPhaseCancelled) {
        _cmdNavAccumX = 0.0;
        _cmdNavAccumY = 0.0;
        _cmdNavTriggered = NO;
        return;
    }

    if (_cmdNavTriggered) {
        return;
    }

    _cmdNavAccumX += event.scrollingDeltaX;
    _cmdNavAccumY += event.scrollingDeltaY;

    if (fabs(_cmdNavAccumY) > fabs(_cmdNavAccumX) && fabs(_cmdNavAccumY) >= kCmdNavThreshold) {
        _cmdNavTriggered = YES;
        [self triggerHaptic];
        if (_cmdNavAccumY < 0.0) {
            // Swipe up -> Home
            if (_useNativeHomeFlick) {
                [self performNativeHomeFlick];
            } else {
                [sink sendKeycode:kAndroidKeycodeHome];
            }
        } else {
            // Swipe down -> Recents
            [sink sendKeycode:kAndroidKeycodeAppSwitch];
        }
    } else if (fabs(_cmdNavAccumX) >= kCmdNavThreshold) {
        _cmdNavTriggered = YES;
        [self triggerHaptic];
        // Swipe left/right -> Back
        [sink sendKeycode:kAndroidKeycodeBack];
    }
}

- (void)performNativeHomeFlick {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink) {
        return;
    }
    CGSize size = sink.deviceSize;
    if (size.width <= 0.0 || size.height <= 0.0) {
        [sink sendKeycode:kAndroidKeycodeHome];
        return;
    }

    CGFloat midX = size.width * 0.5;
    CGFloat startY = MAX(size.height - 1.0, 0.0);
    CGFloat endY = size.height * 0.72;
    const int steps = 4;
    const int64_t stepIntervalNs = 15 * NSEC_PER_MSEC; // 4 * 15ms = 60ms total

    [sink sendTouchWithAction:MirrorTouchActionDown
                    pointerId:kHomeFlickPointerId
                        point:CGPointMake(midX, startY)
                     pressure:1.0f];

    __weak id<MirrorScrcpyInputSink> weakSink = sink;
    for (int i = 1; i <= steps; ++i) {
        CGFloat t = (CGFloat)i / (CGFloat)steps;
        CGPoint pt = CGPointMake(midX, startY + (endY - startY) * t);
        BOOL isLast = (i == steps);
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, stepIntervalNs * i),
                       dispatch_get_main_queue(), ^{
            id<MirrorScrcpyInputSink> strongSink = weakSink;
            if (!strongSink) {
                return;
            }
            [strongSink sendTouchWithAction:MirrorTouchActionMove
                                  pointerId:kHomeFlickPointerId
                                      point:pt
                                   pressure:1.0f];
            if (isLast) {
                [strongSink sendTouchWithAction:MirrorTouchActionUp
                                      pointerId:kHomeFlickPointerId
                                          point:pt
                                       pressure:0.0f];
            }
        });
    }
}

#pragma mark - 3. Trackpad 2-Finger Pinch & Rotate -> Dual-Finger Multitouch

- (void)handleMagnify:(NSEvent *)event inView:(NSView *)view {
    if (!event) {
        return;
    }
    [self updateMultiTouchWithEvent:event
                             inView:view
                         deltaScale:event.magnification
                      deltaAngleDeg:0.0
                           isRotate:NO];
}

- (void)handleRotate:(NSEvent *)event inView:(NSView *)view {
    if (!event) {
        return;
    }
    [self updateMultiTouchWithEvent:event
                             inView:view
                         deltaScale:0.0
                      deltaAngleDeg:(CGFloat)event.rotation
                           isRotate:YES];
}

- (void)updateMultiTouchWithEvent:(NSEvent *)event
                           inView:(NSView *)view
                       deltaScale:(CGFloat)deltaScale
                    deltaAngleDeg:(CGFloat)deltaAngleDeg
                         isRotate:(BOOL)isRotate {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink || !view) {
        return;
    }

    CGSize deviceSize = sink.deviceSize;
    if (deviceSize.width <= 0.0 || deviceSize.height <= 0.0) {
        return;
    }

    switch (event.phase) {
        case NSEventPhaseBegan: {
            BOOL wasActive = self.isMultiTouchActive;
            if (isRotate) {
                _isRotateActive = YES;
            } else {
                _isMagnifyActive = YES;
            }
            if (wasActive) {
                // Already active (e.g., simultaneous pinch + rotate); do not double-down
                return;
            }
            NSPoint viewPoint = [view convertPoint:event.locationInWindow fromView:nil];
            _multiTouchCenter = [self resolvedDevicePointFromViewPoint:viewPoint inView:view sink:sink];
            _multiTouchRadius = MIN(deviceSize.width, deviceSize.height) * 0.18;
            _multiTouchAngle = 0.0;

            CGPoint pA, pB;
            [self computeDualTouchPointsInSize:deviceSize outPointA:&pA outPointB:&pB];
            [sink sendTouchWithAction:MirrorTouchActionDown pointerId:kPinchPointerA point:pA pressure:1.0f];
            [sink sendTouchWithAction:MirrorTouchActionDown pointerId:kPinchPointerB point:pB pressure:1.0f];

            if (deltaScale != 0.0 || deltaAngleDeg != 0.0) {
                CGFloat maxRadius = MIN(deviceSize.width, deviceSize.height) * 0.48;
                CGFloat nextRadius = _multiTouchRadius * (1.0 + deltaScale);
                _multiTouchRadius = MAX(24.0, MIN(nextRadius, MAX(24.0, maxRadius)));
                _multiTouchAngle -= deltaAngleDeg * M_PI / 180.0;

                [self computeDualTouchPointsInSize:deviceSize outPointA:&pA outPointB:&pB];
                [sink sendTouchWithAction:MirrorTouchActionMove pointerId:kPinchPointerA point:pA pressure:1.0f];
                [sink sendTouchWithAction:MirrorTouchActionMove pointerId:kPinchPointerB point:pB pressure:1.0f];
            }
            break;
        }

        case NSEventPhaseChanged: {
            if (!self.isMultiTouchActive) {
                return;
            }
            CGFloat maxRadius = MIN(deviceSize.width, deviceSize.height) * 0.48;
            CGFloat nextRadius = _multiTouchRadius * (1.0 + deltaScale);
            _multiTouchRadius = MAX(24.0, MIN(nextRadius, MAX(24.0, maxRadius)));

            // AppKit rotation is CCW-positive; negate for Android's Y-down screen coordinates
            _multiTouchAngle -= deltaAngleDeg * M_PI / 180.0;

            CGPoint pA, pB;
            [self computeDualTouchPointsInSize:deviceSize outPointA:&pA outPointB:&pB];
            [sink sendTouchWithAction:MirrorTouchActionMove pointerId:kPinchPointerA point:pA pressure:1.0f];
            [sink sendTouchWithAction:MirrorTouchActionMove pointerId:kPinchPointerB point:pB pressure:1.0f];
            break;
        }

        case NSEventPhaseEnded:
        case NSEventPhaseCancelled: {
            if (!self.isMultiTouchActive) {
                return;
            }
            if (isRotate) {
                _isRotateActive = NO;
            } else {
                _isMagnifyActive = NO;
            }
            if (self.isMultiTouchActive) {
                // Keep pointers alive while the companion gesture is still active
                return;
            }
            MirrorTouchAction action = (event.phase == NSEventPhaseEnded)
                                     ? MirrorTouchActionUp
                                     : MirrorTouchActionCancel;
            CGPoint pA, pB;
            [self computeDualTouchPointsInSize:deviceSize outPointA:&pA outPointB:&pB];
            [sink sendTouchWithAction:action pointerId:kPinchPointerA point:pA pressure:0.0f];
            [sink sendTouchWithAction:action pointerId:kPinchPointerB point:pB pressure:0.0f];
            break;
        }

        default:
            break;
    }
}

#pragma mark - 4. Cancellation

- (void)cancelActiveTouches {
    id<MirrorScrcpyInputSink> sink = _sink;
    if (!sink) {
        _isScrollTouchActive = NO;
        _isMagnifyActive = NO;
        _isRotateActive = NO;
        return;
    }
    if (_isScrollTouchActive) {
        [sink sendTouchWithAction:MirrorTouchActionCancel
                        pointerId:kScrollPointerId
                            point:_scrollTouchPoint
                         pressure:0.0f];
        _isScrollTouchActive = NO;
    }
    if (self.isMultiTouchActive) {
        CGPoint pA, pB;
        [self computeDualTouchPointsInSize:sink.deviceSize outPointA:&pA outPointB:&pB];
        [sink sendTouchWithAction:MirrorTouchActionCancel pointerId:kPinchPointerA point:pA pressure:0.0f];
        [sink sendTouchWithAction:MirrorTouchActionCancel pointerId:kPinchPointerB point:pB pressure:0.0f];
        _isMagnifyActive = NO;
        _isRotateActive = NO;
    }
}

#pragma mark - Helpers

- (CGPoint)resolvedDevicePointFromViewPoint:(NSPoint)viewPoint
                                     inView:(NSView *)view
                                       sink:(id<MirrorScrcpyInputSink>)sink {
    if ([sink respondsToSelector:@selector(devicePointForViewPoint:inView:)]) {
        return [self clampPoint:[sink devicePointForViewPoint:viewPoint inView:view]
                         toSize:sink.deviceSize];
    }
    return [self clampPoint:[self viewToDevice:viewPoint viewBounds:view.bounds deviceSize:sink.deviceSize]
                     toSize:sink.deviceSize];
}

- (CGPoint)resolvedDeviceDeltaForScrollDelta:(CGPoint)delta
                                      inView:(NSView *)view
                                        sink:(id<MirrorScrcpyInputSink>)sink {
    if ([sink respondsToSelector:@selector(deviceDeltaForScrollDelta:inView:)]) {
        return [sink deviceDeltaForScrollDelta:delta inView:view];
    }
    CGSize deviceSize = sink.deviceSize;
    CGFloat scaleX = deviceSize.width / MAX(view.bounds.size.width, 1.0);
    CGFloat scaleY = deviceSize.height / MAX(view.bounds.size.height, 1.0);
    return CGPointMake(delta.x * scaleX, delta.y * scaleY);
}

- (void)computeDualTouchPointsInSize:(CGSize)size
                           outPointA:(CGPoint *)outA
                           outPointB:(CGPoint *)outB {
    CGFloat dx = cos(_multiTouchAngle) * _multiTouchRadius;
    CGFloat dy = sin(_multiTouchAngle) * _multiTouchRadius;
    *outA = [self clampPoint:CGPointMake(_multiTouchCenter.x - dx, _multiTouchCenter.y - dy) toSize:size];
    *outB = [self clampPoint:CGPointMake(_multiTouchCenter.x + dx, _multiTouchCenter.y + dy) toSize:size];
}

- (CGPoint)viewToDevice:(NSPoint)pt
             viewBounds:(NSRect)viewBounds
             deviceSize:(CGSize)deviceSize {
    CGFloat nx = pt.x / MAX(viewBounds.size.width, 1.0);
    // Flip AppKit bottom-left origin to Android top-left origin
    CGFloat ny = 1.0 - (pt.y / MAX(viewBounds.size.height, 1.0));
    return CGPointMake(nx * deviceSize.width, ny * deviceSize.height);
}

- (CGPoint)clampPoint:(CGPoint)pt toSize:(CGSize)size {
    CGFloat maxX = MAX(size.width - 1.0, 0.0);
    CGFloat maxY = MAX(size.height - 1.0, 0.0);
    return CGPointMake(MIN(MAX(pt.x, 0.0), maxX),
                       MIN(MAX(pt.y, 0.0), maxY));
}

- (void)triggerHaptic {
    [[NSHapticFeedbackManager defaultPerformer]
        performFeedbackPattern:NSHapticFeedbackPatternAlignment
               performanceTime:NSHapticFeedbackPerformanceTimeNow];
}

@end
