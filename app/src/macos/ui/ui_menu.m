#import "ui_menu.h"
#import <objc/message.h>

@interface MirrorMainMenu : NSMenu
@property (nonatomic, weak) NSMenuItem *volumeUpItem;
@end

@implementation MirrorMainMenu

- (BOOL)performKeyEquivalent:(NSEvent *)event {
    if ([super performKeyEquivalent:event]) {
        return YES;
    }
    if (event.type == NSEventTypeKeyDown) {
        NSEventModifierFlags mods = event.modifierFlags & NSEventModifierFlagDeviceIndependentFlagsMask;
        NSEventModifierFlags baseMods = mods & (NSEventModifierFlagCommand | NSEventModifierFlagOption | NSEventModifierFlagControl);
        if (baseMods == NSEventModifierFlagCommand) {
            NSString *chars = event.charactersIgnoringModifiers;
            NSString *charsMod = event.characters;
            if ([chars isEqualToString:@"="] || [chars isEqualToString:@"+"] ||
                [charsMod isEqualToString:@"="] || [charsMod isEqualToString:@"+"]) {
                NSMenuItem *item = self.volumeUpItem;
                if (item && item.enabled && item.target && item.action) {
                    ((void (*)(id, SEL, id))objc_msgSend)(item.target, item.action, item);
                    return YES;
                }
            }
        }
    }
    return NO;
}

@end

static NSMenuItem *
make_menu_item(NSString *title, SEL action, NSString *key, NSEventModifierFlags mods, id target) {
    NSMenuItem *item = [[NSMenuItem alloc] initWithTitle:title action:action keyEquivalent:key ?: @""];
    item.keyEquivalentModifierMask = mods;
    item.target = target;
    return item;
}

void
setup_app_menu(NSString *name, id target) {
    @autoreleasepool {
        MirrorMainMenu *mainMenu = [[MirrorMainMenu alloc] init];

        NSMenuItem *appMenuItem = [[NSMenuItem alloc] init];
        NSMenu *appMenu = [[NSMenu alloc] initWithTitle:name];

        [appMenu addItemWithTitle:[NSString stringWithFormat:@"About %@", name]
                           action:@selector(orderFrontStandardAboutPanel:)
                    keyEquivalent:@""];
        [appMenu addItem:[NSMenuItem separatorItem]];
        [appMenu addItemWithTitle:[NSString stringWithFormat:@"Hide %@", name]
                           action:@selector(hide:)
                    keyEquivalent:@"h"];

        NSMenuItem *hideOthers = [[NSMenuItem alloc] initWithTitle:@"Hide Others"
                                                            action:@selector(hideOtherApplications:)
                                                     keyEquivalent:@"h"];
        hideOthers.keyEquivalentModifierMask = NSEventModifierFlagCommand | NSEventModifierFlagOption;
        [appMenu addItem:hideOthers];

        [appMenu addItemWithTitle:@"Show All"
                           action:@selector(unhideAllApplications:)
                    keyEquivalent:@""];
        [appMenu addItem:[NSMenuItem separatorItem]];

        [appMenu addItemWithTitle:[NSString stringWithFormat:@"Quit %@", name]
                           action:@selector(terminate:)
                    keyEquivalent:@"q"];

        appMenuItem.submenu = appMenu;
        [mainMenu addItem:appMenuItem];

        // Device Menu
        NSMenuItem *deviceMenuItem = [[NSMenuItem alloc] init];
        NSMenu *deviceMenu = [[NSMenu alloc] initWithTitle:@"Device"];

        NSEventModifierFlags cmd = NSEventModifierFlagCommand;
        NSEventModifierFlags cmdShift = NSEventModifierFlagCommand | NSEventModifierFlagShift;

        // Navigation
        [deviceMenu addItem:make_menu_item(@"Back", @selector(onBackClicked:), @"[", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Home", @selector(onHomeClicked:), @"h", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"App Switcher", @selector(onAppSwitchClicked:), @"a", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"Switch to Last App", @selector(onLastAppClicked:), @"\\", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"App Launcher…", @selector(onAppSearchClicked:), @"k", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Notification Shade", @selector(onExpandNotificationsClicked:), @"n", cmdShift, target)];
        [deviceMenu addItem:[NSMenuItem separatorItem]];

        // Device & Display
        [deviceMenu addItem:make_menu_item(@"Unlock Phone with Touch ID", @selector(onUnlockClicked:), @"u", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Turn Physical Phone Screen Off", @selector(onDisplayPowerOff:), @"o", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Turn Physical Phone Screen On", @selector(onDisplayPowerOn:), @"o", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"Rotate Screen", @selector(onRotateClicked:), @"r", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Press Phone Power Button", @selector(onPowerClicked:), @"p", cmd, target)];
        [deviceMenu addItem:[NSMenuItem separatorItem]];

        // Media & Capture
        NSEventModifierFlags optCmd = NSEventModifierFlagCommand | NSEventModifierFlagOption;
        [deviceMenu addItem:make_menu_item(@"Phone Files…", @selector(onPhoneFilesClicked:), @"f", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"Take Screenshot", @selector(onScreenshotClicked:), @"s", cmd, target)];
        [deviceMenu addItem:make_menu_item(@"Record Screen", @selector(onRecordToggleClicked:), @"r", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"Mute / Unmute Audio", @selector(onMuteToggleClicked:), @"m", optCmd, target)];
        [deviceMenu addItem:make_menu_item(@"Floating PiP", @selector(onPiPToggleClicked:), @"p", cmdShift, target)];
        [deviceMenu addItem:make_menu_item(@"Live Telemetry", @selector(onTelemetryToggleClicked:), @"i", optCmd, target)];
        NSMenuItem *volUpItem = make_menu_item(@"Volume Up", @selector(onVolumeUpClicked:), @"+", cmd, target);
        [deviceMenu addItem:volUpItem];
        mainMenu.volumeUpItem = volUpItem;
        [deviceMenu addItem:make_menu_item(@"Volume Down", @selector(onVolumeDownClicked:), @"-", cmd, target)];

        deviceMenuItem.submenu = deviceMenu;
        [mainMenu addItem:deviceMenuItem];

        // Window Menu (supports standard macOS shortcuts: Cmd+W, Cmd+M, Cmd+Ctrl+F)
        NSMenuItem *windowMenuItem = [[NSMenuItem alloc] init];
        NSMenu *windowMenu = [[NSMenu alloc] initWithTitle:@"Window"];

        NSMenuItem *closeItem = [[NSMenuItem alloc] initWithTitle:@"Close Window"
                                                           action:@selector(performClose:)
                                                    keyEquivalent:@"w"];
        closeItem.target = target;
        [windowMenu addItem:closeItem];

        NSMenuItem *minItem = [[NSMenuItem alloc] initWithTitle:@"Minimize"
                                                         action:@selector(miniaturize:)
                                                  keyEquivalent:@"m"];
        minItem.target = target;
        [windowMenu addItem:minItem];

        NSMenuItem *fsItem = [[NSMenuItem alloc] initWithTitle:@"Toggle Full Screen"
                                                        action:@selector(toggleFullScreen:)
                                                 keyEquivalent:@"f"];
        fsItem.keyEquivalentModifierMask = NSEventModifierFlagCommand | NSEventModifierFlagControl;
        fsItem.target = target;
        [windowMenu addItem:fsItem];

        [windowMenu addItem:[NSMenuItem separatorItem]];
        NSMenuItem *zoomItem = [[NSMenuItem alloc] initWithTitle:@"Zoom"
                                                          action:@selector(zoom:)
                                                   keyEquivalent:@""];
        zoomItem.target = target;
        [windowMenu addItem:zoomItem];
        windowMenuItem.submenu = windowMenu;
        [mainMenu addItem:windowMenuItem];

        [NSApp setMainMenu:mainMenu];
    }
}

void
apply_app_icon(void) {
    @autoreleasepool {
        NSString *iconPath = [[NSBundle mainBundle] pathForResource:@"MacOSside" ofType:@"icns"];
        if (!iconPath) {
            iconPath = [[NSBundle mainBundle] pathForResource:@"AppIcon" ofType:@"icns"];
        }
        if (!iconPath) {
            NSString *bundlePath = [[NSBundle mainBundle] bundlePath];
            NSString *directPath = [bundlePath stringByAppendingPathComponent:@"Contents/Resources/MacOSside.icns"];
            if ([[NSFileManager defaultManager] fileExistsAtPath:directPath]) {
                iconPath = directPath;
            } else {
                directPath = [bundlePath stringByAppendingPathComponent:@"Contents/Resources/AppIcon.icns"];
                if ([[NSFileManager defaultManager] fileExistsAtPath:directPath]) {
                    iconPath = directPath;
                } else {
                    NSString *cwdIcon = @"app/data/MacOSside.icns";
                    if ([[NSFileManager defaultManager] fileExistsAtPath:cwdIcon]) {
                        iconPath = cwdIcon;
                    } else {
                        cwdIcon = @"app/data/AppIcon.icns";
                        if ([[NSFileManager defaultManager] fileExistsAtPath:cwdIcon]) {
                            iconPath = cwdIcon;
                        }
                    }
                }
            }
        }
        if (iconPath) {
            NSImage *appIcon = [[NSImage alloc] initWithContentsOfFile:iconPath];
            if (appIcon) {
                [NSApp setApplicationIconImage:appIcon];
            }
        }
    }
}
