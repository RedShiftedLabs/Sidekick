#import "ui_menu.h"

void
setup_app_menu(NSString *name, id target) {
    @autoreleasepool {
        NSMenu *mainMenu = [[NSMenu alloc] init];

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

        NSMenuItem *unlockItem = [[NSMenuItem alloc] initWithTitle:@"Unlock Phone with Touch ID (⌘U)"
                                                            action:@selector(onUnlockClicked:)
                                                     keyEquivalent:@""];
        unlockItem.target = target;
        [deviceMenu addItem:unlockItem];
        [deviceMenu addItem:[NSMenuItem separatorItem]];

        NSMenuItem *dispOffItem = [[NSMenuItem alloc] initWithTitle:@"Turn Physical Phone Screen Off (⌘O)"
                                                             action:@selector(onDisplayPowerOff:)
                                                      keyEquivalent:@""];
        dispOffItem.target = target;
        [deviceMenu addItem:dispOffItem];

        NSMenuItem *dispOnItem = [[NSMenuItem alloc] initWithTitle:@"Turn Physical Phone Screen On (⇧⌘O)"
                                                            action:@selector(onDisplayPowerOn:)
                                                     keyEquivalent:@""];
        dispOnItem.target = target;
        [deviceMenu addItem:dispOnItem];

        [deviceMenu addItem:[NSMenuItem separatorItem]];

        NSMenuItem *powerBtnItem = [[NSMenuItem alloc] initWithTitle:@"Press Phone Power Button (⌘P)"
                                                              action:@selector(onPowerClicked:)
                                                       keyEquivalent:@""];
        powerBtnItem.target = target;
        [deviceMenu addItem:powerBtnItem];

        deviceMenuItem.submenu = deviceMenu;
        [mainMenu addItem:deviceMenuItem];

        // Window Menu
        NSMenuItem *windowMenuItem = [[NSMenuItem alloc] init];
        NSMenu *windowMenu = [[NSMenu alloc] initWithTitle:@"Window"];
        [windowMenu addItemWithTitle:@"Minimize" action:@selector(miniaturize:) keyEquivalent:@"m"];
        [windowMenu addItemWithTitle:@"Zoom" action:@selector(zoom:) keyEquivalent:@""];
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
