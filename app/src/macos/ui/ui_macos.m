#import "ui_macos.h"
#import "ui_internal.h"
#import "ui_toolbar.h"
#import "ui_homebar.h"
#import "ui_hud.h"
#import "ui_status_item.h"
#import "ui_menu.h"

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "controller.h"
#include "control_msg.h"
#pragma clang diagnostic pop

#include "macos/auth/tls_auth_macos.h"
#include "util/log.h"
#include "events.h"

static const char kOverlayControllerKey = 'c';
static __weak NSWindow *s_activeMirrorWindow = nil;

@interface MirrorGuardOverlayController : NSObject
@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, assign) struct sc_controller *controller;
@property (nonatomic, copy) NSString *deviceTitle;

@property (nonatomic, strong) MirrorGuardToolbarController *toolbarController;
@property (nonatomic, strong) MirrorGuardHomeBarView *homeBar;
@property (nonatomic, strong) MirrorGuardStatusItemController *statusItemController;
@property (nonatomic, assign) BOOL physicalDisplayOn;

- (instancetype)initWithWindow:(NSWindow *)window
                    controller:(struct sc_controller *)controller
                         title:(NSString *)title;

- (void)updateLayout;
@end

@implementation MirrorGuardOverlayController

- (instancetype)initWithWindow:(NSWindow *)window
                    controller:(struct sc_controller *)controller
                         title:(NSString *)title {
    self = [super init];
    if (self) {
        _window = window;
        _controller = controller;
        if (title.length > 0 && ![title hasPrefix:@"s-"] && ![title isEqualToString:@"scrcpy"]) {
            _deviceTitle = [title copy];
        } else {
            _deviceTitle = get_default_device_name();
        }
        [self setupUI];
    }
    return self;
}

- (void)dealloc {
    [_toolbarController invalidateTimer];
    [_statusItemController tearDown];
    _toolbarController = nil;
    _homeBar = nil;
    _statusItemController = nil;
}

- (void)setupUI {
    if (!_window || !_window.contentView) {
        return;
    }

    _window.title = _deviceTitle;
    [[NSProcessInfo processInfo] setProcessName:_deviceTitle];
    setup_app_menu(_deviceTitle, self);

    _statusItemController = [[MirrorGuardStatusItemController alloc] initWithWindow:_window
                                                                        deviceTitle:_deviceTitle];
    __weak MirrorGuardOverlayController *weakSelf = self;
    _statusItemController.onPowerClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onPowerClicked:nil];
        }
    };
    _statusItemController.onCloseClicked = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onCloseClicked:nil];
        }
    };
    [_statusItemController setupStatusItem];

    apply_app_icon();

    NSView *contentView = _window.contentView;
    contentView.wantsLayer = YES;
    contentView.layer.masksToBounds = YES;
    contentView.layer.cornerRadius = 44.0;
    contentView.layer.cornerCurve = kCACornerCurveContinuous;
    contentView.layer.borderWidth = 1.5;
    contentView.layer.borderColor = [NSColor colorWithWhite:0.25 alpha:0.9].CGColor;

    _window.opaque = NO;
    _window.backgroundColor = [NSColor clearColor];
    _window.hasShadow = YES;

    // Build Floating Top Hover Toolbar
    _toolbarController = [[MirrorGuardToolbarController alloc] initWithWindow:_window
                                                                  deviceTitle:_deviceTitle];
    _toolbarController.onClose = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onCloseClicked:nil];
        }
    };
    _toolbarController.onMinimize = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onMinClicked:nil];
        }
    };
    _toolbarController.onZoom = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onZoomClicked:nil];
        }
    };
    _toolbarController.onDisplayPowerToggle = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onDisplayPowerToggle:nil];
        }
    };
    _toolbarController.onUnlock = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onUnlockClicked:nil];
        }
    };
    _toolbarController.onBack = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onBackClicked:nil];
        }
    };
    _toolbarController.onHome = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onHomeClicked:nil];
        }
    };
    _toolbarController.onAppSwitch = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onAppSwitchClicked:nil];
        }
    };

    // Bottom Home Indicator Bar (140x5 pt capsule inside 140x20 hit area)
    NSRect contentBounds = contentView.bounds;
    CGFloat homeBarWidth = 140.0;
    CGFloat homeBarHeight = 20.0;
    NSRect homeBarFrame = NSMakeRect((contentBounds.size.width - homeBarWidth) / 2.0,
                                     6.0,
                                     homeBarWidth,
                                     homeBarHeight);
    _homeBar = [[MirrorGuardHomeBarView alloc] initWithFrame:homeBarFrame];
    _homeBar.autoresizingMask = NSViewMinXMargin | NSViewMaxXMargin | NSViewMinYMargin;

    _homeBar.onHomeTapped = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onHomeClicked:nil];
        }
    };
    _homeBar.onAppSwitchSwiped = ^{
        MirrorGuardOverlayController *strongSelf = weakSelf;
        if (strongSelf) {
            [strongSelf onAppSwitchClicked:nil];
        }
    };

    // Add subviews on top of the SDL video view
    [contentView addSubview:_toolbarController.topTrackingView positioned:NSWindowAbove relativeTo:nil];
    [contentView addSubview:_toolbarController.toolbar positioned:NSWindowAbove relativeTo:_toolbarController.topTrackingView];
    [contentView addSubview:_homeBar positioned:NSWindowAbove relativeTo:nil];
}

- (void)updateLayout {
    if (!_window || !_window.contentView) {
        return;
    }

    NSView *contentView = _window.contentView;
    NSRect bounds = contentView.bounds;

    [_toolbarController updateLayoutWithBounds:bounds];

    CGFloat homeBarWidth = 140.0;
    CGFloat homeBarHeight = 20.0;
    _homeBar.frame = NSMakeRect((bounds.size.width - homeBarWidth) / 2.0,
                                6.0,
                                homeBarWidth,
                                homeBarHeight);
}

#pragma mark - Actions

- (void)onCloseClicked:(id)sender {
    (void)sender;
    SDL_Event quit_event;
    quit_event.type = SDL_EVENT_QUIT;
    SDL_PushEvent(&quit_event);
}

- (void)onMinClicked:(id)sender {
    (void)sender;
    [_window miniaturize:nil];
}

- (void)onZoomClicked:(id)sender {
    (void)sender;
    [_window zoom:nil];
}

- (void)onAppSwitchClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_APP_SWITCH);
}

- (void)onHomeClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_HOME);
}

- (void)onBackClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_BACK);
}

- (void)onPowerClicked:(id)sender {
    (void)sender;
    inject_single_keycode(self.controller, AKEYCODE_POWER);
}

- (void)onDisplayPowerOff:(id)sender {
    (void)sender;
    _physicalDisplayOn = NO;
    set_display_power(self.controller, false);
    LOGI("Physical phone display turned OFF (Cmd+O)");
}

- (void)onDisplayPowerOn:(id)sender {
    (void)sender;
    _physicalDisplayOn = YES;
    set_display_power(self.controller, true);
    LOGI("Physical phone display turned ON (Cmd+Shift+O)");
}

- (void)onDisplayPowerToggle:(id)sender {
    (void)sender;
    _physicalDisplayOn = !_physicalDisplayOn;
    set_display_power(self.controller, _physicalDisplayOn);
    LOGI("Physical phone display toggled %s", _physicalDisplayOn ? "ON" : "OFF");
}

- (void)onUnlockClicked:(id)sender {
    (void)sender;
    if (self.controller) {
        sc_tls_macos_unlock_device_async(self.controller);
    }
}

@end

void
ui_macos_configure_window(SDL_Window *window,
                          struct sc_controller *controller,
                          const char *title) {
    if (!window) {
        return;
    }

    SDL_PropertiesID props = SDL_GetWindowProperties(window);
    void *nswindow_ptr = SDL_GetPointerProperty(
        props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
    if (!nswindow_ptr) {
        return;
    }

    NSWindow *win = (__bridge NSWindow *)nswindow_ptr;

    // Remove gray titlebar chrome
    unsigned long mask = win.styleMask;
    unsigned long full_size_mask = 1UL << 15; // NSWindowStyleMaskFullSizeContentView
    if (!(mask & full_size_mask)) {
        win.styleMask = mask | full_size_mask;
    }
    win.titlebarAppearsTransparent = YES;
    win.titleVisibility = NSWindowTitleHidden;

    // Hide default standard window buttons since the floating toolbar provides them
    for (int i = 0; i < 3; ++i) {
        NSButton *btn = [win standardWindowButton:(NSWindowButton)i];
        if (btn) {
            btn.hidden = YES;
        }
    }

    MirrorGuardOverlayController *overlay =
        objc_getAssociatedObject(win, &kOverlayControllerKey);
    if (!overlay) {
        NSString *titleStr = nil;
        if (title && strlen(title) > 0 && strncmp(title, "s-", 2) != 0 && strcmp(title, "scrcpy") != 0) {
            titleStr = [NSString stringWithUTF8String:title];
        } else {
            titleStr = get_default_device_name();
        }
        win.title = titleStr;
        [[NSProcessInfo processInfo] setProcessName:titleStr];

        overlay = [[MirrorGuardOverlayController alloc] initWithWindow:win
                                                            controller:controller
                                                                 title:titleStr];
        objc_setAssociatedObject(win, &kOverlayControllerKey, overlay,
                                 OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    } else {
        overlay.controller = controller;
        [overlay updateLayout];
    }
    s_activeMirrorWindow = win;
    apply_app_icon();
}

void
ui_macos_update_window(SDL_Window *window) {
    if (!window) {
        return;
    }

    SDL_PropertiesID props = SDL_GetWindowProperties(window);
    void *nswindow_ptr = SDL_GetPointerProperty(
        props, SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, NULL);
    if (!nswindow_ptr) {
        return;
    }

    NSWindow *win = (__bridge NSWindow *)nswindow_ptr;
    s_activeMirrorWindow = win;
    MirrorGuardOverlayController *overlay =
        objc_getAssociatedObject(win, &kOverlayControllerKey);
    if (overlay) {
        [overlay updateLayout];
    }
    apply_app_icon();
}

void
ui_macos_apply_app_icon(void) {
    apply_app_icon();
}

void
ui_macos_show_handover_hud(enum handover_tier tier) {
    show_handover_hud(tier, s_activeMirrorWindow);
}
