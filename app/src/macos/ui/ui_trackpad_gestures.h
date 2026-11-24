#pragma once

#import <AppKit/AppKit.h>
#include <stdint.h>

typedef NS_ENUM(uint8_t, MirrorTouchAction) {
    MirrorTouchActionDown   = 0,
    MirrorTouchActionUp     = 1,
    MirrorTouchActionMove   = 2,
    MirrorTouchActionCancel = 3,
};

@protocol MirrorScrcpyInputSink <NSObject>
@property (nonatomic, readonly) CGSize deviceSize;
- (void)sendTouchWithAction:(MirrorTouchAction)action
                  pointerId:(uint64_t)pointerId
                      point:(CGPoint)point
                   pressure:(float)pressure;
- (void)sendScrollAtPoint:(CGPoint)point
                  hScroll:(float)hScroll
                  vScroll:(float)vScroll;
- (void)sendKeycode:(int32_t)keycode;
@optional
- (CGPoint)devicePointForViewPoint:(NSPoint)viewPoint inView:(NSView *)view;
- (CGPoint)deviceDeltaForScrollDelta:(CGPoint)scrollDelta inView:(NSView *)view;
@end

@interface MirrorTrackpadGestureController : NSObject

@property (nonatomic, weak) id<MirrorScrcpyInputSink> sink;

/// When YES, Cmd + 2-finger swipe up injects a fast bottom-edge upward touch flick
/// to trigger Android's native gesture-nav home animation instead of KEYCODE_HOME.
/// Defaults to NO (KEYCODE_HOME) for compatibility across both gesture and 3-button nav.
@property (nonatomic, assign) BOOL useNativeHomeFlick;

@property (nonatomic, readonly) BOOL isScrollTouchActive;
@property (nonatomic, readonly) BOOL isMultiTouchActive;

- (instancetype)initWithSink:(id<MirrorScrcpyInputSink>)sink;

/// Clamps near-edge view coordinates (within 10 pt) to the exact view boundary
/// so Android's native edge gesture recognizers catch click-drags reliably.
- (NSPoint)snappedViewPointFromViewPoint:(NSPoint)viewPoint
                            inViewBounds:(NSRect)viewBounds;

/// Converts and snaps a near-edge view point directly to Android device coordinates.
- (CGPoint)snappedDevicePointFromViewPoint:(NSPoint)viewPoint
                              inViewBounds:(NSRect)viewBounds;

/// Translates precision 2-finger trackpad scroll into 1:1 synthetic touch drag,
/// Cmd + 2-finger swipes into Android navigation, and physical mouse wheel into
/// standard scrcpy scroll events.
- (void)handleScrollWheel:(NSEvent *)event inView:(NSView *)view;

/// Translates 2-finger trackpad pinch into dual-finger multitouch.
- (void)handleMagnify:(NSEvent *)event inView:(NSView *)view;

/// Translates 2-finger trackpad rotate into dual-finger multitouch.
- (void)handleRotate:(NSEvent *)event inView:(NSView *)view;

/// Cancels any active synthetic scroll or multitouch pointers (call on windowDidResignKey).
- (void)cancelActiveTouches;

@end
