#pragma once

#import <AppKit/AppKit.h>

@interface MirrorBottomEdgeIndicatorView : NSVisualEffectView

- (instancetype)initWithFrame:(NSRect)frameRect;
- (void)updateWithProgress:(CGFloat)progress isRecents:(BOOL)isRecents;
- (void)pulse;
- (void)dismissAnimated;

@end

@interface MirrorWindowPiPController : NSObject

@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign, readonly) BOOL isPiPMode;
@property (nonatomic, copy) void (^onPiPChanged)(BOOL isPiP);

- (instancetype)initWithWindow:(NSWindow *)window;
- (void)togglePiP;
- (void)setPiPEnabled:(BOOL)enabled;
- (void)exitPiPWithoutAnimation;
- (void)handleDragEndedWithVelocity:(CGPoint)velocityPtPerSec;
- (void)snapToNearestCornerAnimated:(BOOL)animated;

@end
