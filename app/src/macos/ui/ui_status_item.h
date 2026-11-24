#pragma once

#import <AppKit/AppKit.h>
#include "ui_macos.h"

@interface MirrorGuardStatusItemController : NSObject

@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, copy) NSString *deviceTitle;
@property (nonatomic, assign) enum handover_tier currentTier;
@property (nonatomic, assign) BOOL physicalDisplayOn;

// Device & Power Actions
@property (nonatomic, copy) void (^onPowerClicked)(void);
@property (nonatomic, copy) void (^onUnlockClicked)(void);
@property (nonatomic, copy) void (^onVolumeDownClicked)(void);
@property (nonatomic, copy) void (^onVolumeUpClicked)(void);
@property (nonatomic, copy) void (^onScreenshotClicked)(void);

// Navigation Actions
@property (nonatomic, copy) void (^onBackClicked)(void);
@property (nonatomic, copy) void (^onHomeClicked)(void);
@property (nonatomic, copy) void (^onAppSwitchClicked)(void);
@property (nonatomic, copy) void (^onExpandNotificationsClicked)(void);
@property (nonatomic, copy) void (^onPhoneFilesClicked)(void);

// Window Management
@property (nonatomic, copy) void (^onCloseClicked)(void);
@property (nonatomic, copy) void (^onMinimizeClicked)(void);
@property (nonatomic, copy) void (^onToggleFullScreenClicked)(void);

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle;

- (void)setupStatusItem;
- (void)refreshMenu;
- (void)updateTier:(enum handover_tier)tier;
- (void)tearDown;

@end
