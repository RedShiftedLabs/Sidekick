#pragma once

#import <AppKit/AppKit.h>

@interface MirrorGuardHomeBarView : NSView

@property (nonatomic, copy) void (^onHomeTapped)(void);
@property (nonatomic, copy) void (^onAppSwitchSwiped)(void);

- (instancetype)initWithFrame:(NSRect)frameRect;

@end
