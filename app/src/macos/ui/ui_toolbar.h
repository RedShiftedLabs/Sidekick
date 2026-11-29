#pragma once

#import <AppKit/AppKit.h>

@interface MirrorGuardDraggableToolbar : NSVisualEffectView
@end

@interface MirrorGuardToolbarController : NSObject

@property (nonatomic, weak) NSWindow *window;
@property (nonatomic, copy) NSString *deviceTitle;

@property (nonatomic, strong, readonly) MirrorGuardDraggableToolbar *toolbar;
@property (nonatomic, strong, readonly) NSView *topTrackingView;

@property (nonatomic, assign, readonly) BOOL isMuted;
@property (nonatomic, assign, readonly) BOOL isRecording;
@property (nonatomic, assign, readonly) BOOL isPiP;

@property (nonatomic, copy) void (^onClose)(void);
@property (nonatomic, copy) void (^onMinimize)(void);
@property (nonatomic, copy) void (^onZoom)(void);
@property (nonatomic, copy) void (^onDisplayPowerToggle)(void);
@property (nonatomic, copy) void (^onUnlock)(void);
@property (nonatomic, copy) void (^onBack)(void);
@property (nonatomic, copy) void (^onHome)(void);
@property (nonatomic, copy) void (^onAppSwitch)(void);
@property (nonatomic, copy) void (^onMuteToggle)(void);
@property (nonatomic, copy) void (^onScreenshot)(void);
@property (nonatomic, copy) void (^onRecordToggle)(void);
@property (nonatomic, copy) void (^onPiPToggle)(void);
@property (nonatomic, copy) void (^onAppLauncher)(void);

- (instancetype)initWithWindow:(NSWindow *)window
                   deviceTitle:(NSString *)deviceTitle;

- (void)updateLayoutWithBounds:(NSRect)bounds;
- (void)showToolbarAnimated;
- (void)hideToolbarAnimated;
- (void)invalidateTimer;

- (void)setMuted:(BOOL)muted;
- (void)setRecording:(BOOL)recording;
- (void)setPiP:(BOOL)pip;

@end
