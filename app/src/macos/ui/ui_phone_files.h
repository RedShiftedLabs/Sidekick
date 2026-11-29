#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __OBJC__
#import <AppKit/AppKit.h>

struct sc_controller;

@interface MirrorPhoneFilesPopoverController : NSObject

@property (nonatomic, assign) struct sc_controller *controller;

- (instancetype)initWithController:(struct sc_controller *)controller;
- (void)togglePopoverRelativeToView:(NSView *)anchorView;
- (void)refreshCurrentFolder;
- (void)close;
- (void)detachController;

@end
#endif

typedef void (*sc_pull_completion_cb)(bool ok, void *ctx);

void
ui_macos_on_file_list_received(uint32_t request_id, const char *json);

void
ui_macos_on_file_thumb_received(uint32_t request_id,
                                const uint8_t *data,
                                uint32_t size);

bool
ui_macos_take_pending_pull(uint32_t transfer_id,
                           char *out_dest_path,
                           size_t out_dest_size,
                           sc_pull_completion_cb *out_cb,
                           void **out_ctx);

bool
ui_macos_cancel_pending_pull(uint32_t transfer_id);
