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

    return 0;
}
