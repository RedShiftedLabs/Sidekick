#pragma once

#import <AppKit/AppKit.h>

@interface MirrorGuardStatusItemController : NSObject

@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, copy) NSString *deviceTitle;

@property (nonatomic, copy) void (^onPowerClicked)(void);
@property (nonatomic, copy) void (^onCloseClicked)(void);

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle;

- (void)setupStatusItem;
- (void)refreshMenu;
- (void)tearDown;

@end
