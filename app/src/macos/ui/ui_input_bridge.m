#import "ui_input_bridge.h"
#import "ui_internal.h"
#include <math.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "input_manager.h"
#include "controller.h"
#include "control_msg.h"
#include "screen.h"
#pragma clang diagnostic pop

#include "util/log.h"

@interface MirrorInputBridge () {
    NSEventModifierFlags _lastModifierFlags;
}
@end

@implementation MirrorInputBridge

- (instancetype)initWithDisplayView:(NSView *)displayView
                       inputManager:(struct sc_input_manager *)inputManager
                         controller:(struct sc_controller *)controller
                             screen:(struct sc_screen *)screen {
    self = [super init];
    if (self) {
        _displayView = displayView;
        _inputManager = inputManager;
        _controller = controller;
        _screen = screen;
        _lastModifierFlags = 0;
        _trackpadController = [[MirrorTrackpadGestureController alloc] initWithSink:self];
    }
    return self;
}

#pragma mark - Helper Mappings

static SDL_Keycode sdlKeycodeFromMacKeyCode(unsigned short keyCode, NSString *characters) {
    switch (keyCode) {
        // Letters
        case 0:  return SDLK_A;
        case 1:  return SDLK_S;
        case 2:  return SDLK_D;
        case 3:  return SDLK_F;
        case 4:  return SDLK_H;
        case 5:  return SDLK_G;
        case 6:  return SDLK_Z;
        case 7:  return SDLK_X;
        case 8:  return SDLK_C;
        case 9:  return SDLK_V;
        case 11: return SDLK_B;
        case 12: return SDLK_Q;
        case 13: return SDLK_W;
        case 14: return SDLK_E;
        case 15: return SDLK_R;
        case 16: return SDLK_Y;
        case 17: return SDLK_T;
        case 31: return SDLK_O;
        case 32: return SDLK_U;
        case 34: return SDLK_I;
        case 35: return SDLK_P;
        case 37: return SDLK_L;
        case 38: return SDLK_J;
        case 40: return SDLK_K;
        case 45: return SDLK_N;
        case 46: return SDLK_M;

        // Numbers
        case 18: return SDLK_1;
        case 19: return SDLK_2;
        case 20: return SDLK_3;
        case 21: return SDLK_4;
        case 23: return SDLK_5;
        case 22: return SDLK_6;
        case 26: return SDLK_7;
        case 28: return SDLK_8;
        case 25: return SDLK_9;
        case 29: return SDLK_0;

        // Special & Navigation
        case 36: return SDLK_RETURN;
        case 48: return SDLK_TAB;
        case 49: return SDLK_SPACE;
        case 51: return SDLK_BACKSPACE;
        case 53: return SDLK_ESCAPE;
        case 115: return SDLK_HOME;
        case 117: return SDLK_DELETE;
        case 119: return SDLK_END;
        case 116: return SDLK_PAGEUP;
        case 121: return SDLK_PAGEDOWN;
        case 123: return SDLK_LEFT;
        case 124: return SDLK_RIGHT;
        case 125: return SDLK_DOWN;
        case 126: return SDLK_UP;

        // Function keys
        case 122: return SDLK_F1;
        case 120: return SDLK_F2;
        case 99:  return SDLK_F3;
        case 118: return SDLK_F4;
        case 96:  return SDLK_F5;
        case 97:  return SDLK_F6;
        case 98:  return SDLK_F7;
        case 100: return SDLK_F8;
        case 101: return SDLK_F9;
        case 109: return SDLK_F10;
        case 103: return SDLK_F11;
        case 111: return SDLK_F12;

        // Modifier keys
        case 55: return SDLK_LGUI;
        case 54: return SDLK_RGUI;
        case 56: return SDLK_LSHIFT;
        case 60: return SDLK_RSHIFT;
        case 58: return SDLK_LALT;
        case 61: return SDLK_RALT;
        case 59: return SDLK_LCTRL;
        case 62: return SDLK_RCTRL;
        case 57: return SDLK_CAPSLOCK;

        // Punctuation
        case 27: return SDLK_MINUS;
        case 24: return SDLK_EQUALS;
        case 33: return SDLK_LEFTBRACKET;
        case 30: return SDLK_RIGHTBRACKET;
        case 42: return SDLK_BACKSLASH;
        case 41: return SDLK_SEMICOLON;
        case 39: return SDLK_APOSTROPHE;
        case 43: return SDLK_COMMA;
        case 47: return SDLK_PERIOD;
        case 44: return SDLK_SLASH;
        case 50: return SDLK_GRAVE;

        default:
            break;
    }

    if (characters && characters.length > 0) {
        unichar ch = [characters characterAtIndex:0];
        if (ch >= 32 && ch <= 126) {
            if (ch >= 'A' && ch <= 'Z') {
                return (SDL_Keycode)(ch + ('a' - 'A'));
            }
            return (SDL_Keycode)ch;
        }
    }

    return SDLK_UNKNOWN;
}

static SDL_Scancode sdlScancodeFromMacKeyCode(unsigned short keyCode) {
    switch (keyCode) {
        // Letters
        case 0:  return SDL_SCANCODE_A;
        case 1:  return SDL_SCANCODE_S;
        case 2:  return SDL_SCANCODE_D;
        case 3:  return SDL_SCANCODE_F;
        case 4:  return SDL_SCANCODE_H;
        case 5:  return SDL_SCANCODE_G;
        case 6:  return SDL_SCANCODE_Z;
        case 7:  return SDL_SCANCODE_X;
        case 8:  return SDL_SCANCODE_C;
        case 9:  return SDL_SCANCODE_V;
        case 11: return SDL_SCANCODE_B;
        case 12: return SDL_SCANCODE_Q;
        case 13: return SDL_SCANCODE_W;
        case 14: return SDL_SCANCODE_E;
        case 15: return SDL_SCANCODE_R;
        case 16: return SDL_SCANCODE_Y;
        case 17: return SDL_SCANCODE_T;
        case 31: return SDL_SCANCODE_O;
        case 32: return SDL_SCANCODE_U;
        case 34: return SDL_SCANCODE_I;
        case 35: return SDL_SCANCODE_P;
        case 37: return SDL_SCANCODE_L;
        case 38: return SDL_SCANCODE_J;
        case 40: return SDL_SCANCODE_K;
        case 45: return SDL_SCANCODE_N;
        case 46: return SDL_SCANCODE_M;

        // Numbers
        case 18: return SDL_SCANCODE_1;
        case 19: return SDL_SCANCODE_2;
        case 20: return SDL_SCANCODE_3;
        case 21: return SDL_SCANCODE_4;
        case 23: return SDL_SCANCODE_5;
        case 22: return SDL_SCANCODE_6;
        case 26: return SDL_SCANCODE_7;
        case 28: return SDL_SCANCODE_8;
        case 25: return SDL_SCANCODE_9;
        case 29: return SDL_SCANCODE_0;

        // Special & Navigation
        case 36: return SDL_SCANCODE_RETURN;
        case 48: return SDL_SCANCODE_TAB;
        case 49: return SDL_SCANCODE_SPACE;
        case 51: return SDL_SCANCODE_BACKSPACE;
        case 53: return SDL_SCANCODE_ESCAPE;
        case 115: return SDL_SCANCODE_HOME;
        case 117: return SDL_SCANCODE_DELETE;
        case 119: return SDL_SCANCODE_END;
        case 116: return SDL_SCANCODE_PAGEUP;
        case 121: return SDL_SCANCODE_PAGEDOWN;
        case 123: return SDL_SCANCODE_LEFT;
        case 124: return SDL_SCANCODE_RIGHT;
        case 125: return SDL_SCANCODE_DOWN;
        case 126: return SDL_SCANCODE_UP;

        // Function keys
        case 122: return SDL_SCANCODE_F1;
        case 120: return SDL_SCANCODE_F2;
        case 99:  return SDL_SCANCODE_F3;
        case 118: return SDL_SCANCODE_F4;
        case 96:  return SDL_SCANCODE_F5;
        case 97:  return SDL_SCANCODE_F6;
        case 98:  return SDL_SCANCODE_F7;
        case 100: return SDL_SCANCODE_F8;
        case 101: return SDL_SCANCODE_F9;
        case 109: return SDL_SCANCODE_F10;
        case 103: return SDL_SCANCODE_F11;
        case 111: return SDL_SCANCODE_F12;

        // Modifiers
        case 55: return SDL_SCANCODE_LGUI;
        case 54: return SDL_SCANCODE_RGUI;
        case 56: return SDL_SCANCODE_LSHIFT;
        case 60: return SDL_SCANCODE_RSHIFT;
        case 58: return SDL_SCANCODE_LALT;
        case 61: return SDL_SCANCODE_RALT;
        case 59: return SDL_SCANCODE_LCTRL;
        case 62: return SDL_SCANCODE_RCTRL;
        case 57: return SDL_SCANCODE_CAPSLOCK;

        // Punctuation
        case 27: return SDL_SCANCODE_MINUS;
        case 24: return SDL_SCANCODE_EQUALS;
        case 33: return SDL_SCANCODE_LEFTBRACKET;
        case 30: return SDL_SCANCODE_RIGHTBRACKET;
        case 42: return SDL_SCANCODE_BACKSLASH;
        case 41: return SDL_SCANCODE_SEMICOLON;
        case 39: return SDL_SCANCODE_APOSTROPHE;
        case 43: return SDL_SCANCODE_COMMA;
        case 47: return SDL_SCANCODE_PERIOD;
        case 44: return SDL_SCANCODE_SLASH;
        case 50: return SDL_SCANCODE_GRAVE;

        default: return SDL_SCANCODE_UNKNOWN;
    }
}

static SDL_Keymod sdlModifiersFromMacFlags(NSEventModifierFlags flags) {
    SDL_Keymod mod = 0;
    if (flags & NSEventModifierFlagShift)   mod |= SDL_KMOD_SHIFT;
    if (flags & NSEventModifierFlagControl) mod |= SDL_KMOD_CTRL;
    if (flags & NSEventModifierFlagOption)  mod |= SDL_KMOD_ALT;
    if (flags & NSEventModifierFlagCommand) mod |= SDL_KMOD_GUI;
    if (flags & NSEventModifierFlagCapsLock) mod |= SDL_KMOD_CAPS;
    return mod;
}

- (NSPoint)convertedPointFromEvent:(NSEvent *)event snapEdge:(BOOL)snapEdge {
    if (!_displayView) {
        return NSZeroPoint;
    }
    NSPoint loc = [_displayView convertPoint:event.locationInWindow fromView:nil];
    if (snapEdge && _trackpadController) {
        loc = [_trackpadController snappedViewPointFromViewPoint:loc inViewBounds:_displayView.bounds];
    }
    CGFloat viewHeight = _displayView.bounds.size.height;
    return NSMakePoint(loc.x, MAX(0.0, viewHeight - loc.y));
}

- (NSPoint)convertedPointFromEvent:(NSEvent *)event {
    return [self convertedPointFromEvent:event snapEdge:NO];
}

#pragma mark - Mouse Events

- (void)processMouseButton:(NSEvent *)event down:(BOOL)down button:(uint8_t)button snapEdge:(BOOL)snapEdge {
    NSPoint pt = [self convertedPointFromEvent:event snapEdge:snapEdge];
    SDL_Keymod mod = sdlModifiersFromMacFlags(event.modifierFlags);
    SDL_SetModState(mod);

    SDL_Event sdlEvent;
    memset(&sdlEvent, 0, sizeof(sdlEvent));
    sdlEvent.type = down ? SDL_EVENT_MOUSE_BUTTON_DOWN : SDL_EVENT_MOUSE_BUTTON_UP;
    sdlEvent.button.type = sdlEvent.type;
    sdlEvent.button.down = down;
    sdlEvent.button.button = button;
    sdlEvent.button.clicks = (uint8_t)MAX(1, event.clickCount);
    sdlEvent.button.x = (float)pt.x;
    sdlEvent.button.y = (float)pt.y;
    sdlEvent.button.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
    sdlEvent.button.timestamp = (uint64_t)(event.timestamp * 1e9);

    [self dispatchSdlEvent:&sdlEvent];
}

- (void)processMouseButton:(NSEvent *)event down:(BOOL)down button:(uint8_t)button {
    [self processMouseButton:event down:down button:button snapEdge:NO];
}

- (void)processMouseDown:(NSEvent *)event {
    // Invisible edge-snapping: clamp near-edge clicks to exact boundary for Android edge gestures
    [self processMouseButton:event down:YES button:SDL_BUTTON_LEFT snapEdge:YES];
}

- (void)processMouseUp:(NSEvent *)event {
    [self processMouseButton:event down:NO button:SDL_BUTTON_LEFT];
}

- (void)processRightMouseDown:(NSEvent *)event {
    [self processMouseButton:event down:YES button:SDL_BUTTON_RIGHT];
}

- (void)processRightMouseUp:(NSEvent *)event {
    [self processMouseButton:event down:NO button:SDL_BUTTON_RIGHT];
}

- (void)processOtherMouseDown:(NSEvent *)event {
    uint8_t button = (event.buttonNumber == 2) ? SDL_BUTTON_MIDDLE : (uint8_t)event.buttonNumber;
    [self processMouseButton:event down:YES button:button];
}

- (void)processOtherMouseUp:(NSEvent *)event {
    uint8_t button = (event.buttonNumber == 2) ? SDL_BUTTON_MIDDLE : (uint8_t)event.buttonNumber;
    [self processMouseButton:event down:NO button:button];
}

- (void)processMouseMotion:(NSEvent *)event {
    NSPoint pt = [self convertedPointFromEvent:event];

    SDL_Event sdlEvent;
    memset(&sdlEvent, 0, sizeof(sdlEvent));
    sdlEvent.type = SDL_EVENT_MOUSE_MOTION;
    sdlEvent.motion.type = SDL_EVENT_MOUSE_MOTION;
    sdlEvent.motion.x = (float)pt.x;
    sdlEvent.motion.y = (float)pt.y;
    sdlEvent.motion.xrel = (float)event.deltaX;
    sdlEvent.motion.yrel = (float)event.deltaY;
    sdlEvent.motion.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
    sdlEvent.motion.timestamp = (uint64_t)(event.timestamp * 1e9);

    [self dispatchSdlEvent:&sdlEvent];
}

- (void)processMouseMoved:(NSEvent *)event {
    [self processMouseMotion:event];
}

- (void)processMouseDragged:(NSEvent *)event {
    [self processMouseMotion:event];
}

- (void)processRightMouseDragged:(NSEvent *)event {
    [self processMouseMotion:event];
}

- (void)processOtherMouseDragged:(NSEvent *)event {
    [self processMouseMotion:event];
}

- (void)processScrollWheel:(NSEvent *)event {
    if (_trackpadController && _displayView) {
        [_trackpadController handleScrollWheel:event inView:_displayView];
        return;
    }
    NSPoint pt = [self convertedPointFromEvent:event];
    [self sendScrollAtPoint:pt hScroll:(float)event.scrollingDeltaX vScroll:(float)event.scrollingDeltaY];
}

- (void)processMagnify:(NSEvent *)event {
    if (_trackpadController && _displayView) {
        [_trackpadController handleMagnify:event inView:_displayView];
    }
}

- (void)processRotate:(NSEvent *)event {
    if (_trackpadController && _displayView) {
        [_trackpadController handleRotate:event inView:_displayView];
    }
}

- (void)cancelActiveTrackpadTouches {
    [_trackpadController cancelActiveTouches];
}

#pragma mark - MirrorScrcpyInputSink

- (CGSize)deviceSize {
    if (_screen && _screen->frame_size.width > 0 && _screen->frame_size.height > 0) {
        return CGSizeMake((CGFloat)_screen->frame_size.width,
                          (CGFloat)_screen->frame_size.height);
    }
    if (_displayView && _displayView.bounds.size.width > 0 && _displayView.bounds.size.height > 0) {
        return _displayView.bounds.size;
    }
    return CGSizeZero;
}

- (void)sendTouchWithAction:(MirrorTouchAction)action
                  pointerId:(uint64_t)pointerId
                      point:(CGPoint)point
                   pressure:(float)pressure {
    if (!_controller) {
        return;
    }
    CGSize devSize = self.deviceSize;
    if (devSize.width <= 0.0 || devSize.height <= 0.0) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT,
        .inject_touch_event = {
            .action = (enum android_motionevent_action)action,
            .action_button = 0,
            .buttons = 0,
            .pointer_id = pointerId,
            .position = {
                .point = {
                    .x = (int32_t)llround(point.x),
                    .y = (int32_t)llround(point.y),
                },
                .screen_size = {
                    .width = (uint16_t)devSize.width,
                    .height = (uint16_t)devSize.height,
                },
            },
            .pressure = pressure,
        },
    };
    sc_controller_push_msg(_controller, &msg);
}

- (void)sendScrollAtPoint:(CGPoint)point
                  hScroll:(float)hScroll
                  vScroll:(float)vScroll {
    if (_controller) {
        CGSize devSize = self.deviceSize;
        if (devSize.width <= 0.0 || devSize.height <= 0.0) {
            return;
        }
        struct sc_control_msg msg = {
            .type = SC_CONTROL_MSG_TYPE_INJECT_SCROLL_EVENT,
            .inject_scroll_event = {
                .position = {
                    .point = {
                        .x = (int32_t)llround(point.x),
                        .y = (int32_t)llround(point.y),
                    },
                    .screen_size = {
                        .width = (uint16_t)devSize.width,
                        .height = (uint16_t)devSize.height,
                    },
                },
                .hscroll = hScroll,
                .vscroll = vScroll,
                .buttons = 0,
            },
        };
        sc_controller_push_msg(_controller, &msg);
        return;
    }

    SDL_Event sdlEvent;
    memset(&sdlEvent, 0, sizeof(sdlEvent));
    sdlEvent.type = SDL_EVENT_MOUSE_WHEEL;
    sdlEvent.wheel.type = SDL_EVENT_MOUSE_WHEEL;
    sdlEvent.wheel.x = hScroll;
    sdlEvent.wheel.y = vScroll;
    sdlEvent.wheel.direction = SDL_MOUSEWHEEL_NORMAL;
    sdlEvent.wheel.mouse_x = (float)point.x;
    sdlEvent.wheel.mouse_y = (float)point.y;
    [self dispatchSdlEvent:&sdlEvent];
}

- (void)sendKeycode:(int32_t)keycode {
    if (!_controller) {
        return;
    }
    inject_single_keycode(_controller, keycode);
}

#pragma mark - Keyboard Events

- (void)processKeyEvent:(NSEvent *)event down:(BOOL)down {
    SDL_Keycode keycode = sdlKeycodeFromMacKeyCode(event.keyCode, event.charactersIgnoringModifiers);
    SDL_Scancode scancode = sdlScancodeFromMacKeyCode(event.keyCode);
    SDL_Keymod mod = sdlModifiersFromMacFlags(event.modifierFlags);
    SDL_SetModState(mod);

    SDL_Event sdlEvent;
    memset(&sdlEvent, 0, sizeof(sdlEvent));
    sdlEvent.type = down ? SDL_EVENT_KEY_DOWN : SDL_EVENT_KEY_UP;
    sdlEvent.key.type = sdlEvent.type;
    sdlEvent.key.down = down;
    sdlEvent.key.repeat = event.isARepeat;
    sdlEvent.key.key = keycode;
    sdlEvent.key.scancode = scancode;
    sdlEvent.key.mod = mod;
    sdlEvent.key.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
    sdlEvent.key.timestamp = (uint64_t)(event.timestamp * 1e9);

    [self dispatchSdlEvent:&sdlEvent];
}

- (void)processKeyDown:(NSEvent *)event {
    [self processKeyEvent:event down:YES];
}

- (void)processKeyUp:(NSEvent *)event {
    [self processKeyEvent:event down:NO];
}

- (void)processFlagsChanged:(NSEvent *)event {
    NSEventModifierFlags newFlags = event.modifierFlags;
    NSEventModifierFlags oldFlags = _lastModifierFlags;
    _lastModifierFlags = newFlags;

    SDL_Keymod mod = sdlModifiersFromMacFlags(newFlags);
    SDL_SetModState(mod);

    SDL_Keycode specificKey = SDLK_UNKNOWN;
    SDL_Scancode specificScancode = SDL_SCANCODE_UNKNOWN;
    NSEventModifierFlags matchingFlag = 0;

    switch (event.keyCode) {
        case 55: specificKey = SDLK_LGUI; specificScancode = SDL_SCANCODE_LGUI; matchingFlag = NSEventModifierFlagCommand; break;
        case 54: specificKey = SDLK_RGUI; specificScancode = SDL_SCANCODE_RGUI; matchingFlag = NSEventModifierFlagCommand; break;
        case 56: specificKey = SDLK_LSHIFT; specificScancode = SDL_SCANCODE_LSHIFT; matchingFlag = NSEventModifierFlagShift; break;
        case 60: specificKey = SDLK_RSHIFT; specificScancode = SDL_SCANCODE_RSHIFT; matchingFlag = NSEventModifierFlagShift; break;
        case 58: specificKey = SDLK_LALT; specificScancode = SDL_SCANCODE_LALT; matchingFlag = NSEventModifierFlagOption; break;
        case 61: specificKey = SDLK_RALT; specificScancode = SDL_SCANCODE_RALT; matchingFlag = NSEventModifierFlagOption; break;
        case 59: specificKey = SDLK_LCTRL; specificScancode = SDL_SCANCODE_LCTRL; matchingFlag = NSEventModifierFlagControl; break;
        case 62: specificKey = SDLK_RCTRL; specificScancode = SDL_SCANCODE_RCTRL; matchingFlag = NSEventModifierFlagControl; break;
        case 57: specificKey = SDLK_CAPSLOCK; specificScancode = SDL_SCANCODE_CAPSLOCK; matchingFlag = NSEventModifierFlagCapsLock; break;
        default: break;
    }

    if (specificKey != SDLK_UNKNOWN) {
        BOOL isSet = (newFlags & matchingFlag) != 0;
        SDL_Event sdlEvent;
        memset(&sdlEvent, 0, sizeof(sdlEvent));
        sdlEvent.type = isSet ? SDL_EVENT_KEY_DOWN : SDL_EVENT_KEY_UP;
        sdlEvent.key.type = sdlEvent.type;
        sdlEvent.key.down = isSet;
        sdlEvent.key.repeat = NO;
        sdlEvent.key.key = specificKey;
        sdlEvent.key.scancode = specificScancode;
        sdlEvent.key.mod = mod;
        sdlEvent.key.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
        sdlEvent.key.timestamp = (uint64_t)(event.timestamp * 1e9);
        [self dispatchSdlEvent:&sdlEvent];
        return;
    }

    struct ModDiff {
        NSEventModifierFlags flag;
        SDL_Keycode keycode;
        SDL_Scancode scancode;
    } diffs[] = {
        { NSEventModifierFlagShift,   SDLK_LSHIFT, SDL_SCANCODE_LSHIFT },
        { NSEventModifierFlagControl, SDLK_LCTRL,  SDL_SCANCODE_LCTRL  },
        { NSEventModifierFlagOption,  SDLK_LALT,   SDL_SCANCODE_LALT   },
        { NSEventModifierFlagCommand, SDLK_LGUI,   SDL_SCANCODE_LGUI   },
        { NSEventModifierFlagCapsLock, SDLK_CAPSLOCK, SDL_SCANCODE_CAPSLOCK },
    };

    for (size_t i = 0; i < sizeof(diffs) / sizeof(diffs[0]); ++i) {
        BOOL wasSet = (oldFlags & diffs[i].flag) != 0;
        BOOL isSet = (newFlags & diffs[i].flag) != 0;
        if (wasSet != isSet) {
            SDL_Event sdlEvent;
            memset(&sdlEvent, 0, sizeof(sdlEvent));
            sdlEvent.type = isSet ? SDL_EVENT_KEY_DOWN : SDL_EVENT_KEY_UP;
            sdlEvent.key.type = sdlEvent.type;
            sdlEvent.key.down = isSet;
            sdlEvent.key.repeat = NO;
            sdlEvent.key.key = diffs[i].keycode;
            sdlEvent.key.scancode = diffs[i].scancode;
            sdlEvent.key.mod = mod;
            sdlEvent.key.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
            sdlEvent.key.timestamp = (uint64_t)(event.timestamp * 1e9);
            [self dispatchSdlEvent:&sdlEvent];
        }
    }
}

#pragma mark - Text Input

- (void)processTextInput:(NSString *)text {
    if (!text || text.length == 0) {
        return;
    }

    const char *utf8 = [text UTF8String];
    if (!utf8) {
        return;
    }

    SDL_Event textEvent;
    memset(&textEvent, 0, sizeof(textEvent));
    textEvent.type = SDL_EVENT_TEXT_INPUT;
    textEvent.text.type = SDL_EVENT_TEXT_INPUT;
    textEvent.text.text = utf8;
    textEvent.text.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
    [self dispatchSdlEvent:&textEvent];
}

#pragma mark - Drag and Drop

- (BOOL)processDragOperation:(id<NSDraggingInfo>)sender {
    NSPasteboard *pboard = [sender draggingPasteboard];
    NSArray *urls = [pboard readObjectsForClasses:@[[NSURL class]] options:nil];
    if (!urls || urls.count == 0) {
        return NO;
    }

    BOOL processedAny = NO;
    for (NSURL *url in urls) {
        if (!url.isFileURL) {
            continue;
        }
        const char *path = [url.path UTF8String];
        if (!path) {
            continue;
        }

        SDL_Event dropEvent;
        memset(&dropEvent, 0, sizeof(dropEvent));
        dropEvent.type = SDL_EVENT_DROP_FILE;
        dropEvent.drop.type = SDL_EVENT_DROP_FILE;
        dropEvent.drop.data = path;
        dropEvent.drop.source = NULL;
        dropEvent.drop.windowID = (_screen && _screen->window) ? SDL_GetWindowID(_screen->window) : 0;
        [self dispatchSdlEvent:&dropEvent];
        processedAny = YES;
    }
    if (processedAny) {
        [[NSHapticFeedbackManager defaultPerformer]
            performFeedbackPattern:NSHapticFeedbackPatternAlignment
                   performanceTime:NSHapticFeedbackPerformanceTimeNow];
    }
    return processedAny;
}

#include <dlfcn.h>

#pragma mark - Dispatch

- (void)dispatchSdlEvent:(const SDL_Event *)event {
    if (!event) {
        return;
    }
    if (_onSdlEvent) {
        _onSdlEvent(event);
        return;
    }
    static void (*s_handle_event)(struct sc_input_manager *, const SDL_Event *) = NULL;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        s_handle_event = (void (*)(struct sc_input_manager *, const SDL_Event *))dlsym(RTLD_DEFAULT, "sc_input_manager_handle_event");
    });

    if (_inputManager && s_handle_event) {
        s_handle_event(_inputManager, event);
    } else {
        SDL_PushEvent((SDL_Event *)event);
    }
}

@end
