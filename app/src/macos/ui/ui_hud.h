#pragma once

#import <AppKit/AppKit.h>
#include "ui_macos.h"

@interface MirrorGuardHandoverPillHUD : NSView

@property (nonatomic, strong) NSVisualEffectView *visualEffectView;
@property (nonatomic, strong) NSTextField *label;

- (instancetype)initWithFrame:(NSRect)frame text:(NSString *)text;

@end

void
show_handover_hud(enum handover_tier tier, NSWindow *targetWindow);
