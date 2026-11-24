#import "ui_hud.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include "util/log.h"

static const char kOverlayControllerKey = 'c';
static __weak MirrorGuardHandoverPillHUD *s_activeHUD = nil;
static uint64_t s_hudAnimationId = 0;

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
    (void)point;
    return nil;
}

@end

void
show_handover_hud(enum handover_tier tier, NSWindow *targetWindow) {
    NSString *pillText = nil;

    switch (tier) {
        case HANDOVER_TIER_1_USB:
            pillText = @"⚡️ Handover: Switched to Wired USB (Tier 1)";
            break;
        case HANDOVER_TIER_2_HOTSPOT:
            pillText = @"📶 Handover: Switched to 5 GHz Hotspot (Tier 2)";
            break;
        case HANDOVER_TIER_3_WEBRTC:
            pillText = @"🌐 Handover: Switched to WebRTC DataChannel (Tier 3)";
            break;
        default:
            return;
    }

    LOGI("[HUD] %s", [pillText UTF8String]);

    dispatch_async(dispatch_get_main_queue(), ^{
        @autoreleasepool {
            NSWindow *win = targetWindow;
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

            __weak MirrorGuardHandoverPillHUD *weakHud = hud;

            // Smooth spring animation into view
            [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
                ctx.duration = 0.45;
                ctx.timingFunction = [CAMediaTimingFunction functionWithControlPoints:0.25 :1.2 :0.5 :1.0];
                weakHud.animator.frame = visibleFrame;
                weakHud.animator.alphaValue = 1.0;
            } completionHandler:^{
                MirrorGuardHandoverPillHUD *strongHud = weakHud;
                if (!strongHud) {
                    return;
                }

                // Subtle pulse animation
                CAKeyframeAnimation *pulse = [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
                pulse.values = @[@1.0, @1.04, @1.0];
                pulse.keyTimes = @[@0.0, @0.5, @1.0];
                pulse.duration = 0.25;
                pulse.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
                pulse.removedOnCompletion = YES;
                [strongHud.visualEffectView.layer addAnimation:pulse forKey:@"pulse"];

                // Stay for 2.5 seconds, then slide and fade out
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2.5 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                    if (s_hudAnimationId != animId) {
                        return; // Superseded by another notification
                    }
                    MirrorGuardHandoverPillHUD *dismissHud = weakHud;
                    if (!dismissHud) {
                        return;
                    }

                    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
                        ctx.duration = 0.35;
                        ctx.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseIn];
                        dismissHud.animator.frame = hiddenFrame;
                        dismissHud.animator.alphaValue = 0.0;
                    } completionHandler:^{
                        if (s_hudAnimationId == animId) {
                            [dismissHud removeFromSuperview];
                            if (s_activeHUD == dismissHud) {
                                s_activeHUD = nil;
                            }
                        }
                    }];
                });
            }];
        }
    });
}
