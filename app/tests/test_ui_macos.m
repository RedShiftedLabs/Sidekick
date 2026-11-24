#import <AppKit/AppKit.h>
#include <assert.h>
#include <string.h>

#import "macos/ui/ui_macos.h"
#import "macos/ui/ui_toolbar.h"
#import "macos/ui/ui_homebar.h"
#import "macos/ui/ui_hud.h"
#import "macos/ui/ui_internal.h"
#import "macos/ui/ui_menu.h"
#import "macos/ui/ui_status_item.h"

#include "controller.h"
#include "control_msg.h"

@interface MirrorGuardToolbarController (Testing)
- (void)onCloseClicked:(id)sender;
- (void)onMinClicked:(id)sender;
- (void)onZoomClicked:(id)sender;
- (void)onDisplayPowerToggleClicked:(id)sender;
- (void)onUnlockActionClicked:(id)sender;
- (void)onBackClicked:(id)sender;
- (void)onHomeClicked:(id)sender;
- (void)onAppSwitchClicked:(id)sender;
- (void)mouseEntered:(NSEvent *)event;
- (void)mouseExited:(NSEvent *)event;
@end

@interface MirrorGuardHomeBarView (Testing)
- (void)handleClick:(NSClickGestureRecognizer *)recognizer;
- (void)handlePan:(NSPanGestureRecognizer *)recognizer;
@end

@interface MirrorGuardOverlayController : NSObject
@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) NSString *deviceTitle;
@property (nonatomic, strong) MirrorGuardToolbarController *toolbarController;
@property (nonatomic, strong) MirrorGuardHomeBarView *homeBar;
- (instancetype)initWithWindow:(NSWindow *)window
                    controller:(struct sc_controller *)controller
                         title:(NSString *)title;
- (BOOL)isFullScreen;
- (void)updateLayout;
- (void)performClose:(id)sender;
- (void)miniaturize:(id)sender;
- (void)toggleFullScreen:(id)sender;
- (void)zoom:(id)sender;
- (NSEvent *)processGestureEvent:(NSEvent *)event;
@end

@interface MockFullScreenOverlay : MirrorGuardOverlayController
@property (nonatomic, assign) BOOL mockFullScreen;
@end

@implementation MockFullScreenOverlay
- (BOOL)isFullScreen {
    return _mockFullScreen;
}
@end

static struct sc_control_msg s_last_msg;
static int s_msg_count = 0;

bool
sc_controller_push_msg(struct sc_controller *controller,
                       const struct sc_control_msg *msg) {
    (void) controller;
    s_last_msg = *msg;
    s_msg_count++;
    return true;
}

static void
test_toolbar_controller_lifecycle(void) {
    @autoreleasepool {
        NSRect winRect = NSMakeRect(100, 100, 400, 800);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:winRect
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        assert(window != nil);

        MirrorGuardToolbarController *controller =
            [[MirrorGuardToolbarController alloc] initWithWindow:window
                                                     deviceTitle:@"Test Phone"];
        assert(controller != nil);
        assert(controller.toolbar != nil);
        assert(controller.topTrackingView != nil);

        [controller updateLayoutWithBounds:winRect];
        assert(controller.toolbar.frame.size.width > 0);

        // Action callback verification
        __block BOOL closeClicked = NO;
        __block BOOL minClicked = NO;
        __block BOOL zoomClicked = NO;
        __block BOOL powerToggled = NO;
        __block BOOL unlockClicked = NO;
        __block BOOL backClicked = NO;
        __block BOOL homeClicked = NO;
        __block BOOL appSwitchClicked = NO;

        controller.onClose = ^{ closeClicked = YES; };
        controller.onMinimize = ^{ minClicked = YES; };
        controller.onZoom = ^{ zoomClicked = YES; };
        controller.onDisplayPowerToggle = ^{ powerToggled = YES; };
        controller.onUnlock = ^{ unlockClicked = YES; };
        controller.onBack = ^{ backClicked = YES; };
        controller.onHome = ^{ homeClicked = YES; };
        controller.onAppSwitch = ^{ appSwitchClicked = YES; };

        [controller onCloseClicked:nil];
        assert(closeClicked);
        [controller onMinClicked:nil];
        assert(minClicked);
        [controller onZoomClicked:nil];
        assert(zoomClicked);
        [controller onDisplayPowerToggleClicked:nil];
        assert(powerToggled);
        [controller onUnlockActionClicked:nil];
        assert(unlockClicked);
        [controller onBackClicked:nil];
        assert(backClicked);
        [controller onHomeClicked:nil];
        assert(homeClicked);
        [controller onAppSwitchClicked:nil];
        assert(appSwitchClicked);

        controller.deviceTitle = @"Pixel 9 Pro XL Extended Edition";
        assert([controller.deviceTitle containsString:@"Pixel 9 Pro"]);

        // Test hover and animation transitions
        [controller mouseEntered:nil];
        [controller mouseExited:nil];
        [controller showToolbarAnimated];
        [controller hideToolbarAnimated];
        [controller invalidateTimer];
    }
}

static void
test_homebar_interaction(void) {
    @autoreleasepool {
        NSRect barFrame = NSMakeRect(0, 0, 140, 24);
        MirrorGuardHomeBarView *homeBar = [[MirrorGuardHomeBarView alloc] initWithFrame:barFrame];
        assert(homeBar != nil);

        __block BOOL homeTapped = NO;
        __block BOOL appSwitched = NO;

        homeBar.onHomeTapped = ^{ homeTapped = YES; };
        homeBar.onAppSwitchSwiped = ^{ appSwitched = YES; };

        // Test tap simulation
        [homeBar handleClick:[[NSClickGestureRecognizer alloc] init]];
        assert(homeTapped);
        assert(!appSwitched);

        assert(homeBar.gestureRecognizers.count >= 2);
    }
}

static void
test_control_msg_injections(void) {
    @autoreleasepool {
        struct sc_controller dummy_ctrl;

        // Test Expand Notification Panel
        s_msg_count = 0;
        expand_notification_panel(&dummy_ctrl);
        assert(s_msg_count == 1);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_EXPAND_NOTIFICATION_PANEL);

        // Test Touch Cancel
        s_msg_count = 0;
        cancel_touch(&dummy_ctrl);
        assert(s_msg_count == 1);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT);
        assert(s_last_msg.inject_touch_event.action == AMOTION_EVENT_ACTION_CANCEL);

        // Test Display Power
        s_msg_count = 0;
        set_display_power(&dummy_ctrl, false);
        assert(s_msg_count == 1);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER);
        assert(s_last_msg.set_display_power.on == false);

        set_display_power(&dummy_ctrl, true);
        assert(s_msg_count == 2);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER);
        assert(s_last_msg.set_display_power.on == true);

        // Test Keycode injection (Down + Up)
        s_msg_count = 0;
        inject_single_keycode(&dummy_ctrl, AKEYCODE_BACK);
        assert(s_msg_count == 2);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_INJECT_KEYCODE);
        assert(s_last_msg.inject_keycode.keycode == AKEYCODE_BACK);
        assert(s_last_msg.inject_keycode.action == AKEY_EVENT_ACTION_UP);
    }
}

static void
test_window_overlay_and_fullscreen(void) {
    @autoreleasepool {
        NSRect winRect = NSMakeRect(100, 100, 400, 800);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:winRect
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        struct sc_controller dummy_ctrl;

        MockFullScreenOverlay *overlay =
            [[MockFullScreenOverlay alloc] initWithWindow:window
                                               controller:&dummy_ctrl
                                                    title:@"Test Mirror"];
        assert(overlay != nil);

        // Default window content corner radius should be 24.0
        assert(window.contentView.layer.cornerRadius == 24.0);

        // Standard actions
        [overlay miniaturize:nil];
        [overlay zoom:nil];

        // Test layout update under normal mode
        [overlay updateLayout];
        assert(window.contentView.layer.cornerRadius == 24.0);

        // Simulate Full Screen mode
        overlay.mockFullScreen = YES;
        [overlay updateLayout];
        // In full screen, corners should be squared (0.0) to fill monitor edge-to-edge
        assert(window.contentView.layer.cornerRadius == 0.0);

        // Restore windowed mode
        overlay.mockFullScreen = NO;
        [overlay updateLayout];
        assert(window.contentView.layer.cornerRadius == 24.0);
    }
}

static void
test_menubar_status_item(void) {
    @autoreleasepool {
        NSRect winRect = NSMakeRect(100, 100, 400, 800);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:winRect
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        MirrorGuardStatusItemController *statusItem =
            [[MirrorGuardStatusItemController alloc] initWithWindow:window
                                                        deviceTitle:@"Pixel 9"];
        assert(statusItem != nil);

        __block BOOL powerCalled = NO;
        __block BOOL unlockCalled = NO;
        __block BOOL volDownCalled = NO;
        __block BOOL volUpCalled = NO;
        __block BOOL screenshotCalled = NO;
        __block BOOL homeCalled = NO;
        __block BOOL backCalled = NO;
        __block BOOL appSwitchCalled = NO;
        __block BOOL notifCalled = NO;

        statusItem.onPowerClicked = ^{ powerCalled = YES; };
        statusItem.onUnlockClicked = ^{ unlockCalled = YES; };
        statusItem.onVolumeDownClicked = ^{ volDownCalled = YES; };
        statusItem.onVolumeUpClicked = ^{ volUpCalled = YES; };
        statusItem.onScreenshotClicked = ^{ screenshotCalled = YES; };
        statusItem.onHomeClicked = ^{ homeCalled = YES; };
        statusItem.onBackClicked = ^{ backCalled = YES; };
        statusItem.onAppSwitchClicked = ^{ appSwitchCalled = YES; };
        statusItem.onExpandNotificationsClicked = ^{ notifCalled = YES; };

        [statusItem setupStatusItem];

        // Trigger action callbacks
        statusItem.onPowerClicked();
        assert(powerCalled);
        statusItem.onUnlockClicked();
        assert(unlockCalled);
        statusItem.onVolumeDownClicked();
        assert(volDownCalled);
        statusItem.onVolumeUpClicked();
        assert(volUpCalled);
        statusItem.onScreenshotClicked();
        assert(screenshotCalled);
        statusItem.onHomeClicked();
        assert(homeCalled);
        statusItem.onBackClicked();
        assert(backCalled);
        statusItem.onAppSwitchClicked();
        assert(appSwitchCalled);
        statusItem.onExpandNotificationsClicked();
        assert(notifCalled);

        // Update tiers
        [statusItem updateTier:HANDOVER_TIER_2_HOTSPOT];
        assert(statusItem.currentTier == HANDOVER_TIER_2_HOTSPOT);

        [statusItem updateTier:HANDOVER_TIER_3_WEBRTC];
        assert(statusItem.currentTier == HANDOVER_TIER_3_WEBRTC);

        [statusItem updateTier:HANDOVER_TIER_1_USB];
        assert(statusItem.currentTier == HANDOVER_TIER_1_USB);

        [statusItem tearDown];
    }
}

static void
test_hud_function_call(void) {
    @autoreleasepool {
        ui_macos_show_handover_hud(HANDOVER_TIER_1_USB);
        ui_macos_show_handover_hud(HANDOVER_TIER_2_HOTSPOT);
        ui_macos_show_handover_hud(HANDOVER_TIER_3_WEBRTC);
        ui_macos_show_handover_hud(HANDOVER_TIER_NONE);
    }
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    [NSApplication sharedApplication];

    test_toolbar_controller_lifecycle();
    test_homebar_interaction();
    test_control_msg_injections();
    test_window_overlay_and_fullscreen();
    test_menubar_status_item();
    test_hud_function_call();

    return 0;
}
