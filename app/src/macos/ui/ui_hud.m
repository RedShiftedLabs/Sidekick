#import "ui_hud.h"
#import "ui_status_item.h"
#import <objc/runtime.h>
#include "util/log.h"

static const char kOverlayControllerKey = 'c';

@interface NSObject (MirrorGuardOverlayAccessor)
- (MirrorGuardStatusItemController *)statusItemController;
@end

void
show_handover_hud(enum handover_tier tier, NSWindow *targetWindow) {
    if (tier == HANDOVER_TIER_NONE) {
        return;
    }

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
            if (!win) {
                return;
            }

            id overlay = objc_getAssociatedObject(win, &kOverlayControllerKey);
            if (overlay && [overlay respondsToSelector:@selector(statusItemController)]) {
                MirrorGuardStatusItemController *statusItem = [(id)overlay statusItemController];
                if (statusItem) {
                    [statusItem updateTier:tier];
                }
            }
        }
    });
}
