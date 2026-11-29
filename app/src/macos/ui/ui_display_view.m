#import "ui_display_view.h"
#import "ui_input_bridge.h"
#import "ui_spring.h"
#import <CoreImage/CoreImage.h>
#import <QuartzCore/QuartzCore.h>

#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "util/log.h"
#pragma clang diagnostic pop

@interface MirrorDisplayView () {
    NSTrackingArea *_trackingArea;
    NSVisualEffectView *_dropOverlayView;
    NSTextField *_dropOverlayLabel;
    int _currentOrientation;
    CVPixelBufferRef _latestPixelBuffer;
    CIContext *_ciContext;
}
@end

@implementation MirrorDisplayView

- (instancetype)initWithFrame:(NSRect)frameRect {
    self = [super initWithFrame:frameRect];
    if (self) {
        self.wantsLayer = YES;
        self.layer.backgroundColor = [NSColor blackColor].CGColor;
        self.layer.masksToBounds = YES;

        _sampleBufferLayer = [[AVSampleBufferDisplayLayer alloc] init];
        _sampleBufferLayer.videoGravity = AVLayerVideoGravityResizeAspect;
        _sampleBufferLayer.backgroundColor = [NSColor blackColor].CGColor;
        _sampleBufferLayer.frame = self.bounds;
        [self.layer addSublayer:_sampleBufferLayer];

        [self registerForDraggedTypes:@[NSPasteboardTypeFileURL]];
    }
    return self;
}

- (void)dealloc {
    if (_trackingArea) {
        [self removeTrackingArea:_trackingArea];
        _trackingArea = nil;
    }
    if (_sampleBufferLayer) {
        [_sampleBufferLayer flushAndRemoveImage];
        [_sampleBufferLayer removeFromSuperlayer];
        _sampleBufferLayer = nil;
    }
    if (_latestPixelBuffer) {
        CVPixelBufferRelease(_latestPixelBuffer);
        _latestPixelBuffer = NULL;
    }
}

- (void)updateTrackingAreas {
    [super updateTrackingAreas];
    if (_trackingArea) {
        [self removeTrackingArea:_trackingArea];
    }
    _trackingArea = [[NSTrackingArea alloc] initWithRect:self.bounds
                                                 options:(NSTrackingMouseMoved |
                                                          NSTrackingActiveAlways |
                                                          NSTrackingInVisibleRect)
                                                   owner:self
                                                userInfo:nil];
    [self addTrackingArea:_trackingArea];
}

- (void)applySampleBufferLayerLayout {
    NSRect targetRect = NSIsEmptyRect(_contentRect) ? self.bounds : _contentRect;
    BOOL swapAxes = ((_currentOrientation & 1) != 0);
    NSSize layerSize = swapAxes
        ? NSMakeSize(targetRect.size.height, targetRect.size.width)
        : targetRect.size;

    CATransform3D transform = CATransform3DIdentity;
    if (_currentOrientation & 4) {
        transform = CATransform3DScale(transform, -1.0, 1.0, 1.0);
    }
    CGFloat angle = 0.0;
    switch (_currentOrientation & 3) {
        case 1: // SC_ORIENTATION_90 (90 deg CW)
            angle = -M_PI / 2.0;
            break;
        case 2: // SC_ORIENTATION_180
            angle = M_PI;
            break;
        case 3: // SC_ORIENTATION_270 (270 deg CW = 90 deg CCW)
            angle = M_PI / 2.0;
            break;
        default:
            angle = 0.0;
            break;
    }
    if (angle != 0.0) {
        transform = CATransform3DConcat(transform, CATransform3DMakeRotation(angle, 0.0, 0.0, 1.0));
    }

    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _sampleBufferLayer.transform = transform;
    _sampleBufferLayer.bounds = NSMakeRect(0, 0, layerSize.width, layerSize.height);
    _sampleBufferLayer.position = CGPointMake(NSMidX(targetRect), NSMidY(targetRect));
    [CATransaction commit];
}

- (void)layout {
    [super layout];
    [self applySampleBufferLayerLayout];
    if (_dropOverlayView) {
        _dropOverlayView.frame = self.bounds;
        CGFloat pillW = MIN(self.bounds.size.width - 32.0, 220.0);
        _dropOverlayLabel.frame = NSMakeRect((self.bounds.size.width - pillW) * 0.5,
                                             (self.bounds.size.height - 32.0) * 0.5,
                                             pillW, 32.0);
    }
}

- (void)updateContentRect:(NSRect)rect orientation:(int)orientation {
    _contentRect = rect;
    if (orientation >= 0) {
        _currentOrientation = (orientation <= 7) ? orientation : 0;
    }
    [self applySampleBufferLayerLayout];
}

- (void)updateContentRect:(NSRect)rect {
    [self updateContentRect:rect orientation:-1];
}

- (void)enqueuePixelBuffer:(CVPixelBufferRef)pixelBuffer orientation:(int)orientation {
    if (!pixelBuffer || !_sampleBufferLayer) {
        return;
    }

    CMSampleTimingInfo timing = {
        .duration = kCMTimeInvalid,
        .presentationTimeStamp = kCMTimeInvalid,
        .decodeTimeStamp = kCMTimeInvalid,
    };

    CMVideoFormatDescriptionRef formatDesc = NULL;
    OSStatus status = CMVideoFormatDescriptionCreateForImageBuffer(
        kCFAllocatorDefault,
        pixelBuffer,
        &formatDesc
    );
    if (status != noErr || !formatDesc) {
        return;
    }

    CMSampleBufferRef sampleBuffer = NULL;
    status = CMSampleBufferCreateForImageBuffer(
        kCFAllocatorDefault,
        pixelBuffer,
        true,
        NULL,
        NULL,
        formatDesc,
        &timing,
        &sampleBuffer
    );
    CFRelease(formatDesc);

    if (status != noErr || !sampleBuffer) {
        return;
    }

    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, YES);
    if (attachments && CFArrayGetCount(attachments) > 0) {
        CFMutableDictionaryRef dict = (CFMutableDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFDictionarySetValue(dict, kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue);
    }

    if (_sampleBufferLayer.status == AVQueuedSampleBufferRenderingStatusFailed) {
        [_sampleBufferLayer flushAndRemoveImage];
    }

    int clampedOrientation = (orientation >= 0 && orientation <= 7) ? orientation : 0;
    if (_currentOrientation != clampedOrientation) {
        _currentOrientation = clampedOrientation;
    }
    [self applySampleBufferLayerLayout];

    if (_latestPixelBuffer) {
        CVPixelBufferRelease(_latestPixelBuffer);
        _latestPixelBuffer = NULL;
    }
    _latestPixelBuffer = CVPixelBufferRetain(pixelBuffer);

    [_sampleBufferLayer enqueueSampleBuffer:sampleBuffer];
    CFRelease(sampleBuffer);
}

- (void)enqueueSoftwareFrame:(const void *)avframe orientation:(int)orientation {
    if (!avframe) {
        return;
    }

    const AVFrame *frame = (const AVFrame *)avframe;
    int width = frame->width;
    int height = frame->height;
    if (width <= 0 || height <= 0) {
        return;
    }

    NSDictionary *pixelAttributes = @{
        (NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{}
    };

    CVPixelBufferRef pixelBuffer = NULL;
    CVReturn cvRet = CVPixelBufferCreate(
        kCFAllocatorDefault,
        width,
        height,
        kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
        (__bridge CFDictionaryRef)pixelAttributes,
        &pixelBuffer
    );

    if (cvRet == kCVReturnSuccess && pixelBuffer) {
        CVBufferSetAttachment(pixelBuffer, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2, kCVAttachmentMode_ShouldPropagate);
        CVBufferSetAttachment(pixelBuffer, kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_709_2, kCVAttachmentMode_ShouldPropagate);
        CVBufferSetAttachment(pixelBuffer, kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_ITU_R_709_2, kCVAttachmentMode_ShouldPropagate);

        CVPixelBufferLockBaseAddress(pixelBuffer, 0);

        void *yDest = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 0);
        size_t yDestStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 0);

        void *uvDest = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 1);
        size_t uvDestStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 1);

        if (frame->format == AV_PIX_FMT_NV12) {
            const uint8_t *ySrc = frame->data[0];
            int ySrcStride = frame->linesize[0];
            const uint8_t *uvSrc = frame->data[1];
            int uvSrcStride = frame->linesize[1];

            for (int r = 0; r < height; ++r) {
                memcpy((uint8_t *)yDest + r * yDestStride, ySrc + r * ySrcStride, width);
            }
            int uvHeight = (height + 1) / 2;
            for (int r = 0; r < uvHeight; ++r) {
                memcpy((uint8_t *)uvDest + r * uvDestStride, uvSrc + r * uvSrcStride, width);
            }
        } else if (frame->format == AV_PIX_FMT_YUV420P || frame->format == AV_PIX_FMT_YUVJ420P) {
            const uint8_t *ySrc = frame->data[0];
            int ySrcStride = frame->linesize[0];
            const uint8_t *uSrc = frame->data[1];
            int uSrcStride = frame->linesize[1];
            const uint8_t *vSrc = frame->data[2];
            int vSrcStride = frame->linesize[2];

            for (int r = 0; r < height; ++r) {
                memcpy((uint8_t *)yDest + r * yDestStride, ySrc + r * ySrcStride, width);
            }
            int uvHeight = (height + 1) / 2;
            int uvWidth = (width + 1) / 2;
            for (int r = 0; r < uvHeight; ++r) {
                const uint8_t *uRow = uSrc + r * uSrcStride;
                const uint8_t *vRow = vSrc + r * vSrcStride;
                uint8_t *dstRow = (uint8_t *)uvDest + r * uvDestStride;
                for (int c = 0; c < uvWidth; ++c) {
                    dstRow[2 * c] = uRow[c];
                    dstRow[2 * c + 1] = vRow[c];
                }
            }
        }

        CVPixelBufferUnlockBaseAddress(pixelBuffer, 0);

        [self enqueuePixelBuffer:pixelBuffer orientation:orientation];
        CVPixelBufferRelease(pixelBuffer);
    }
}

- (void)clearDisplay {
    if (_sampleBufferLayer) {
        [_sampleBufferLayer flushAndRemoveImage];
    }
    if (_latestPixelBuffer) {
        CVPixelBufferRelease(_latestPixelBuffer);
        _latestPixelBuffer = NULL;
    }
    self.layer.contents = nil;
}

- (BOOL)captureScreenshotToPath:(NSString * _Nullable)optionalPath
                   outSavedPath:(NSString * _Nullable * _Nullable)outSavedPath {
    NSData *pngData = nil;
    NSImage *clipboardImage = nil;

    if (_latestPixelBuffer) {
        if (!_ciContext) {
            _ciContext = [CIContext contextWithOptions:nil];
        }
        CIImage *ciImage = [CIImage imageWithCVPixelBuffer:_latestPixelBuffer];
        if (ciImage && (_currentOrientation & 7) != 0) {
            static const CGImagePropertyOrientation kExifMap[8] = {
                kCGImagePropertyOrientationUp,
                kCGImagePropertyOrientationRight,
                kCGImagePropertyOrientationDown,
                kCGImagePropertyOrientationLeft,
                kCGImagePropertyOrientationUpMirrored,
                kCGImagePropertyOrientationRightMirrored,
                kCGImagePropertyOrientationDownMirrored,
                kCGImagePropertyOrientationLeftMirrored,
            };
            ciImage = [ciImage imageByApplyingOrientation:kExifMap[_currentOrientation & 7]];
        }
        if (ciImage) {
            CGImageRef cgImg = [_ciContext createCGImage:ciImage fromRect:ciImage.extent];
            if (cgImg) {
                NSBitmapImageRep *rep = [[NSBitmapImageRep alloc] initWithCGImage:cgImg];
                pngData = [rep representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
                clipboardImage = [[NSImage alloc] initWithCGImage:cgImg size:NSMakeSize(CGImageGetWidth(cgImg), CGImageGetHeight(cgImg))];
                CGImageRelease(cgImg);
            }
        }
    }

    if (!pngData) {
        NSBitmapImageRep *rep = [self bitmapImageRepForCachingDisplayInRect:self.bounds];
        if (rep) {
            [self cacheDisplayInRect:self.bounds toBitmapImageRep:rep];
            pngData = [rep representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
            clipboardImage = [[NSImage alloc] initWithData:pngData];
        }
    }

    if (!pngData) {
        return NO;
    }

    NSString *targetPath = optionalPath;
    if (targetPath.length == 0) {
        NSArray<NSString *> *pics = NSSearchPathForDirectoriesInDomains(NSPicturesDirectory, NSUserDomainMask, YES);
        NSString *baseDir = pics.firstObject ?: [NSHomeDirectory() stringByAppendingPathComponent:@"Pictures"];
        NSString *sidekickDir = [baseDir stringByAppendingPathComponent:@"Sidekick"];
        [[NSFileManager defaultManager] createDirectoryAtPath:sidekickDir
                                  withIntermediateDirectories:YES
                                                   attributes:nil
                                                        error:nil];
        NSDateFormatter *fmt = [[NSDateFormatter alloc] init];
        fmt.dateFormat = @"yyyy-MM-dd_HH-mm-ss";
        NSString *filename = [NSString stringWithFormat:@"Sidekick_%@.png", [fmt stringFromDate:[NSDate date]]];
        targetPath = [sidekickDir stringByAppendingPathComponent:filename];
    } else {
        NSString *parentDir = [targetPath stringByDeletingLastPathComponent];
        if (parentDir.length > 0) {
            [[NSFileManager defaultManager] createDirectoryAtPath:parentDir
                                      withIntermediateDirectories:YES
                                                       attributes:nil
                                                            error:nil];
        }
    }

    NSError *writeErr = nil;
    if (![pngData writeToFile:targetPath options:NSDataWritingAtomic error:&writeErr]) {
        LOGE("Failed to write screenshot to %s: %s",
             targetPath.UTF8String,
             writeErr.localizedDescription.UTF8String ?: "unknown error");
        return NO;
    }

    if (clipboardImage) {
        NSPasteboard *pb = [NSPasteboard generalPasteboard];
        [pb clearContents];
        [pb writeObjects:@[clipboardImage]];
    }

    if (outSavedPath) {
        *outSavedPath = targetPath;
    }
    LOGI("Saved Retina screenshot to %s (and copied to Clipboard)", targetPath.UTF8String);
    return YES;
}

#pragma mark - First Responder & Event Handling

- (BOOL)acceptsFirstResponder {
    return YES;
}

- (BOOL)canBecomeKeyView {
    return YES;
}

- (BOOL)acceptsFirstMouse:(NSEvent *)event {
    (void)event;
    return YES;
}

- (void)mouseDown:(NSEvent *)event {
    [self.window makeFirstResponder:self];
    if ((event.modifierFlags & NSEventModifierFlagOption) != 0) {
        [self.window performWindowDragWithEvent:event];
        return;
    }
    if (_inputBridge) {
        [_inputBridge processMouseDown:event];
    }
}

- (void)mouseUp:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processMouseUp:event];
    }
}

- (void)mouseMoved:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processMouseMoved:event];
    }
}

- (void)mouseDragged:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processMouseDragged:event];
    }
}

- (void)rightMouseDown:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processRightMouseDown:event];
    }
}

- (void)rightMouseUp:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processRightMouseUp:event];
    }
}

- (void)rightMouseDragged:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processRightMouseDragged:event];
    }
}

- (void)otherMouseDown:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processOtherMouseDown:event];
    }
}

- (void)otherMouseUp:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processOtherMouseUp:event];
    }
}

- (void)otherMouseDragged:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processOtherMouseDragged:event];
    }
}

- (void)scrollWheel:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processScrollWheel:event];
    }
}

- (void)magnifyWithEvent:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processMagnify:event];
    }
}

- (void)rotateWithEvent:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processRotate:event];
    }
}

- (void)keyDown:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processKeyDown:event];
    }
    NSEventModifierFlags shortcutMods = NSEventModifierFlagCommand | NSEventModifierFlagControl;
    if ((event.modifierFlags & shortcutMods) == 0) {
        [self interpretKeyEvents:@[event]];
    }
}

- (void)doCommandBySelector:(SEL)selector {
    (void)selector;
}

- (void)keyUp:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processKeyUp:event];
    }
}

- (void)flagsChanged:(NSEvent *)event {
    if (_inputBridge) {
        [_inputBridge processFlagsChanged:event];
    }
}

#pragma mark - Drag and Drop

- (NSString *)badgeTitleForDraggingInfo:(id<NSDraggingInfo>)sender {
    NSPasteboard *pboard = [sender draggingPasteboard];
    NSArray<NSURL *> *urls = [pboard readObjectsForClasses:@[[NSURL class]] options:nil];
    if (urls.count == 0) {
        return @"Drop to send to Phone";
    }
    BOOL hasApk = NO;
    BOOL hasDir = NO;
    for (NSURL *url in urls) {
        if (!url.isFileURL) {
            continue;
        }
        if ([[url.pathExtension lowercaseString] isEqualToString:@"apk"]) {
            hasApk = YES;
        }
        NSNumber *isDir = nil;
        [url getResourceValue:&isDir forKey:NSURLIsDirectoryKey error:nil];
        if (isDir.boolValue) {
            hasDir = YES;
        }
    }
    if (hasApk) {
        return (urls.count > 1)
                   ? [NSString stringWithFormat:@"Install %lu APKs on Phone", (unsigned long)urls.count]
                   : @"Install APK on Phone";
    }
    if (hasDir) {
        return @"Push Folder to Downloads";
    }
    if (urls.count > 1) {
        return [NSString stringWithFormat:@"Send %lu Files to Phone", (unsigned long)urls.count];
    }
    NSString *name = urls.firstObject.lastPathComponent ?: @"File";
    return [NSString stringWithFormat:@"Send %@ to Phone", name];
}

- (void)setDropHighlightVisible:(BOOL)visible badgeText:(NSString *)badgeText {
    if (visible && !_dropOverlayView) {
        _dropOverlayView = [[NSVisualEffectView alloc] initWithFrame:self.bounds];
        _dropOverlayView.material = sc_prefers_reduced_transparency()
                                        ? NSVisualEffectMaterialWindowBackground
                                        : NSVisualEffectMaterialHUDWindow;
        _dropOverlayView.blendingMode = NSVisualEffectBlendingModeWithinWindow;
        _dropOverlayView.state = NSVisualEffectStateActive;
        _dropOverlayView.wantsLayer = YES;
        _dropOverlayView.layer.borderColor = [NSColor colorWithRed:0.35 green:0.68 blue:1.0 alpha:0.9].CGColor;
        _dropOverlayView.layer.borderWidth = 2.5;
        _dropOverlayView.layer.cornerRadius = 24.0;
        _dropOverlayView.layer.cornerCurve = kCACornerCurveContinuous;
        _dropOverlayView.layer.opacity = 0.0f;

        _dropOverlayLabel = [NSTextField labelWithString:@"Drop to send to Phone"];
        _dropOverlayLabel.font = [NSFont systemFontOfSize:13.5 weight:NSFontWeightSemibold];
        _dropOverlayLabel.textColor = [NSColor whiteColor];
        _dropOverlayLabel.alignment = NSTextAlignmentCenter;
        _dropOverlayLabel.lineBreakMode = NSLineBreakByTruncatingMiddle;
        _dropOverlayLabel.wantsLayer = YES;
        _dropOverlayLabel.layer.backgroundColor = [NSColor colorWithWhite:0.08 alpha:0.78].CGColor;
        _dropOverlayLabel.layer.cornerRadius = 12.0;
        _dropOverlayLabel.layer.cornerCurve = kCACornerCurveContinuous;
        _dropOverlayLabel.layer.masksToBounds = YES;
        [_dropOverlayView addSubview:_dropOverlayLabel];

        [self addSubview:_dropOverlayView positioned:NSWindowAbove relativeTo:nil];
        [self layout];
    }
    if (!_dropOverlayView) {
        return;
    }
    if (badgeText.length > 0) {
        _dropOverlayLabel.stringValue = badgeText;
    }
    _dropOverlayView.hidden = NO;
    sc_spring_animate_layer(_dropOverlayView.layer, @"opacity", @(visible ? 1.0 : 0.0), ScSpringPresetDefault, ^(BOOL finished) {
        (void)finished;
        if (!visible && self->_dropOverlayView.layer.opacity < 0.01f) {
            self->_dropOverlayView.hidden = YES;
        }
    });
    sc_spring_animate_layer(_dropOverlayLabel.layer, @"transform.scale", @(visible ? 1.0 : 0.92), ScSpringPresetDefault, nil);
}

- (NSDragOperation)draggingEntered:(id<NSDraggingInfo>)sender {
    NSPasteboard *pboard = [sender draggingPasteboard];
    if ([[pboard types] containsObject:NSPasteboardTypeFileURL]) {
        NSString *badge = [self badgeTitleForDraggingInfo:sender];
        [self setDropHighlightVisible:YES badgeText:badge];
        return NSDragOperationCopy;
    }
    return NSDragOperationNone;
}

- (void)draggingExited:(id<NSDraggingInfo>)sender {
    (void)sender;
    [self setDropHighlightVisible:NO badgeText:nil];
}

- (void)draggingEnded:(id<NSDraggingInfo>)sender {
    (void)sender;
    [self setDropHighlightVisible:NO badgeText:nil];
}

- (BOOL)performDragOperation:(id<NSDraggingInfo>)sender {
    [self setDropHighlightVisible:NO badgeText:nil];
    if (_inputBridge) {
        return [_inputBridge processDragOperation:sender];
    }
    return NO;
}

#pragma mark - NSTextInputClient

- (void)insertText:(id)string replacementRange:(NSRange)replacementRange {
    (void)replacementRange;
    if (_inputBridge) {
        NSString *text = [string isKindOfClass:[NSAttributedString class]] ? [(NSAttributedString *)string string] : string;
        [_inputBridge processTextInput:text];
    }
}

- (void)setMarkedText:(id)string selectedRange:(NSRange)selectedRange replacementRange:(NSRange)replacementRange {
    (void)string;
    (void)selectedRange;
    (void)replacementRange;
}

- (void)unmarkText {}

- (NSRange)selectedRange {
    return NSMakeRange(NSNotFound, 0);
}

- (NSRange)markedRange {
    return NSMakeRange(NSNotFound, 0);
}

- (BOOL)hasMarkedText {
    return NO;
}

- (nullable NSAttributedString *)attributedSubstringForProposedRange:(NSRange)range actualRange:(nullable NSRangePointer)actualRange {
    (void)range;
    (void)actualRange;
    return nil;
}

- (NSArray<NSAttributedStringKey> *)validAttributesForMarkedText {
    return @[];
}

- (NSRect)firstRectForCharacterRange:(NSRange)range actualRange:(nullable NSRangePointer)actualRange {
    (void)range;
    (void)actualRange;
    return NSZeroRect;
}

- (NSUInteger)characterIndexForPoint:(NSPoint)point {
    (void)point;
    return 0;
}

@end
