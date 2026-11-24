#import "ui_homebar.h"
#import <QuartzCore/QuartzCore.h>

@implementation MirrorGuardHomeBarView {
    NSView *_pill;
}

- (instancetype)initWithFrame:(NSRect)frameRect {
    self = [super initWithFrame:frameRect];
    if (self) {
        self.wantsLayer = YES;

        // Expanded interactive hit area around the 140x5 pill
        _pill = [[NSView alloc] initWithFrame:NSMakeRect(0, 7, frameRect.size.width, 5)];
        _pill.wantsLayer = YES;
        _pill.layer.cornerRadius = 2.5;
        _pill.layer.cornerCurve = kCACornerCurveContinuous;
        _pill.layer.masksToBounds = NO;
        _pill.layer.backgroundColor = [NSColor colorWithWhite:1.0 alpha:0.8].CGColor;
        _pill.layer.shadowColor = [NSColor blackColor].CGColor;
        _pill.layer.shadowOpacity = 0.55;
        _pill.layer.shadowOffset = CGSizeMake(0, -1);
        _pill.layer.shadowRadius = 3.0;
        [self addSubview:_pill];

        NSClickGestureRecognizer *click =
            [[NSClickGestureRecognizer alloc] initWithTarget:self action:@selector(handleClick:)];
        [self addGestureRecognizer:click];

        NSPanGestureRecognizer *pan =
            [[NSPanGestureRecognizer alloc] initWithTarget:self action:@selector(handlePan:)];
        [self addGestureRecognizer:pan];
    }
    return self;
}

- (void)handleClick:(NSClickGestureRecognizer *)recognizer {
    (void)recognizer;
    __weak NSView *weakPill = _pill;
    __weak MirrorGuardHomeBarView *weakSelf = self;

    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
        ctx.duration = 0.08;
        weakPill.animator.alphaValue = 0.4;
    } completionHandler:^{
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
            ctx.duration = 0.15;
            weakPill.animator.alphaValue = 1.0;
        }];
    }];

    MirrorGuardHomeBarView *strongSelf = weakSelf;
    if (strongSelf && strongSelf.onHomeTapped) {
        strongSelf.onHomeTapped();
    }
}

- (void)handlePan:(NSPanGestureRecognizer *)recognizer {
    if (recognizer.state == NSGestureRecognizerStateEnded) {
        CGPoint translation = [recognizer translationInView:self];
        // In Cocoa, Y goes up. Swipe up means positive Y.
        if (translation.y > 14.0) {
            if (self.onAppSwitchSwiped) {
                self.onAppSwitchSwiped();
            }
        }
    }
}

- (void)dealloc {
    _onHomeTapped = nil;
    _onAppSwitchSwiped = nil;
}

@end
