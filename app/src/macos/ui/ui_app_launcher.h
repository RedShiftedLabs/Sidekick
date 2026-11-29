#pragma once

#include <stdint.h>

#ifdef __OBJC__
#import <AppKit/AppKit.h>

struct sc_controller;

@interface MirrorAppLauncherPopoverController : NSObject

@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) void (^onLaunchVirtualDisplay)(NSString *packageName, NSString *appName);

- (instancetype)initWithController:(struct sc_controller *)controller;
- (void)togglePopoverRelativeToView:(NSView *)anchorView;
- (void)close;
- (void)detachController;

@end
#endif

#ifdef __cplusplus
extern "C" {
#endif

void
ui_macos_on_app_list_received(uint32_t request_id, const char *json);

#ifdef __cplusplus
}
#endif
