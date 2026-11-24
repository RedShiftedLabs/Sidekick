#pragma once

#import <AppKit/AppKit.h>
#import "ui_trackpad_gestures.h"
#include <SDL3/SDL.h>

struct sc_input_manager;
struct sc_controller;
struct sc_screen;

@interface MirrorInputBridge : NSObject <MirrorScrcpyInputSink>

@property (nonatomic, weak) NSView *displayView;
@property (nonatomic, assign) struct sc_input_manager *inputManager;
@property (nonatomic, assign) void (*inputHandler)(struct sc_input_manager *im, const SDL_Event *event);
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, assign) struct sc_screen *screen;
@property (nonatomic, strong, readonly) MirrorTrackpadGestureController *trackpadController;
@property (nonatomic, copy) void (^onSdlEvent)(const SDL_Event *event);

- (instancetype)initWithDisplayView:(NSView *)displayView
                       inputManager:(struct sc_input_manager *)inputManager
                         controller:(struct sc_controller *)controller
                             screen:(struct sc_screen *)screen;

- (void)processMouseDown:(NSEvent *)event;
- (void)processMouseUp:(NSEvent *)event;
- (void)processMouseMoved:(NSEvent *)event;
- (void)processMouseDragged:(NSEvent *)event;
- (void)processRightMouseDown:(NSEvent *)event;
- (void)processRightMouseUp:(NSEvent *)event;
- (void)processRightMouseDragged:(NSEvent *)event;
- (void)processOtherMouseDown:(NSEvent *)event;
- (void)processOtherMouseUp:(NSEvent *)event;
- (void)processOtherMouseDragged:(NSEvent *)event;
- (void)processScrollWheel:(NSEvent *)event;
- (void)processMagnify:(NSEvent *)event;
- (void)processRotate:(NSEvent *)event;
- (void)cancelActiveTrackpadTouches;
- (void)cancelLeftMouseTouchAtViewPoint:(NSPoint)viewPoint;
- (void)handleWindowDidResignKey;
- (void)processKeyDown:(NSEvent *)event;
- (void)processKeyUp:(NSEvent *)event;
- (void)processFlagsChanged:(NSEvent *)event;
- (void)processTextInput:(NSString *)text;
- (BOOL)processDragOperation:(id<NSDraggingInfo>)sender;

- (void)dispatchSdlEvent:(const SDL_Event *)event;

@end
