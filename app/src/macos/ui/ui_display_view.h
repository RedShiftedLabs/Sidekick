#pragma once

#import <AppKit/AppKit.h>
#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>

@class MirrorInputBridge;

@interface MirrorDisplayView : NSView <NSDraggingDestination, NSTextInputClient>

@property (nonatomic, strong, readonly) AVSampleBufferDisplayLayer *sampleBufferLayer;
@property (nonatomic, strong) MirrorInputBridge *inputBridge;
@property (nonatomic, assign) NSSize contentSize;
@property (nonatomic, assign) NSRect contentRect;

- (instancetype)initWithFrame:(NSRect)frameRect;
- (void)enqueuePixelBuffer:(CVPixelBufferRef)pixelBuffer orientation:(int)orientation;
- (void)enqueueSoftwareFrame:(const void *)avframe orientation:(int)orientation;
- (void)updateContentRect:(NSRect)rect;
- (void)updateContentRect:(NSRect)rect orientation:(int)orientation;
- (void)clearDisplay;
- (BOOL)captureScreenshotToPath:(NSString * _Nullable)optionalPath
                   outSavedPath:(NSString * _Nullable * _Nullable)outSavedPath;

@end
