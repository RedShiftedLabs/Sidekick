#import <AppKit/AppKit.h>
#import <CoreVideo/CoreVideo.h>
#include <assert.h>
#include <string.h>

#import "macos/ui/ui_macos.h"
#import "macos/ui/ui_toolbar.h"
#import "macos/ui/ui_hud.h"
#import "macos/ui/ui_internal.h"
#import "macos/ui/ui_menu.h"
#import "macos/ui/ui_status_item.h"
#import "macos/ui/ui_display_view.h"
#import "macos/ui/ui_input_bridge.h"
#import "macos/ui/ui_trackpad_gestures.h"
#import "macos/ui/ui_app_launcher.h"
#import "macos/ui/ui_phone_files.h"
#import "macos/ui/ui_window_effects.h"

#include "controller.h"
#include "control_msg.h"
#include "input_manager.h"
#include "screen.h"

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

@interface MirrorGuardOverlayController : NSObject
@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) NSString *deviceTitle;
@property (nonatomic, strong) MirrorGuardToolbarController *toolbarController;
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

@interface MockTrackpadEvent : NSObject
@property (nonatomic, assign) NSPoint locationInWindow;
@property (nonatomic, assign) BOOL hasPreciseScrollingDeltas;
@property (nonatomic, assign) CGFloat scrollingDeltaX;
@property (nonatomic, assign) CGFloat scrollingDeltaY;
@property (nonatomic, assign) NSEventPhase phase;
@property (nonatomic, assign) NSEventPhase momentumPhase;
@property (nonatomic, assign) NSEventModifierFlags modifierFlags;
@property (nonatomic, assign) CGFloat magnification;
@property (nonatomic, assign) float rotation;
@end

@implementation MockTrackpadEvent
@end

@interface MockTrackpadSink : NSObject <MirrorScrcpyInputSink>
@property (nonatomic, assign) CGSize deviceSize;
@property (nonatomic, assign) int touchCount;
@property (nonatomic, assign) MirrorTouchAction lastTouchAction;
@property (nonatomic, assign) uint64_t lastTouchPointerId;
@property (nonatomic, assign) CGPoint lastTouchPoint;
@property (nonatomic, assign) float lastTouchPressure;
@property (nonatomic, strong) NSMutableArray<NSDictionary *> *touchLog;
@property (nonatomic, assign) int scrollCount;
@property (nonatomic, assign) float lastHScroll;
@property (nonatomic, assign) float lastVScroll;
@property (nonatomic, assign) int keycodeCount;
@property (nonatomic, assign) int32_t lastKeycode;
@end

@implementation MockTrackpadSink
- (instancetype)init {
    self = [super init];
    if (self) {
        _deviceSize = CGSizeMake(1080, 2400);
        _touchLog = [NSMutableArray array];
    }
    return self;
}
- (void)sendTouchWithAction:(MirrorTouchAction)action
                  pointerId:(uint64_t)pointerId
                      point:(CGPoint)point
                   pressure:(float)pressure {
    _touchCount++;
    _lastTouchAction = action;
    _lastTouchPointerId = pointerId;
    _lastTouchPoint = point;
    _lastTouchPressure = pressure;
    [_touchLog addObject:@{
        @"action": @(action),
        @"pointerId": @(pointerId),
        @"x": @(point.x),
        @"y": @(point.y),
        @"pressure": @(pressure),
    }];
}
- (void)sendScrollAtPoint:(CGPoint)point hScroll:(float)hScroll vScroll:(float)vScroll {
    (void)point;
    _scrollCount++;
    _lastHScroll = hScroll;
    _lastVScroll = vScroll;
}
- (void)sendKeycode:(int32_t)keycode {
    _keycodeCount++;
    _lastKeycode = keycode;
}
@end

static void
test_trackpad_gesture_controller(void) {
    @autoreleasepool {
        NSRect viewRect = NSMakeRect(0, 0, 400, 800);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:viewRect
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        NSView *view = [[NSView alloc] initWithFrame:viewRect];
        [window.contentView addSubview:view];

        MockTrackpadSink *sink = [[MockTrackpadSink alloc] init];
        MirrorTrackpadGestureController *ctrl =
            [[MirrorTrackpadGestureController alloc] initWithSink:sink];
        assert(ctrl != nil);

        // 1. Invisible edge-snapping (10 pt margin)
        CGPoint bottomEdge = [ctrl snappedDevicePointFromViewPoint:NSMakePoint(200, 5)
                                                      inViewBounds:viewRect];
        assert(fabs(bottomEdge.y - 2399.0) < 0.01);
        CGPoint leftEdge = [ctrl snappedDevicePointFromViewPoint:NSMakePoint(8, 400)
                                                    inViewBounds:viewRect];
        assert(fabs(leftEdge.x - 0.0) < 0.01);
        CGPoint rightEdge = [ctrl snappedDevicePointFromViewPoint:NSMakePoint(395, 400)
                                                     inViewBounds:viewRect];
        assert(fabs(rightEdge.x - 1079.0) < 0.01);
        CGPoint topEdge = [ctrl snappedDevicePointFromViewPoint:NSMakePoint(200, 795)
                                                   inViewBounds:viewRect];
        assert(fabs(topEdge.y - 0.0) < 0.01);

        // 2. Precision 2-finger scroll -> synthetic touch drag
        MockTrackpadEvent *began = [[MockTrackpadEvent alloc] init];
        began.locationInWindow = NSMakePoint(200, 400);
        began.hasPreciseScrollingDeltas = YES;
        began.phase = NSEventPhaseBegan;
        [ctrl handleScrollWheel:(NSEvent *)began inView:view];
        assert(ctrl.isScrollTouchActive);
        assert(sink.touchCount == 1);
        assert(sink.lastTouchAction == MirrorTouchActionDown);
        assert(sink.lastTouchPointerId == 0x1001ULL);

        MockTrackpadEvent *changed = [[MockTrackpadEvent alloc] init];
        changed.locationInWindow = NSMakePoint(200, 400);
        changed.hasPreciseScrollingDeltas = YES;
        changed.phase = NSEventPhaseChanged;
        changed.scrollingDeltaX = 10.0;
        changed.scrollingDeltaY = -20.0;
        [ctrl handleScrollWheel:(NSEvent *)changed inView:view];
        assert(sink.touchCount == 2);
        assert(sink.lastTouchAction == MirrorTouchActionMove);
        assert(sink.lastTouchPoint.y < 1200.0);

        MockTrackpadEvent *ended = [[MockTrackpadEvent alloc] init];
        ended.locationInWindow = NSMakePoint(200, 400);
        ended.hasPreciseScrollingDeltas = YES;
        ended.phase = NSEventPhaseEnded;
        [ctrl handleScrollWheel:(NSEvent *)ended inView:view];
        assert(!ctrl.isScrollTouchActive);
        assert(sink.touchCount == 3);
        assert(sink.lastTouchAction == MirrorTouchActionUp);
        assert(sink.lastTouchPressure == 0.0f);

        // Momentum coasting must be ignored
        MockTrackpadEvent *momentum = [[MockTrackpadEvent alloc] init];
        momentum.locationInWindow = NSMakePoint(200, 400);
        momentum.hasPreciseScrollingDeltas = YES;
        momentum.phase = NSEventPhaseNone;
        momentum.momentumPhase = NSEventPhaseChanged;
        momentum.scrollingDeltaY = -15.0;
        [ctrl handleScrollWheel:(NSEvent *)momentum inView:view];
        assert(sink.touchCount == 3);

        // 3. Physical mouse wheel fallback
        MockTrackpadEvent *wheel = [[MockTrackpadEvent alloc] init];
        wheel.locationInWindow = NSMakePoint(200, 400);
        wheel.hasPreciseScrollingDeltas = NO;
        wheel.scrollingDeltaX = 0.0;
        wheel.scrollingDeltaY = 3.0;
        [ctrl handleScrollWheel:(NSEvent *)wheel inView:view];
        assert(sink.scrollCount == 1);
        assert(fabs(sink.lastVScroll - 3.0f) < 0.01f);

        // 4. Cmd + 2-finger swipe navigation
        MockTrackpadEvent *cmdBegan = [[MockTrackpadEvent alloc] init];
        cmdBegan.hasPreciseScrollingDeltas = YES;
        cmdBegan.modifierFlags = NSEventModifierFlagCommand;
        cmdBegan.phase = NSEventPhaseBegan;
        [ctrl handleScrollWheel:(NSEvent *)cmdBegan inView:view];

        MockTrackpadEvent *cmdUp = [[MockTrackpadEvent alloc] init];
        cmdUp.hasPreciseScrollingDeltas = YES;
        cmdUp.modifierFlags = NSEventModifierFlagCommand;
        cmdUp.phase = NSEventPhaseChanged;
        cmdUp.scrollingDeltaY = -50.0;
        [ctrl handleScrollWheel:(NSEvent *)cmdUp inView:view];
        assert(sink.keycodeCount == 1);
        assert(sink.lastKeycode == 3); // KEYCODE_HOME

        MockTrackpadEvent *cmdEnd = [[MockTrackpadEvent alloc] init];
        cmdEnd.hasPreciseScrollingDeltas = YES;
        cmdEnd.modifierFlags = NSEventModifierFlagCommand;
        cmdEnd.phase = NSEventPhaseEnded;
        [ctrl handleScrollWheel:(NSEvent *)cmdEnd inView:view];

        [ctrl handleScrollWheel:(NSEvent *)cmdBegan inView:view];
        MockTrackpadEvent *cmdDown = [[MockTrackpadEvent alloc] init];
        cmdDown.hasPreciseScrollingDeltas = YES;
        cmdDown.modifierFlags = NSEventModifierFlagCommand;
        cmdDown.phase = NSEventPhaseChanged;
        cmdDown.scrollingDeltaY = 50.0;
        [ctrl handleScrollWheel:(NSEvent *)cmdDown inView:view];
        assert(sink.keycodeCount == 2);
        assert(sink.lastKeycode == 187); // KEYCODE_APP_SWITCH
        [ctrl handleScrollWheel:(NSEvent *)cmdEnd inView:view];

        [ctrl handleScrollWheel:(NSEvent *)cmdBegan inView:view];
        MockTrackpadEvent *cmdLeft = [[MockTrackpadEvent alloc] init];
        cmdLeft.hasPreciseScrollingDeltas = YES;
        cmdLeft.modifierFlags = NSEventModifierFlagCommand;
        cmdLeft.phase = NSEventPhaseChanged;
        cmdLeft.scrollingDeltaX = -50.0;
        [ctrl handleScrollWheel:(NSEvent *)cmdLeft inView:view];
        assert(sink.keycodeCount == 3);
        assert(sink.lastKeycode == 4); // KEYCODE_BACK
        [ctrl handleScrollWheel:(NSEvent *)cmdEnd inView:view];

        // 5. Dual-finger pinch & rotate multitouch
        [sink.touchLog removeAllObjects];
        MockTrackpadEvent *pinchBegan = [[MockTrackpadEvent alloc] init];
        pinchBegan.locationInWindow = NSMakePoint(200, 400);
        pinchBegan.phase = NSEventPhaseBegan;
        [ctrl handleMagnify:(NSEvent *)pinchBegan inView:view];
        assert(ctrl.isMultiTouchActive);
        assert(sink.touchLog.count == 2);

        MockTrackpadEvent *pinchChange = [[MockTrackpadEvent alloc] init];
        pinchChange.locationInWindow = NSMakePoint(200, 400);
        pinchChange.phase = NSEventPhaseChanged;
        pinchChange.magnification = 0.5;
        [ctrl handleMagnify:(NSEvent *)pinchChange inView:view];
        assert(sink.touchLog.count == 4);

        MockTrackpadEvent *rotChange = [[MockTrackpadEvent alloc] init];
        rotChange.locationInWindow = NSMakePoint(200, 400);
        rotChange.phase = NSEventPhaseChanged;
        rotChange.rotation = 45.0f;
        [ctrl handleRotate:(NSEvent *)rotChange inView:view];
        assert(sink.touchLog.count == 6);

        // 6. cancelActiveTouches cleans up active multitouch
        [ctrl cancelActiveTouches];
        assert(!ctrl.isMultiTouchActive);
        assert(sink.lastTouchAction == MirrorTouchActionCancel);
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

        [statusItem updateTier:HANDOVER_TIER_1_USB];
        assert(statusItem.currentTier == HANDOVER_TIER_1_USB);

        // Verify Menu Bar dropdown contains Volume Up strictly once (no 5x duplicate)
        NSStatusItem *nsStatusItem = [statusItem valueForKey:@"_statusItem"];
        assert(nsStatusItem != nil && nsStatusItem.menu != nil);
        NSInteger statusVolUpCount = 0;
        NSInteger statusVolUpVisibleCount = 0;
        for (NSMenuItem *item in nsStatusItem.menu.itemArray) {
            if ([item.title isEqualToString:@"Volume Up"]) {
                statusVolUpCount++;
                if (!item.isHidden) {
                    statusVolUpVisibleCount++;
                }
            }
        }
        assert(statusVolUpCount == 1);
        assert(statusVolUpVisibleCount == 1);

        // Verify Device Menu shortcuts are properly configured
        setup_app_menu(@"Pixel 6a", window);
        NSMenu *mainMenu = [NSApp mainMenu];
        assert(mainMenu != nil && mainMenu.numberOfItems >= 3);
        NSMenu *deviceMenu = [mainMenu itemAtIndex:1].submenu;
        assert(deviceMenu != nil && [deviceMenu.title isEqualToString:@"Device"]);
        NSMenuItem *powerItem = [deviceMenu itemWithTitle:@"Press Phone Power Button"];
        assert(powerItem != nil && [powerItem.keyEquivalent isEqualToString:@"p"]);
        assert(powerItem.keyEquivalentModifierMask == NSEventModifierFlagCommand);
        NSMenuItem *unlockItem = [deviceMenu itemWithTitle:@"Unlock Phone with Touch ID"];
        assert(unlockItem != nil && [unlockItem.keyEquivalent isEqualToString:@"u"]);
        assert(unlockItem.keyEquivalentModifierMask == NSEventModifierFlagCommand);
        NSMenuItem *dispOffItem = [deviceMenu itemWithTitle:@"Turn Physical Phone Screen Off"];
        assert(dispOffItem != nil && [dispOffItem.keyEquivalent isEqualToString:@"o"]);
        assert(dispOffItem.keyEquivalentModifierMask == NSEventModifierFlagCommand);
        NSMenuItem *dispOnItem = [deviceMenu itemWithTitle:@"Turn Physical Phone Screen On"];
        assert(dispOnItem != nil && [dispOnItem.keyEquivalent isEqualToString:@"o"]);
        assert(dispOnItem.keyEquivalentModifierMask == (NSEventModifierFlagCommand | NSEventModifierFlagShift));

        [statusItem tearDown];
    }
}

static void
test_hud_function_call(void) {
    @autoreleasepool {
        ui_macos_show_handover_hud(HANDOVER_TIER_1_USB);
        ui_macos_show_handover_hud(HANDOVER_TIER_2_HOTSPOT);
        ui_macos_show_handover_hud(HANDOVER_TIER_NONE);
    }
}

@interface MockInputBridgeCollector : MirrorInputBridge
@property (nonatomic, assign) int lastReceivedEventType;
@property (nonatomic, assign) float lastMouseX;
@property (nonatomic, assign) float lastMouseY;
@property (nonatomic, assign) float lastRelX;
@property (nonatomic, assign) float lastRelY;
@property (nonatomic, assign) SDL_Keycode lastKeycode;
@property (nonatomic, assign) SDL_Scancode lastScancode;
@property (nonatomic, assign) uint16_t lastMod;
@property (nonatomic, copy) NSString *lastTextInput;
@end

@implementation MockInputBridgeCollector
- (void)dispatchSdlEvent:(const SDL_Event *)event {
    _lastReceivedEventType = event->type;
    if (event->type == SDL_EVENT_MOUSE_BUTTON_DOWN || event->type == SDL_EVENT_MOUSE_BUTTON_UP) {
        _lastMouseX = event->button.x;
        _lastMouseY = event->button.y;
    } else if (event->type == SDL_EVENT_MOUSE_MOTION) {
        _lastMouseX = event->motion.x;
        _lastMouseY = event->motion.y;
        _lastRelX = event->motion.xrel;
        _lastRelY = event->motion.yrel;
    } else if (event->type == SDL_EVENT_KEY_DOWN || event->type == SDL_EVENT_KEY_UP) {
        _lastKeycode = event->key.key;
        _lastScancode = event->key.scancode;
        _lastMod = event->key.mod;
    } else if (event->type == SDL_EVENT_TEXT_INPUT) {
        _lastTextInput = [NSString stringWithUTF8String:event->text.text];
    }
}
@end

static void
test_display_view_and_avsamplebuffer_layer(void) {
    @autoreleasepool {
        NSRect viewRect = NSMakeRect(0, 0, 400, 800);
        MirrorDisplayView *displayView = [[MirrorDisplayView alloc] initWithFrame:viewRect];
        assert(displayView != nil);
        assert(displayView.sampleBufferLayer != nil);
        assert(displayView.sampleBufferLayer.superlayer == displayView.layer);
        assert([displayView.sampleBufferLayer.videoGravity isEqualToString:AVLayerVideoGravityResizeAspect]);

        // Layout update
        [displayView layout];
        assert(NSEqualRects(displayView.sampleBufferLayer.frame, viewRect));

        // Content rect update
        NSRect contentRect = NSMakeRect(10, 20, 380, 760);
        [displayView updateContentRect:contentRect];
        assert(NSEqualRects(displayView.contentRect, contentRect));
        assert(NSEqualRects(displayView.sampleBufferLayer.frame, contentRect));

        // Create test CVPixelBuffer and enqueue into AVSampleBufferDisplayLayer
        NSDictionary *attrs = @{
            (NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{}
        };
        CVPixelBufferRef pixelBuffer = NULL;
        CVReturn ret = CVPixelBufferCreate(
            kCFAllocatorDefault,
            1080,
            2400,
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            (__bridge CFDictionaryRef)attrs,
            &pixelBuffer
        );
        assert(ret == kCVReturnSuccess && pixelBuffer != NULL);

        [displayView enqueuePixelBuffer:pixelBuffer orientation:0];
        [displayView enqueuePixelBuffer:pixelBuffer orientation:1]; // 90 CW
        [displayView enqueuePixelBuffer:pixelBuffer orientation:2]; // 180
        [displayView enqueuePixelBuffer:pixelBuffer orientation:3]; // 270 CW

        CFRelease(pixelBuffer);

        [displayView clearDisplay];
    }
}

static void
test_input_bridge_event_forwarding(void) {
    @autoreleasepool {
        NSRect viewRect = NSMakeRect(0, 0, 400, 800);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:viewRect
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        MirrorDisplayView *displayView = [[MirrorDisplayView alloc] initWithFrame:viewRect];
        [window.contentView addSubview:displayView];

        MockInputBridgeCollector *bridge =
            [[MockInputBridgeCollector alloc] initWithDisplayView:displayView
                                                     inputManager:NULL
                                                       controller:NULL
                                                           screen:NULL];
        displayView.inputBridge = bridge;

        // Test Mouse Down: Cocoa point (50, 100) -> scrcpy point (50, 800 - 100 = 700)
        NSEvent *mouseDownEvt = [NSEvent mouseEventWithType:NSEventTypeLeftMouseDown
                                                   location:NSMakePoint(50, 100)
                                              modifierFlags:0
                                                  timestamp:1.0
                                               windowNumber:window.windowNumber
                                                    context:nil
                                                eventNumber:1
                                                 clickCount:1
                                                   pressure:1.0];

        // Test acceptsFirstMouse and First Responder acquisition
        assert([displayView acceptsFirstMouse:nil] == YES);
        [displayView mouseDown:mouseDownEvt];
        assert(window.firstResponder == displayView);

        [bridge processMouseDown:mouseDownEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_MOUSE_BUTTON_DOWN);
        assert(fabs(bridge.lastMouseX - 50.0) < 0.01);
        assert(fabs(bridge.lastMouseY - 700.0) < 0.01);

        // Test Mouse Motion: Cocoa point (150, 300) -> scrcpy point (150, 800 - 300 = 500)
        // With deltaX = 10.0, deltaY = 20.0 -> yrel should be +20.0 (not inverted)
        NSEvent *mouseMoveEvt = [NSEvent mouseEventWithType:NSEventTypeMouseMoved
                                                   location:NSMakePoint(150, 300)
                                              modifierFlags:0
                                                  timestamp:1.05
                                               windowNumber:window.windowNumber
                                                    context:nil
                                                eventNumber:2
                                                 clickCount:0
                                                   pressure:0.0];
        [bridge processMouseMoved:mouseMoveEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_MOUSE_MOTION);
        assert(fabs(bridge.lastMouseX - 150.0) < 0.01);
        assert(fabs(bridge.lastMouseY - 500.0) < 0.01);

        // Test Key Down: 'A' (macOS keycode 0)
        NSEvent *keyEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                           location:NSZeroPoint
                                      modifierFlags:NSEventModifierFlagCommand
                                          timestamp:1.1
                                       windowNumber:window.windowNumber
                                            context:nil
                                         characters:@"a"
                        charactersIgnoringModifiers:@"a"
                                          isARepeat:NO
                                            keyCode:0];
        [bridge processKeyDown:keyEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_KEY_DOWN);
        assert(bridge.lastKeycode == SDLK_A);
        assert(bridge.lastScancode == SDL_SCANCODE_A);
        assert(bridge.lastMod & SDL_KMOD_GUI);
        assert(SDL_GetModState() & SDL_KMOD_GUI);

        // Test Punctuation Key: '.' (macOS keycode 47)
        NSEvent *periodKeyEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                                 location:NSZeroPoint
                                            modifierFlags:0
                                                timestamp:1.15
                                             windowNumber:window.windowNumber
                                                  context:nil
                                               characters:@"."
                              charactersIgnoringModifiers:@"."
                                                isARepeat:NO
                                                  keyCode:47];
        [bridge processKeyDown:periodKeyEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_KEY_DOWN);
        assert(bridge.lastKeycode == SDLK_PERIOD);
        assert(bridge.lastScancode == SDL_SCANCODE_PERIOD);

        // Test Punctuation Key: '/' (macOS keycode 44)
        NSEvent *slashKeyEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                                location:NSZeroPoint
                                           modifierFlags:0
                                               timestamp:1.16
                                            windowNumber:window.windowNumber
                                                 context:nil
                                              characters:@"/"
                             charactersIgnoringModifiers:@"/"
                                               isARepeat:NO
                                                 keyCode:44];
        [bridge processKeyDown:slashKeyEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_KEY_DOWN);
        assert(bridge.lastKeycode == SDLK_SLASH);
        assert(bridge.lastScancode == SDL_SCANCODE_SLASH);

        // Test Function Key: F1 (macOS keycode 122)
        NSEvent *f1KeyEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                             location:NSZeroPoint
                                        modifierFlags:0
                                            timestamp:1.17
                                         windowNumber:window.windowNumber
                                              context:nil
                                           characters:@""
                          charactersIgnoringModifiers:@""
                                            isARepeat:NO
                                              keyCode:122];
        [bridge processKeyDown:f1KeyEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_KEY_DOWN);
        assert(bridge.lastKeycode == SDLK_F1);
        assert(bridge.lastScancode == SDL_SCANCODE_F1);

        // Test Shortcut Key: 'H' (macOS keycode 4) for Home action
        NSEvent *homeKeyEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                               location:NSZeroPoint
                                          modifierFlags:NSEventModifierFlagCommand
                                              timestamp:1.2
                                           windowNumber:window.windowNumber
                                                context:nil
                                             characters:@"h"
                            charactersIgnoringModifiers:@"h"
                                              isARepeat:NO
                                                keyCode:4];
        [bridge processKeyDown:homeKeyEvt];
        assert(bridge.lastReceivedEventType == SDL_EVENT_KEY_DOWN);
        assert(bridge.lastKeycode == SDLK_H);
        assert(bridge.lastScancode == SDL_SCANCODE_H);

        // Test Text Input
        [bridge processTextInput:@"Sidekick Native Input"];
        assert(bridge.lastReceivedEventType == SDL_EVENT_TEXT_INPUT);
        assert([bridge.lastTextInput isEqualToString:@"Sidekick Native Input"]);
    }
}

static int s_direct_handler_calls = 0;
static SDL_EventType s_direct_handler_last_type = SDL_EVENT_FIRST;
static void
test_direct_input_handler(struct sc_input_manager *im, const SDL_Event *event) {
    (void)im;
    s_direct_handler_calls++;
    s_direct_handler_last_type = event->type;
}

static void
test_fixes_regression_cases(void) {
    @autoreleasepool {
        // 1. Direct inputHandler function pointer dispatch without dlsym + left mouse cancel
        struct sc_input_manager dummy_im;
        memset(&dummy_im, 0, sizeof(dummy_im));
        dummy_im.mouse_buttons_state = SC_MOUSE_BUTTON_LEFT;

        struct sc_screen dummy_screen;
        memset(&dummy_screen, 0, sizeof(dummy_screen));
        dummy_screen.video = true;
        dummy_screen.frame_size = (struct sc_size){ 1080, 2400 };
        dummy_screen.content_size = (struct sc_size){ 2400, 1080 };
        dummy_screen.orientation = SC_ORIENTATION_90;
        dummy_screen.rect = (SDL_FRect){ 0.0f, 100.0f, 800.0f, 360.0f };

        struct sc_controller dummy_ctrl;
        memset(&dummy_ctrl, 0, sizeof(dummy_ctrl));

        NSRect viewRect = NSMakeRect(0, 0, 800, 560);
        MirrorDisplayView *displayView = [[MirrorDisplayView alloc] initWithFrame:viewRect];
        [displayView updateContentRect:NSMakeRect(0, 100, 800, 360)];

        MirrorInputBridge *bridge = [[MirrorInputBridge alloc] initWithDisplayView:displayView
                                                                      inputManager:&dummy_im
                                                                        controller:&dummy_ctrl
                                                                            screen:&dummy_screen];
        bridge.inputHandler = test_direct_input_handler;
        displayView.inputBridge = bridge;

        s_direct_handler_calls = 0;
        [bridge processTextInput:@"5"];
        assert(s_direct_handler_calls == 1);
        assert(s_direct_handler_last_type == SDL_EVENT_TEXT_INPUT);

        // keyDown without Cmd/Ctrl must forward text input for digits via interpretKeyEvents:
        s_direct_handler_calls = 0;
        NSEvent *digitKey = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                             location:NSZeroPoint
                                        modifierFlags:0
                                            timestamp:1.0
                                         windowNumber:0
                                              context:nil
                                           characters:@"5"
                          charactersIgnoringModifiers:@"5"
                                            isARepeat:NO
                                              keyCode:23];
        [displayView keyDown:digitKey];
        assert(s_direct_handler_calls >= 2);
        assert(s_direct_handler_last_type == SDL_EVENT_TEXT_INPUT);

        // Escape/control single chars must NOT dispatch TEXT_INPUT
        s_direct_handler_calls = 0;
        [bridge processTextInput:@"\x1b"];
        assert(s_direct_handler_calls == 0);

        // Test oriented (SC_ORIENTATION_90) visual bounds in CALayer
        CVPixelBufferRef pb = NULL;
        CVPixelBufferCreate(kCFAllocatorDefault, 1080, 2400,
                            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                            (__bridge CFDictionaryRef)@{ (NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{} },
                            &pb);
        assert(pb != NULL);
        [displayView enqueuePixelBuffer:pb orientation:SC_ORIENTATION_90];
        CFRelease(pb);
        assert(fabs(displayView.sampleBufferLayer.bounds.size.width - 360.0) < 0.1);
        assert(fabs(displayView.sampleBufferLayer.bounds.size.height - 800.0) < 0.1);
        assert(fabs(displayView.sampleBufferLayer.frame.size.width - 800.0) < 0.5);
        assert(fabs(displayView.sampleBufferLayer.frame.size.height - 360.0) < 0.5);

        // Test cancelLeftMouseTouchAtViewPoint clears mouse_buttons_state and uses SC_POINTER_ID_MOUSE
        s_msg_count = 0;
        [bridge cancelLeftMouseTouchAtViewPoint:NSMakePoint(400, 280)];
        assert((dummy_im.mouse_buttons_state & SC_MOUSE_BUTTON_LEFT) == 0);
        assert(s_msg_count == 1);
        assert(s_last_msg.inject_touch_event.action == AMOTION_EVENT_ACTION_CANCEL);
        assert(s_last_msg.inject_touch_event.pointer_id == SC_POINTER_ID_MOUSE);
        assert(s_last_msg.inject_touch_event.position.screen_size.width == 1080);
        assert(s_last_msg.inject_touch_event.position.screen_size.height == 2400);

        // 2. Simultaneous pinch + rotate independent lifecycle & initial Began scroll delta
        MockTrackpadSink *sink = [[MockTrackpadSink alloc] init];
        MirrorTrackpadGestureController *trackpad = [[MirrorTrackpadGestureController alloc] initWithSink:sink];
        NSView *plainView = [[NSView alloc] initWithFrame:NSMakeRect(0, 0, 400, 800)];

        MockTrackpadEvent *beganDelta = [[MockTrackpadEvent alloc] init];
        beganDelta.locationInWindow = NSMakePoint(200, 400);
        beganDelta.hasPreciseScrollingDeltas = YES;
        beganDelta.phase = NSEventPhaseBegan;
        beganDelta.scrollingDeltaY = -12.0;
        [trackpad handleScrollWheel:(NSEvent *)beganDelta inView:plainView];
        assert(trackpad.isScrollTouchActive);
        assert(sink.touchCount == 2); // Down + immediate Move
        assert(sink.lastTouchAction == MirrorTouchActionMove);

        MockTrackpadEvent *pinchStart = [[MockTrackpadEvent alloc] init];
        pinchStart.locationInWindow = NSMakePoint(200, 400);
        pinchStart.phase = NSEventPhaseBegan;
        [trackpad handleMagnify:(NSEvent *)pinchStart inView:plainView];

        MockTrackpadEvent *rotStart = [[MockTrackpadEvent alloc] init];
        rotStart.locationInWindow = NSMakePoint(200, 400);
        rotStart.phase = NSEventPhaseBegan;
        [trackpad handleRotate:(NSEvent *)rotStart inView:plainView];
        assert(trackpad.isMultiTouchActive);

        MockTrackpadEvent *pinchEnd = [[MockTrackpadEvent alloc] init];
        pinchEnd.phase = NSEventPhaseEnded;
        [trackpad handleMagnify:(NSEvent *)pinchEnd inView:plainView];
        // Rotate is still active!
        assert(trackpad.isMultiTouchActive);

        MockTrackpadEvent *rotEnd = [[MockTrackpadEvent alloc] init];
        rotEnd.phase = NSEventPhaseEnded;
        [trackpad handleRotate:(NSEvent *)rotEnd inView:plainView];
        assert(!trackpad.isMultiTouchActive);
        assert(sink.lastTouchAction == MirrorTouchActionUp);

        // 3. updateContentRect:orientation: updates layer transform without a new frame
        [displayView updateContentRect:NSMakeRect(0, 0, 360, 800) orientation:0];
        assert(fabs(displayView.sampleBufferLayer.bounds.size.width - 360.0) < 0.1);
        assert(fabs(displayView.sampleBufferLayer.bounds.size.height - 800.0) < 0.1);
        assert(fabs(displayView.sampleBufferLayer.frame.size.width - 360.0) < 0.5);
        assert(fabs(displayView.sampleBufferLayer.frame.size.height - 800.0) < 0.5);

        [displayView updateContentRect:NSMakeRect(0, 0, 800, 360) orientation:3];
        assert(fabs(displayView.sampleBufferLayer.frame.size.width - 800.0) < 0.5);
        assert(fabs(displayView.sampleBufferLayer.frame.size.height - 360.0) < 0.5);

        // 4. Margin clicks outside contentRect do not falsely snap onto device edge
        NSRect letterboxedBounds = NSMakeRect(60, 0, 360, 800);
        NSPoint farLeftMargin = [trackpad snappedViewPointFromViewPoint:NSMakePoint(10, 400)
                                                           inViewBounds:letterboxedBounds];
        assert(fabs(farLeftMargin.x - 10.0) < 0.1);
        NSPoint nearLeftEdge = [trackpad snappedViewPointFromViewPoint:NSMakePoint(54, 400)
                                                          inViewBounds:letterboxedBounds];
        assert(fabs(nearLeftEdge.x - 60.0) < 0.1);

        // 5. handleWindowDidResignKey cancels held left-mouse touch and clears stuck mod state
        dummy_im.mouse_buttons_state |= SC_MOUSE_BUTTON_LEFT;
        SDL_SetModState(SDL_KMOD_GUI);
        s_msg_count = 0;
        [bridge handleWindowDidResignKey];
        assert((dummy_im.mouse_buttons_state & SC_MOUSE_BUTTON_LEFT) == 0);
        assert(SDL_GetModState() == 0);
        assert(s_msg_count == 1);
        assert(s_last_msg.inject_touch_event.action == AMOTION_EVENT_ACTION_CANCEL);
        assert(s_last_msg.inject_touch_event.pointer_id == SC_POINTER_ID_MOUSE);

        // 6. Precision scroll without phases + Cmd-mid-scroll cancellation via Sink
        MirrorTrackpadGestureController *phaseTrackpad =
            [[MirrorTrackpadGestureController alloc] initWithSink:bridge];
        // Smooth precision mouse scroll (phase=None, momentumPhase=None) goes to controller directly
        s_msg_count = 0;
        MockTrackpadEvent *smoothMouseScroll = [[MockTrackpadEvent alloc] init];
        smoothMouseScroll.locationInWindow = NSMakePoint(200, 400);
        smoothMouseScroll.hasPreciseScrollingDeltas = YES;
        smoothMouseScroll.phase = NSEventPhaseNone;
        smoothMouseScroll.momentumPhase = NSEventPhaseNone;
        smoothMouseScroll.scrollingDeltaY = -4.0;
        [phaseTrackpad handleScrollWheel:(NSEvent *)smoothMouseScroll inView:plainView];
        assert(!phaseTrackpad.isScrollTouchActive);
        assert(s_msg_count == 1);
        assert(s_last_msg.type == SC_CONTROL_MSG_TYPE_INJECT_SCROLL_EVENT);
        assert(fabsf(s_last_msg.inject_scroll_event.vscroll - (-4.0f)) < 0.01f);

        // Trackpad scroll active, then Command pressed mid-scroll -> must cancel scroll touch
        MockTrackpadEvent *scrollBegin = [[MockTrackpadEvent alloc] init];
        scrollBegin.locationInWindow = NSMakePoint(200, 400);
        scrollBegin.hasPreciseScrollingDeltas = YES;
        scrollBegin.phase = NSEventPhaseBegan;
        [phaseTrackpad handleScrollWheel:(NSEvent *)scrollBegin inView:plainView];
        assert(phaseTrackpad.isScrollTouchActive);

        s_msg_count = 0;
        MockTrackpadEvent *cmdMidScroll = [[MockTrackpadEvent alloc] init];
        cmdMidScroll.locationInWindow = NSMakePoint(200, 400);
        cmdMidScroll.hasPreciseScrollingDeltas = YES;
        cmdMidScroll.phase = NSEventPhaseChanged;
        cmdMidScroll.modifierFlags = NSEventModifierFlagCommand;
        cmdMidScroll.scrollingDeltaY = -5.0;
        [phaseTrackpad handleScrollWheel:(NSEvent *)cmdMidScroll inView:plainView];
        assert(!phaseTrackpad.isScrollTouchActive);
        assert(s_msg_count == 1);
        assert(s_last_msg.inject_touch_event.action == AMOTION_EVENT_ACTION_CANCEL);

        // 7. Keypad keycode mapping produces non-unknown SDL_SCANCODE_KP_0
        __block SDL_Event kpEvent;
        memset(&kpEvent, 0, sizeof(kpEvent));
        MirrorInputBridge *kpBridge = [[MirrorInputBridge alloc] initWithDisplayView:plainView
                                                                        inputManager:NULL
                                                                          controller:NULL
                                                                              screen:NULL];
        kpBridge.onSdlEvent = ^(const SDL_Event *ev) { kpEvent = *ev; };
        NSEvent *macKp0 = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                           location:NSZeroPoint
                                      modifierFlags:0
                                          timestamp:1.0
                                       windowNumber:0
                                            context:nil
                                         characters:@"0"
                        charactersIgnoringModifiers:@"0"
                                          isARepeat:NO
                                            keyCode:82];
        [kpBridge processKeyDown:macKp0];
        assert(kpEvent.type == SDL_EVENT_KEY_DOWN);
        assert(kpEvent.key.scancode == SDL_SCANCODE_KP_0);
        assert(kpEvent.key.key == SDLK_KP_0);

        // 8. Guard against mouse injection before video rect is initialized (no assert crash)
        struct sc_screen zeroRectScreen = *bridge.screen;
        zeroRectScreen.rect = (SDL_FRect){0, 0, 0, 0};
        bridge.screen = &zeroRectScreen;
        s_msg_count = 0;
        NSEvent *zeroClick = [NSEvent mouseEventWithType:NSEventTypeLeftMouseDown
                                                location:NSMakePoint(100, 100)
                                           modifierFlags:0
                                               timestamp:1.0
                                            windowNumber:0
                                                 context:nil
                                             eventNumber:1
                                              clickCount:1
                                                pressure:1.0f];
        [bridge processMouseDown:zeroClick];
        assert(s_msg_count == 0);

        // 9. Device vibration hybrid (short crisp pulse + continuous sustain stream)
        ui_macos_flush_device_vibrate_for_test();
        uint64_t initialPulses = ui_macos_device_vibrate_pulse_count();
        assert(!ui_macos_is_device_vibrating());

        // Short UI gesture (< 110ms sustain onset delay) emits strictly 1 crisp pulse
        ui_macos_on_device_vibrate(true);
        assert(ui_macos_is_device_vibrating());
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.03]];
        assert(ui_macos_is_device_vibrating());
        ui_macos_on_device_vibrate(false);
        assert(!ui_macos_is_device_vibrating());
        ui_macos_flush_device_vibrate_for_test();
        assert(ui_macos_device_vibrate_pulse_count() == initialPulses + 1);

        // Continuous vibration (> 110ms onset delay) transitions seamlessly into 6.5ms sine stream
        uint64_t beforeStream = ui_macos_device_vibrate_pulse_count();
        ui_macos_on_device_vibrate(true);
        assert(ui_macos_is_device_vibrating());
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.18]];
        assert(ui_macos_is_device_vibrating());
        ui_macos_on_device_vibrate(true);
        assert(ui_macos_is_device_vibrating());
        ui_macos_on_device_vibrate(false);
        assert(!ui_macos_is_device_vibrating());
        ui_macos_flush_device_vibrate_for_test();
        assert(ui_macos_device_vibrate_pulse_count() >= beforeStream + 6);

        // Background thread dispatch + attach_display(NULL, NULL) cleanup
        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            ui_macos_on_device_vibrate(true);
            dispatch_semaphore_signal(sem);
        });
        dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.02]];
        assert(ui_macos_is_device_vibrating());
        ui_macos_attach_display(NULL, NULL);
        assert(!ui_macos_is_device_vibrating());
        ui_macos_flush_device_vibrate_for_test();
    }
}

@interface MirrorAppLauncherPopoverController (Testing)
@property (nonatomic, strong, readonly) NSPopover *popover;
@property (nonatomic, assign, readonly) uint32_t latestRequestId;
- (void)handleAppListJson:(NSString *)json requestId:(uint32_t)requestId;
@end

@interface MirrorPhoneFilesPopoverController (Testing)
@property (nonatomic, strong, readonly) NSPopover *popover;
@property (nonatomic, assign, readonly) uint32_t latestRequestId;
@property (nonatomic, strong, readonly) NSMutableDictionary<NSNumber *, NSString *> *pendingThumbRequests;
@property (nonatomic, strong, readonly) NSTableView *tableView;
- (void)handleFileListJson:(NSString *)json requestId:(uint32_t)requestId;
- (id<NSPasteboardWriting>)tableView:(NSTableView *)tableView pasteboardWriterForRow:(NSInteger)row;
- (void)filePromiseProvider:(NSFilePromiseProvider *)filePromiseProvider
          writePromiseToURL:(NSURL *)url
          completionHandler:(void (^)(NSError * _Nullable errorOrNil))completionHandler;
@end

@interface MockMenuTarget : NSObject
@property (nonatomic, assign) int volUpCount;
@property (nonatomic, assign) int volDownCount;
- (void)onVolumeUpClicked:(id)sender;
- (void)onVolumeDownClicked:(id)sender;
@end

@implementation MockMenuTarget
- (void)onVolumeUpClicked:(id)sender { (void)sender; _volUpCount++; }
- (void)onVolumeDownClicked:(id)sender { (void)sender; _volDownCount++; }
@end

static void
test_session_feature_regressions(void) {
    @autoreleasepool {
        // 1. PiP must save & restore movableByWindowBackground
        NSWindow *win = [[NSWindow alloc] initWithContentRect:NSMakeRect(100, 100, 400, 800)
                                                    styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable
                                                      backing:NSBackingStoreBuffered
                                                        defer:NO];
        win.releasedWhenClosed = NO;
        win.movableByWindowBackground = NO;
        MirrorWindowPiPController *pip = [[MirrorWindowPiPController alloc] initWithWindow:win];
        assert(!pip.isPiPMode);
        [pip setPiPEnabled:YES];
        assert(pip.isPiPMode);
        assert(win.movableByWindowBackground == YES);
        [pip setPiPEnabled:NO];
        assert(!pip.isPiPMode);
        assert(win.movableByWindowBackground == NO);

        // 2. Zero telemetry renders "0 fps • 0.0 Mbps", never "-- fps"
        toggle_telemetry_overlay(win);
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];
        NSView *pillView = nil;
        for (NSView *sub in win.contentView.subviews) {
            if ([NSStringFromClass([sub class]) isEqualToString:@"MirrorTelemetryPillView"]) {
                pillView = sub;
                break;
            }
        }
        assert(pillView != nil);
        update_telemetry_overlay(0.0, 0.0, 1.0, @"USB", win);
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];
        NSTextField *telemetryLabel = nil;
        for (NSView *sub in pillView.subviews) {
            if ([sub isKindOfClass:[NSTextField class]]) {
                telemetryLabel = (NSTextField *)sub;
                break;
            }
        }
        assert(telemetryLabel != nil);
        assert([telemetryLabel.stringValue containsString:@"USB"]);
        assert([telemetryLabel.stringValue containsString:@"0 fps"]);
        assert([telemetryLabel.stringValue containsString:@"0.0 Mbps"]);
        assert([telemetryLabel.stringValue containsString:@"1 ms"]);
        toggle_telemetry_overlay(win);
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];

        // 3. App Launcher Cmd+Return & Escape key equivalents via root view
        struct sc_controller dummyController;
        memset(&dummyController, 0, sizeof(dummyController));
        s_msg_count = 0;

        MirrorAppLauncherPopoverController *launcher =
            [[MirrorAppLauncherPopoverController alloc] initWithController:&dummyController];
        __block NSString *launchedPkg = nil;
        __block NSString *launchedName = nil;
        launcher.onLaunchVirtualDisplay = ^(NSString *packageName, NSString *appName) {
            launchedPkg = [packageName copy];
            launchedName = [appName copy];
        };

        [win makeKeyAndOrderFront:nil];
        [launcher togglePopoverRelativeToView:win.contentView];
        uint32_t reqId = launcher.latestRequestId;
        assert(reqId > 0);
        [launcher handleAppListJson:@"[{\"name\":\"Settings\",\"package\":\"com.android.settings\",\"system\":true}]"
                          requestId:reqId];

        NSView *rootView = launcher.popover.contentViewController.view;
        assert(rootView != nil);
        NSEvent *cmdReturnEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                                 location:NSZeroPoint
                                            modifierFlags:NSEventModifierFlagCommand
                                                timestamp:1.0
                                             windowNumber:0
                                                  context:nil
                                               characters:@"\r"
                              charactersIgnoringModifiers:@"\r"
                                                isARepeat:NO
                                                  keyCode:36];
        BOOL handledCmdReturn = [rootView performKeyEquivalent:cmdReturnEvt];
        assert(handledCmdReturn == YES);
        assert([launchedPkg isEqualToString:@"com.android.settings"]);
        assert([launchedName isEqualToString:@"Settings"]);

        // Reopen and verify Escape closes via performKeyEquivalent:
        [launcher togglePopoverRelativeToView:win.contentView];
        NSEvent *escEvt = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                           location:NSZeroPoint
                                      modifierFlags:0
                                          timestamp:1.1
                                       windowNumber:0
                                            context:nil
                                         characters:@"\x1b"
                        charactersIgnoringModifiers:@"\x1b"
                                          isARepeat:NO
                                            keyCode:53];
        BOOL handledEsc = [rootView performKeyEquivalent:escEvt];
        assert(handledEsc == YES);
        [launcher detachController];
        [launcher close];

        // 4. Volume Up menu key equivalents (Cmd+=, Cmd+Shift+=, Cmd+Shift++, Cmd+KP_Plus) & Volume Down (Cmd+-)
        MockMenuTarget *menuTarget = [[MockMenuTarget alloc] init];
        setup_app_menu(@"Pixel 6a", menuTarget);
        NSMenu *mainMenu = [NSApp mainMenu];

        NSMenu *deviceMenu = [mainMenu itemAtIndex:1].submenu;
        NSInteger deviceTotalVolUpCount = 0;
        NSInteger deviceVisibleVolUpCount = 0;
        for (NSMenuItem *item in deviceMenu.itemArray) {
            if ([item.title isEqualToString:@"Volume Up"]) {
                deviceTotalVolUpCount++;
                if (!item.isHidden) {
                    deviceVisibleVolUpCount++;
                }
            }
        }
        assert(deviceTotalVolUpCount == 1);
        assert(deviceVisibleVolUpCount == 1);

        NSEvent *cmdEq = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                          location:NSZeroPoint
                                     modifierFlags:NSEventModifierFlagCommand
                                         timestamp:1.0
                                      windowNumber:0
                                           context:nil
                                        characters:@"="
                       charactersIgnoringModifiers:@"="
                                         isARepeat:NO
                                           keyCode:24];
        assert([mainMenu performKeyEquivalent:cmdEq]);
        assert(menuTarget.volUpCount == 1);

        NSEvent *cmdShiftEq = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                               location:NSZeroPoint
                                          modifierFlags:(NSEventModifierFlagCommand | NSEventModifierFlagShift)
                                              timestamp:1.1
                                           windowNumber:0
                                                context:nil
                                             characters:@"+"
                            charactersIgnoringModifiers:@"="
                                              isARepeat:NO
                                                keyCode:24];
        assert([mainMenu performKeyEquivalent:cmdShiftEq]);
        assert(menuTarget.volUpCount == 2);

        NSEvent *cmdShiftPlus = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                                 location:NSZeroPoint
                                            modifierFlags:(NSEventModifierFlagCommand | NSEventModifierFlagShift)
                                                timestamp:1.2
                                             windowNumber:0
                                                  context:nil
                                               characters:@"+"
                              charactersIgnoringModifiers:@"+"
                                                isARepeat:NO
                                                  keyCode:24];
        assert([mainMenu performKeyEquivalent:cmdShiftPlus]);
        assert(menuTarget.volUpCount == 3);

        NSEvent *cmdKpPlus = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                              location:NSZeroPoint
                                         modifierFlags:(NSEventModifierFlagCommand | NSEventModifierFlagNumericPad)
                                             timestamp:1.3
                                          windowNumber:0
                                               context:nil
                                            characters:@"+"
                           charactersIgnoringModifiers:@"+"
                                             isARepeat:NO
                                               keyCode:69];
        assert([mainMenu performKeyEquivalent:cmdKpPlus]);
        assert(menuTarget.volUpCount == 4);

        NSEvent *cmdMinus = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                             location:NSZeroPoint
                                        modifierFlags:NSEventModifierFlagCommand
                                            timestamp:1.4
                                         windowNumber:0
                                              context:nil
                                           characters:@"-"
                          charactersIgnoringModifiers:@"-"
                                            isARepeat:NO
                                              keyCode:27];
        assert([mainMenu performKeyEquivalent:cmdMinus]);
        assert(menuTarget.volDownCount == 1);

        // 5. Phone Files: empty thumbnail cleans pending requests & directory drag promise is guarded
        MirrorPhoneFilesPopoverController *filesPopover =
            [[MirrorPhoneFilesPopoverController alloc] initWithController:&dummyController];
        [filesPopover togglePopoverRelativeToView:win.contentView];
        uint32_t filesReqId = filesPopover.latestRequestId;
        assert(filesReqId > 0);
        [filesPopover handleFileListJson:@"[{\"name\":\"DCIM\",\"path\":\"/sdcard/DCIM\",\"is_dir\":true},{\"name\":\"photo.jpg\",\"path\":\"/sdcard/photo.jpg\",\"size\":1024,\"is_dir\":false}]"
                               requestId:filesReqId];
        // Rendering row 1 triggers thumbnail request
        [filesPopover.tableView layoutSubtreeIfNeeded];
        // Even if cell wasn't materialized offscreen, verify empty thumb response clears pendingThumbRequests
        filesPopover.pendingThumbRequests[@(9999)] = @"/sdcard/photo.jpg";
        ui_macos_on_file_thumb_received(9999, NULL, 0);
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];
        assert(filesPopover.pendingThumbRequests[@(9999)] == nil);

        // Directory row must NOT yield an NSFilePromiseProvider
        assert([filesPopover tableView:filesPopover.tableView pasteboardWriterForRow:0] == nil);
        id fileWriter = [filesPopover tableView:filesPopover.tableView pasteboardWriterForRow:1];
        assert([fileWriter isKindOfClass:[NSFilePromiseProvider class]]);

        // Even if a promise provider somehow carries a directory, writePromiseToURL must fail immediately
        NSFilePromiseProvider *dirPromise = [[NSFilePromiseProvider alloc] initWithFileType:@"public.folder" delegate:(id)filesPopover];
        dirPromise.userInfo = [(NSFilePromiseProvider *)fileWriter userInfo]; // replace with dir check via row 0? Let's test nil userInfo too
        dirPromise.userInfo = nil;
        __block NSError *promiseErr = nil;
        [filesPopover filePromiseProvider:dirPromise
                        writePromiseToURL:[NSURL fileURLWithPath:@"/tmp/nonexistent_dir_test"]
                        completionHandler:^(NSError * _Nullable errorOrNil) {
            promiseErr = errorOrNil;
        }];
        assert(promiseErr != nil);

        [filesPopover detachController];
        [filesPopover close];

        // 6. Initial physical display power state matches ui_macos_set_initial_display_power
        ui_macos_set_initial_display_power(true);
        MirrorGuardOverlayController *onOverlay =
            [[MirrorGuardOverlayController alloc] initWithWindow:win
                                                      controller:&dummyController
                                                           title:@"Pixel 6a"];
        assert(onOverlay != nil);
        assert([[onOverlay valueForKey:@"physicalDisplayOn"] boolValue] == YES);

        ui_macos_set_initial_display_power(false);
        MirrorGuardOverlayController *offOverlay =
            [[MirrorGuardOverlayController alloc] initWithWindow:win
                                                      controller:&dummyController
                                                           title:@"Pixel 6a"];
        assert(offOverlay != nil);
        assert([[offOverlay valueForKey:@"physicalDisplayOn"] boolValue] == NO);
        ui_macos_set_initial_display_power(true);

        // 7. PiP exitPiPWithoutAnimation restores state cleanly & handles pending fullscreen exit
        [pip setPiPEnabled:YES];
        assert(pip.isPiPMode);
        assert(win.movableByWindowBackground == YES);
        [pip exitPiPWithoutAnimation];
        assert(!pip.isPiPMode);
        assert(win.movableByWindowBackground == NO);

        [win close];
    }
}

static int s_menuTrackingRenderCount = 0;
static BOOL s_menuTrackingAllMainThread = YES;

static void
test_menu_tracking_render_cb(struct sc_screen *screen) {
    (void)screen;
    if (![NSThread isMainThread]) {
        s_menuTrackingAllMainThread = NO;
    }
    s_menuTrackingRenderCount++;
}

static void
test_menu_tracking_frame_render(void) {
    @autoreleasepool {
        NSWindow *win = [[NSWindow alloc] initWithContentRect:NSMakeRect(100, 100, 320, 640)
                                                    styleMask:NSWindowStyleMaskBorderless
                                                      backing:NSBackingStoreBuffered
                                                        defer:NO];
        win.releasedWhenClosed = NO;
        struct sc_controller dummyCtrl;
        memset(&dummyCtrl, 0, sizeof(dummyCtrl));
        struct sc_screen dummyScreen;
        memset(&dummyScreen, 0, sizeof(dummyScreen));

        MirrorGuardOverlayController *overlay =
            [[MirrorGuardOverlayController alloc] initWithWindow:win
                                                      controller:&dummyCtrl
                                                           title:@"Pixel 6a"];
        assert(overlay != nil);
        assert(ui_macos_is_native_display_active());

        ui_macos_attach_display(&dummyScreen, NULL);
        ui_macos_set_frame_render_handler(test_menu_tracking_render_cb);

        s_menuTrackingRenderCount = 0;
        s_menuTrackingAllMainThread = YES;

        NSMenu *menu = [[NSMenu alloc] initWithTitle:@"MenuBarTest"];
        [menu addItemWithTitle:@"Item" action:nil keyEquivalent:@""];

        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            usleep(40000);
            for (int i = 0; i < 4; ++i) {
                ui_macos_schedule_frame_render();
                usleep(25000);
            }
            usleep(40000);
            dispatch_async(dispatch_get_main_queue(), ^{
                [menu cancelTracking];
            });
        });

        [menu popUpMenuPositioningItem:nil atLocation:NSMakePoint(100, 100) inView:nil];

        assert(s_menuTrackingAllMainThread);
        assert(s_menuTrackingRenderCount >= 3);

        ui_macos_set_frame_render_handler(NULL);
        ui_macos_attach_display(NULL, NULL);
        [win close];
    }
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    [NSApplication sharedApplication];

    test_toolbar_controller_lifecycle();
    test_trackpad_gesture_controller();
    test_control_msg_injections();
    test_window_overlay_and_fullscreen();
    test_menubar_status_item();
    test_hud_function_call();
    test_display_view_and_avsamplebuffer_layer();
    test_input_bridge_event_forwarding();
    test_fixes_regression_cases();
    test_session_feature_regressions();
    test_menu_tracking_frame_render();

    return 0;
}
