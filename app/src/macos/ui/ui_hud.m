#import "ui_hud.h"
#import "ui_status_item.h"
#import "ui_spring.h"
#include "util/log.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

static const char kOverlayControllerKey = 'c';
static const char kTransferHudViewKey = 't';
static const char kTelemetryPillViewKey = 'p';
static enum handover_tier s_lastPresentedTier = HANDOVER_TIER_NONE;

@interface NSObject (MirrorGuardOverlayAccessor)
- (MirrorGuardStatusItemController *)statusItemController;
@end

@interface MirrorTransferHudView : NSVisualEffectView
@property(nonatomic, strong) NSTextField *label;
@property(nonatomic, strong) NSView *progressTrack;
@property(nonatomic, strong) NSView *progressFill;
@property(nonatomic, strong) NSButton *revealButton;
@property(nonatomic, copy) NSString *savedFilePath;
@property(nonatomic, assign) NSUInteger dismissGeneration;
@end

@implementation MirrorTransferHudView

- (instancetype)initWithFrame:(NSRect)frameRect {
  self = [super initWithFrame:frameRect];
  if (self) {
    self.wantsLayer = YES;
    self.material = sc_prefers_reduced_transparency()
                        ? NSVisualEffectMaterialWindowBackground
                        : NSVisualEffectMaterialHUDWindow;
    self.blendingMode = NSVisualEffectBlendingModeWithinWindow;
    self.state = NSVisualEffectStateActive;
    self.layer.cornerRadius = 14.0;
    self.layer.cornerCurve = kCACornerCurveContinuous;
    self.layer.masksToBounds = YES;
    self.layer.borderWidth = 0.75;
    self.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.2].CGColor;
    self.alphaValue = 0.0;

    _label = [NSTextField labelWithString:@""];
    _label.font = [NSFont systemFontOfSize:12.0 weight:NSFontWeightMedium];
    _label.textColor = [NSColor whiteColor];
    _label.alignment = NSTextAlignmentCenter;
    _label.lineBreakMode = NSLineBreakByTruncatingMiddle;
    [self addSubview:_label];

    _progressTrack = [[NSView alloc] initWithFrame:NSZeroRect];
    _progressTrack.wantsLayer = YES;
    _progressTrack.layer.backgroundColor =
        [NSColor colorWithWhite:1.0 alpha:0.2].CGColor;
    _progressTrack.layer.cornerRadius = 1.5;
    [self addSubview:_progressTrack];

    _progressFill = [[NSView alloc] initWithFrame:NSZeroRect];
    _progressFill.wantsLayer = YES;
    _progressFill.layer.backgroundColor = [NSColor systemBlueColor].CGColor;
    _progressFill.layer.cornerRadius = 1.5;
    [_progressTrack addSubview:_progressFill];

    _revealButton = [NSButton buttonWithTitle:@"Show"
                                       target:self
                                       action:@selector(onRevealClicked:)];
    _revealButton.bezelStyle = NSBezelStyleInline;
    _revealButton.font =
        [NSFont systemFontOfSize:11.0 weight:NSFontWeightSemibold];
    _revealButton.hidden = YES;
    [self addSubview:_revealButton];
  }
  return self;
}

- (void)onRevealClicked:(id)sender {
  (void)sender;
  if (_savedFilePath.length > 0) {
    NSURL *url = [NSURL fileURLWithPath:_savedFilePath];
    if (url) {
      [[NSWorkspace sharedWorkspace] activateFileViewerSelectingURLs:@[ url ]];
    }
  }
}

- (NSView *)hitTest:(NSPoint)point {
  if (!_revealButton.hidden) {
    NSPoint local = [self convertPoint:point fromView:self.superview];
    if (NSPointInRect(local, _revealButton.frame)) {
      return _revealButton;
    }
  }
  return nil;
}

- (void)updateText:(NSString *)text
          progress:(float)progress
            status:(enum sc_transfer_hud_status)status
         savedPath:(NSString *)savedPath
      parentBounds:(NSRect)parentBounds {
  _label.stringValue = text ?: @"";
  _savedFilePath = [savedPath copy];

  BOOL showReveal = (savedPath.length > 0 && status == SC_TRANSFER_HUD_SUCCESS);
  CGFloat maxWidth = MAX(200.0, MIN(parentBounds.size.width - 36.0, 320.0));
  CGFloat height = (status == SC_TRANSFER_HUD_PROGRESS) ? 44.0 : 34.0;
  CGFloat x = (parentBounds.size.width - maxWidth) * 0.5;
  CGFloat y = 24.0;
  self.frame = NSMakeRect(x, y, maxWidth, height);

  if (status == SC_TRANSFER_HUD_PROGRESS) {
    _label.alignment = NSTextAlignmentCenter;
    _label.textColor = [NSColor whiteColor];
    _label.frame = NSMakeRect(14.0, 18.0, maxWidth - 28.0, 18.0);
    _progressTrack.hidden = NO;
    _progressTrack.frame = NSMakeRect(16.0, 9.0, maxWidth - 32.0, 3.0);
    CGFloat clamped = MIN(1.0f, MAX(0.0f, progress));
    _progressFill.frame =
        NSMakeRect(0.0, 0.0, (maxWidth - 32.0) * clamped, 3.0);
    _progressFill.layer.backgroundColor = [NSColor systemBlueColor].CGColor;
    _revealButton.hidden = YES;
  } else if (showReveal) {
    _label.alignment = NSTextAlignmentLeft;
    _label.textColor = [NSColor whiteColor];
    _label.frame = NSMakeRect(14.0, 8.0, maxWidth - 76.0, 18.0);
    _progressTrack.hidden = YES;
    _revealButton.hidden = NO;
    _revealButton.frame = NSMakeRect(maxWidth - 58.0, 6.0, 48.0, 22.0);
  } else {
    _label.alignment = NSTextAlignmentCenter;
    _label.frame = NSMakeRect(14.0, 8.0, maxWidth - 28.0, 18.0);
    _progressTrack.hidden = YES;
    _revealButton.hidden = YES;
    _label.textColor = (status == SC_TRANSFER_HUD_ERROR)
                           ? [NSColor systemRedColor]
                           : [NSColor whiteColor];
  }
}

@end

@interface MirrorTelemetryPillView : NSVisualEffectView
@property(nonatomic, strong) NSTextField *label;
@property(nonatomic, assign) BOOL visible;
@end

@implementation MirrorTelemetryPillView

- (instancetype)initWithFrame:(NSRect)frameRect {
  self = [super initWithFrame:frameRect];
  if (self) {
    self.wantsLayer = YES;
    self.material = sc_prefers_reduced_transparency()
                        ? NSVisualEffectMaterialWindowBackground
                        : NSVisualEffectMaterialHUDWindow;
    self.blendingMode = NSVisualEffectBlendingModeWithinWindow;
    self.state = NSVisualEffectStateActive;
    self.layer.cornerRadius = 11.0;
    self.layer.cornerCurve = kCACornerCurveContinuous;
    self.layer.masksToBounds = YES;
    self.layer.borderWidth = 0.75;
    self.layer.borderColor = [NSColor colorWithWhite:1.0 alpha:0.16].CGColor;
    self.alphaValue = 0.0;

    _label = [NSTextField labelWithString:@"-- fps • -- Mbps • -- ms"];
    _label.font = [NSFont monospacedDigitSystemFontOfSize:10.5 weight:NSFontWeightMedium];
    _label.textColor = [NSColor colorWithWhite:0.94 alpha:0.95];
    _label.alignment = NSTextAlignmentCenter;
    [self addSubview:_label];
  }
  return self;
}

- (NSView *)hitTest:(NSPoint)point {
  (void)point;
  return nil;
}

- (void)layoutInParentBounds:(NSRect)bounds {
  CGFloat width = MIN(290.0, MAX(150.0, bounds.size.width - 28.0));
  CGFloat height = 24.0;
  self.frame = NSMakeRect(14.0, 14.0, width, height);
  _label.frame = NSMakeRect(8.0, 4.0, width - 16.0, 16.0);
}

@end

static NSWindow *resolve_target_window(NSWindow *targetWindow) {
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
  return win;
}

static void present_transfer_hud(NSString *message, float progress,
                                 enum sc_transfer_hud_status status,
                                 NSString *savedPath, double dismissDelaySec,
                                 NSWindow *targetWindow) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = resolve_target_window(targetWindow);
      NSView *contentView = win.contentView;
      if (!win || !contentView) {
        return;
      }

      MirrorTransferHudView *hud =
          objc_getAssociatedObject(win, &kTransferHudViewKey);
      if (!hud) {
        hud = [[MirrorTransferHudView alloc] initWithFrame:NSZeroRect];
        objc_setAssociatedObject(win, &kTransferHudViewKey, hud,
                                 OBJC_ASSOCIATION_RETAIN_NONATOMIC);
      }
      [contentView addSubview:hud positioned:NSWindowAbove relativeTo:nil];

      hud.dismissGeneration += 1;
      NSUInteger gen = hud.dismissGeneration;
      [hud updateText:message
              progress:progress
                status:status
             savedPath:savedPath
          parentBounds:contentView.bounds];

      if (sc_prefers_reduced_motion()) {
        hud.alphaValue = 1.0;
      } else {
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
          ctx.duration = 0.14;
          hud.animator.alphaValue = 1.0;
        }];
      }

      if (status != SC_TRANSFER_HUD_PROGRESS && dismissDelaySec > 0.0) {
        __weak MirrorTransferHudView *weakHud = hud;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW,
                                     (int64_t)(dismissDelaySec * NSEC_PER_SEC)),
                       dispatch_get_main_queue(), ^{
                         MirrorTransferHudView *strongHud = weakHud;
                         if (!strongHud || strongHud.dismissGeneration != gen) {
                           return;
                         }
                         [NSAnimationContext
                             runAnimationGroup:^(NSAnimationContext *ctx) {
                               ctx.duration = 0.22;
                               strongHud.animator.alphaValue = 0.0;
                             }
                             completionHandler:^{
                               if (strongHud.dismissGeneration == gen) {
                                 [strongHud removeFromSuperview];
                               }
                             }];
                       });
      }
    }
  });
}

void show_handover_hud(enum handover_tier tier, NSWindow *targetWindow) {
  if (tier == HANDOVER_TIER_NONE) {
    return;
  }

  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = resolve_target_window(targetWindow);
      if (!win) {
        return;
      }

      id overlay = objc_getAssociatedObject(win, &kOverlayControllerKey);
      if (overlay &&
          [overlay respondsToSelector:@selector(statusItemController)]) {
        MirrorGuardStatusItemController *statusItem =
            [(id)overlay statusItemController];
        if (statusItem) {
          [statusItem updateTier:tier];
        }
      }

      if (tier != s_lastPresentedTier) {
        s_lastPresentedTier = tier;
        NSString *msg = (tier == HANDOVER_TIER_1_USB)
                            ? @"Wired USB (Tier 1)"
                            : @"5 GHz Hotspot (Tier 2)";
        present_transfer_hud(msg, 1.0f, SC_TRANSFER_HUD_SUCCESS, nil, 1.8, win);
      }
    }
  });
}

void show_transfer_hud(NSString *filename, float progress,
                       enum sc_transfer_hud_status status,
                       NSWindow *targetWindow) {
  NSString *nameCopy = [filename copy] ?: @"file";
  NSString *message = nil;
  double delay = 0.0;
  if (status == SC_TRANSFER_HUD_PROGRESS) {
    int pct = (int)(MIN(1.0f, MAX(0.0f, progress)) * 100.0f + 0.5f);
    message =
        [NSString stringWithFormat:@"Transferring %@ (%d%%)", nameCopy, pct];
  } else if (status == SC_TRANSFER_HUD_SUCCESS) {
    message = [NSString stringWithFormat:@"Sent %@", nameCopy];
    delay = 1.8;
  } else {
    message = [NSString stringWithFormat:@"Transfer failed: %@", nameCopy];
    delay = 2.5;
  }
  present_transfer_hud(message, progress, status, nil, delay, targetWindow);
}

void show_received_file_hud(NSString *savedPath, NSWindow *targetWindow) {
  NSString *name = [savedPath lastPathComponent] ?: @"file";
  NSString *message = [NSString stringWithFormat:@"Received %@", name];
  dispatch_async(dispatch_get_main_queue(), ^{
    [[NSHapticFeedbackManager defaultPerformer]
        performFeedbackPattern:NSHapticFeedbackPatternAlignment
               performanceTime:NSHapticFeedbackPerformanceTimeNow];
  });
  present_transfer_hud(message, 1.0f, SC_TRANSFER_HUD_SUCCESS, savedPath, 4.5,
                       targetWindow);
}

void show_clipboard_hud(BOOL fromPhone, NSWindow *targetWindow) {
  NSString *msg = fromPhone ? @"Clipboard synced from Phone" : @"Clipboard sent to Phone";
  present_transfer_hud(msg, 1.0f, SC_TRANSFER_HUD_SUCCESS, nil, 1.4, targetWindow);
}

void show_status_toast_hud(NSString *message, NSWindow *targetWindow) {
  if (!message || message.length == 0) {
    return;
  }
  present_transfer_hud(message, 1.0f, SC_TRANSFER_HUD_SUCCESS, nil, 1.8, targetWindow);
}

void show_error_toast_hud(NSString *message, NSWindow *targetWindow) {
  if (!message || message.length == 0) {
    return;
  }
  present_transfer_hud(message, 0.0f, SC_TRANSFER_HUD_ERROR, nil, 2.2, targetWindow);
}

void toggle_telemetry_overlay(NSWindow *targetWindow) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = resolve_target_window(targetWindow);
      NSView *contentView = win.contentView;
      if (!win || !contentView) {
        return;
      }
      MirrorTelemetryPillView *pill = objc_getAssociatedObject(win, &kTelemetryPillViewKey);
      if (!pill) {
        pill = [[MirrorTelemetryPillView alloc] initWithFrame:NSZeroRect];
        objc_setAssociatedObject(win, &kTelemetryPillViewKey, pill, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
      }
      pill.visible = !pill.visible;
      if (pill.visible) {
        [pill layoutInParentBounds:contentView.bounds];
        [contentView addSubview:pill positioned:NSWindowAbove relativeTo:nil];
        sc_spring_animate_layer(pill.layer, @"opacity", @1.0, ScSpringPresetDefault, nil);
        pill.alphaValue = 1.0;
      } else {
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *ctx) {
          ctx.duration = 0.16;
          pill.animator.alphaValue = 0.0;
        } completionHandler:^{
          if (!pill.visible) {
            [pill removeFromSuperview];
          }
        }];
      }
    }
  });
}

void update_telemetry_overlay(double fps, double bitrateKbps, double rttMs,
                              NSString *tierLabel, NSWindow *targetWindow) {
  dispatch_async(dispatch_get_main_queue(), ^{
    @autoreleasepool {
      NSWindow *win = resolve_target_window(targetWindow);
      if (!win) {
        return;
      }
      MirrorTelemetryPillView *pill = objc_getAssociatedObject(win, &kTelemetryPillViewKey);
      if (!pill || !pill.visible) {
        return;
      }
      NSString *mbpsStr = (bitrateKbps >= 0.0)
                              ? [NSString stringWithFormat:@"%.1f Mbps", bitrateKbps / 1000.0]
                              : @"-- Mbps";
      NSString *fpsStr = (fps >= 0.0) ? [NSString stringWithFormat:@"%.0f fps", fps] : @"-- fps";
      NSString *rttStr = (rttMs > 0.0) ? [NSString stringWithFormat:@"%.0f ms", rttMs] : @"-- ms";
      NSString *text = tierLabel.length > 0
                           ? [NSString stringWithFormat:@"%@ • %@ • %@ • %@", tierLabel, fpsStr, mbpsStr, rttStr]
                           : [NSString stringWithFormat:@"%@ • %@ • %@", fpsStr, mbpsStr, rttStr];
      pill.label.stringValue = text;
      if (win.contentView) {
        [pill layoutInParentBounds:win.contentView.bounds];
      }
    }
  });
}
