#import "ui_phone_files.h"
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#include <stdatomic.h>
#include <string.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "controller.h"
#include "control_msg.h"
#pragma clang diagnostic pop

#include "util/log.h"

@interface MirrorPendingPull : NSObject
@property (nonatomic, copy) NSString *destPath;
@property (nonatomic, copy) void (^completion)(BOOL ok);
@end

@implementation MirrorPendingPull
@end

static NSMutableDictionary<NSNumber *, MirrorPendingPull *> *s_pendingPulls = nil;
static __weak MirrorPhoneFilesPopoverController *s_activePopover = nil;
static atomic_uint_fast32_t s_nextRequestId = 1;
static atomic_uint_fast32_t s_nextPromiseTransferId = 0x80000001u;
static atomic_uint_fast32_t s_nextDownloadTransferId = 0x40000001u;

static void ensure_pending_pulls_init(void) {
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        s_pendingPulls = [NSMutableDictionary dictionary];
    });
}

static void pending_pull_trampoline(bool ok, void *ctx) {
    if (!ctx) {
        return;
    }
    void (^block)(BOOL) = (__bridge_transfer void (^)(BOOL))ctx;
    block(ok ? YES : NO);
}

static void register_pending_pull(uint32_t transferId, NSString *destPath, void (^completion)(BOOL ok)) {
    ensure_pending_pulls_init();
    MirrorPendingPull *entry = [[MirrorPendingPull alloc] init];
    entry.destPath = destPath;
    entry.completion = completion;
    @synchronized (s_pendingPulls) {
        s_pendingPulls[@(transferId)] = entry;
    }
}

bool
ui_macos_take_pending_pull(uint32_t transfer_id,
                           char *out_dest_path,
                           size_t out_dest_size,
                           sc_pull_completion_cb *out_cb,
                           void **out_ctx) {
    ensure_pending_pulls_init();
    MirrorPendingPull *entry = nil;
    @synchronized (s_pendingPulls) {
        NSNumber *key = @(transfer_id);
        entry = s_pendingPulls[key];
        if (entry) {
            [s_pendingPulls removeObjectForKey:key];
        }
    }
    if (!entry || entry.destPath.length == 0) {
        return false;
    }
    const char *utf8 = [entry.destPath UTF8String];
    if (!utf8 || strlen(utf8) >= out_dest_size) {
        if (entry.completion) {
            entry.completion(NO);
        }
        return false;
    }
    strncpy(out_dest_path, utf8, out_dest_size - 1);
    out_dest_path[out_dest_size - 1] = '\0';
    if (out_cb && out_ctx) {
        *out_cb = pending_pull_trampoline;
        *out_ctx = (void *)CFBridgingRetain([entry.completion copy]);
    }
    return true;
}

@interface MirrorPhoneFileEntry : NSObject
@property (nonatomic, copy) NSString *name;
@property (nonatomic, copy) NSString *path;
@property (nonatomic, assign) int64_t size;
@property (nonatomic, assign) int64_t mtime;
@end

@implementation MirrorPhoneFileEntry
@end

@interface MirrorPhoneFilesPopoverController () <NSTableViewDataSource, NSTableViewDelegate, NSFilePromiseProviderDelegate>
@property (nonatomic, strong) NSPopover *popover;
@property (nonatomic, strong) NSSegmentedControl *folderSegment;
@property (nonatomic, strong) NSTableView *tableView;
@property (nonatomic, strong) NSTextField *statusLabel;
@property (nonatomic, strong) NSArray<MirrorPhoneFileEntry *> *files;
@property (nonatomic, strong) NSOperationQueue *promiseQueue;
@property (nonatomic, assign) uint32_t latestRequestId;
@end

@implementation MirrorPhoneFilesPopoverController

- (instancetype)initWithController:(struct sc_controller *)controller {
    self = [super init];
    if (self) {
        _controller = controller;
        _files = @[];
        _promiseQueue = [[NSOperationQueue alloc] init];
        _promiseQueue.maxConcurrentOperationCount = 2;
        _promiseQueue.qualityOfService = NSQualityOfServiceUserInitiated;
    }
    return self;
}

- (void)ensurePopoverBuilt {
    if (_popover) {
        return;
    }

    NSViewController *vc = [[NSViewController alloc] init];
    NSRect frame = NSMakeRect(0, 0, 340, 420);
    NSView *root = [[NSView alloc] initWithFrame:frame];

    // Header: Segmented folder selector + Refresh button
    _folderSegment = [NSSegmentedControl segmentedControlWithLabels:@[@"Recent", @"Downloads", @"Camera", @"Shots"]
                                                       trackingMode:NSSegmentSwitchTrackingSelectOne
                                                             target:self
                                                             action:@selector(onFolderChanged:)];
    _folderSegment.selectedSegment = 0;
    _folderSegment.frame = NSMakeRect(12, frame.size.height - 38, 282, 24);
    [root addSubview:_folderSegment];

    NSButton *refreshBtn = [NSButton buttonWithTitle:@"↻" target:self action:@selector(onRefreshClicked:)];
    refreshBtn.bezelStyle = NSBezelStyleRounded;
    refreshBtn.frame = NSMakeRect(300, frame.size.height - 38, 28, 24);
    [root addSubview:refreshBtn];

    // Table view
    NSScrollView *scroll = [[NSScrollView alloc] initWithFrame:NSMakeRect(12, 34, frame.size.width - 24, frame.size.height - 82)];
    scroll.hasVerticalScroller = YES;
    scroll.borderType = NSBezelBorder;

    _tableView = [[NSTableView alloc] initWithFrame:scroll.bounds];
    _tableView.headerView = nil;
    _tableView.rowHeight = 28.0;
    _tableView.dataSource = self;
    _tableView.delegate = self;
    _tableView.target = self;
    _tableView.doubleAction = @selector(onRowDoubleClicked:);
    [_tableView setDraggingSourceOperationMask:NSDragOperationCopy forLocal:NO];
    [_tableView setDraggingSourceOperationMask:NSDragOperationCopy forLocal:YES];

    NSTableColumn *col = [[NSTableColumn alloc] initWithIdentifier:@"file"];
    col.width = frame.size.width - 42;
    [_tableView addTableColumn:col];

    scroll.documentView = _tableView;
    [root addSubview:scroll];

    // Footer status / hint
    _statusLabel = [NSTextField labelWithString:@"Drag files out to Finder, or double-click to save"];
    _statusLabel.font = [NSFont systemFontOfSize:11.0];
    _statusLabel.textColor = [NSColor secondaryLabelColor];
    _statusLabel.frame = NSMakeRect(12, 10, frame.size.width - 24, 16);
    [root addSubview:_statusLabel];

    vc.view = root;

    _popover = [[NSPopover alloc] init];
    _popover.contentViewController = vc;
    _popover.behavior = NSPopoverBehaviorTransient;
    _popover.animates = YES;
}

- (NSString *)selectedFolderPath {
    switch (_folderSegment.selectedSegment) {
        case 1:  return @"/sdcard/Download";
        case 2:  return @"/sdcard/DCIM/Camera";
        case 3:  return @"/sdcard/Pictures/Screenshots";
        default: return @"";
    }
}

- (void)togglePopoverRelativeToView:(NSView *)anchorView {
    if (!anchorView) {
        return;
    }
    [self ensurePopoverBuilt];
    if (_popover.isShown) {
        [_popover close];
        return;
    }
    s_activePopover = self;
    NSRect edgeRect = NSMakeRect(anchorView.bounds.size.width - 12, anchorView.bounds.size.height - 44, 8, 8);
    [_popover showRelativeToRect:edgeRect ofView:anchorView preferredEdge:NSRectEdgeMaxX];
    [self refreshCurrentFolder];
}

- (void)close {
    if (_popover.isShown) {
        [_popover close];
    }
}

- (void)onFolderChanged:(id)sender {
    (void)sender;
    [self refreshCurrentFolder];
}

- (void)onRefreshClicked:(id)sender {
    (void)sender;
    [self refreshCurrentFolder];
}

- (void)refreshCurrentFolder {
    if (!_controller) {
        _statusLabel.stringValue = @"Not connected to device";
        return;
    }
    s_activePopover = self;
    uint32_t reqId = atomic_fetch_add(&s_nextRequestId, 1);
    _latestRequestId = reqId;
    _statusLabel.stringValue = @"Loading phone files…";

    NSString *pathStr = [self selectedFolderPath] ?: @"";
    char *pathDup = strdup([pathStr UTF8String] ?: "");
    if (!pathDup) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_FILE_LIST,
        .file_list = {
            .request_id = reqId,
            .path = pathDup,
        },
    };
    if (!sc_controller_push_msg(_controller, &msg)) {
        free(pathDup);
        _statusLabel.stringValue = @"Failed to request file list";
    }
}

- (void)handleFileListJson:(NSString *)json requestId:(uint32_t)requestId {
    if (requestId != _latestRequestId) {
        return;
    }
    NSData *data = [json dataUsingEncoding:NSUTF8StringEncoding];
    if (!data) {
        return;
    }
    NSError *err = nil;
    id parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:&err];
    if (![parsed isKindOfClass:[NSArray class]]) {
        _statusLabel.stringValue = @"Could not parse file list";
        return;
    }
    NSMutableArray<MirrorPhoneFileEntry *> *items = [NSMutableArray array];
    for (id obj in (NSArray *)parsed) {
        if (![obj isKindOfClass:[NSDictionary class]]) {
            continue;
        }
        NSDictionary *dict = (NSDictionary *)obj;
        NSString *name = dict[@"name"];
        NSString *path = dict[@"path"];
        if (![name isKindOfClass:[NSString class]] || ![path isKindOfClass:[NSString class]]) {
            continue;
        }
        MirrorPhoneFileEntry *entry = [[MirrorPhoneFileEntry alloc] init];
        entry.name = name;
        entry.path = path;
        entry.size = [dict[@"size"] longLongValue];
        entry.mtime = [dict[@"mtime"] longLongValue];
        [items addObject:entry];
    }
    _files = items;
    [_tableView reloadData];
    if (items.count == 0) {
        _statusLabel.stringValue = @"No files found in this folder";
    } else {
        _statusLabel.stringValue = [NSString stringWithFormat:@"%lu files — drag out or double-click", (unsigned long)items.count];
    }
}

- (void)onRowDoubleClicked:(id)sender {
    (void)sender;
    NSInteger row = _tableView.clickedRow;
    if (row < 0 || row >= (NSInteger)_files.count || !_controller) {
        return;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    uint32_t transferId = atomic_fetch_add(&s_nextDownloadTransferId, 1);
    char *pathDup = strdup([entry.path UTF8String] ?: "");
    if (!pathDup) {
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_FILE_PULL,
        .file_pull = {
            .transfer_id = transferId,
            .path = pathDup,
        },
    };
    if (!sc_controller_push_msg(_controller, &msg)) {
        free(pathDup);
    }
}

#pragma mark - NSTableViewDataSource & Delegate

- (NSInteger)numberOfRowsInTableView:(NSTableView *)tableView {
    (void)tableView;
    return (NSInteger)_files.count;
}

- (NSView *)tableView:(NSTableView *)tableView viewForTableColumn:(NSTableColumn *)tableColumn row:(NSInteger)row {
    (void)tableColumn;
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    NSTableCellView *cell = [tableView makeViewWithIdentifier:@"FileCell" owner:self];
    if (!cell) {
        cell = [[NSTableCellView alloc] initWithFrame:NSMakeRect(0, 0, 300, 28)];
        cell.identifier = @"FileCell";

        NSImageView *iv = [[NSImageView alloc] initWithFrame:NSMakeRect(4, 5, 18, 18)];
        [cell addSubview:iv];
        cell.imageView = iv;

        NSTextField *nameField = [NSTextField labelWithString:@""];
        nameField.font = [NSFont systemFontOfSize:12.0];
        nameField.lineBreakMode = NSLineBreakByTruncatingMiddle;
        nameField.frame = NSMakeRect(28, 5, 195, 18);
        [cell addSubview:nameField];
        cell.textField = nameField;

        NSTextField *sizeField = [NSTextField labelWithString:@""];
        sizeField.tag = 101;
        sizeField.font = [NSFont monospacedDigitSystemFontOfSize:11.0 weight:NSFontWeightRegular];
        sizeField.textColor = [NSColor secondaryLabelColor];
        sizeField.alignment = NSTextAlignmentRight;
        sizeField.frame = NSMakeRect(226, 5, 68, 18);
        [cell addSubview:sizeField];
    }

    cell.textField.stringValue = entry.name ?: @"";
    NSTextField *sizeField = [cell viewWithTag:101];
    sizeField.stringValue = [NSByteCountFormatter stringFromByteCount:entry.size
                                                           countStyle:NSByteCountFormatterCountStyleFile];

    NSString *ext = [entry.name pathExtension];
    UTType *ut = (ext.length > 0) ? [UTType typeWithFilenameExtension:ext] : nil;
    cell.imageView.image = [[NSWorkspace sharedWorkspace] iconForContentType:(ut ?: UTTypeData)];
    return cell;
}

- (id<NSPasteboardWriting>)tableView:(NSTableView *)tableView pasteboardWriterForRow:(NSInteger)row {
    (void)tableView;
    if (row < 0 || row >= (NSInteger)_files.count) {
        return nil;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    NSString *ext = [entry.name pathExtension];
    UTType *ut = (ext.length > 0) ? [UTType typeWithFilenameExtension:ext] : nil;
    NSString *fileType = (ut ?: UTTypeData).identifier;

    NSFilePromiseProvider *provider = [[NSFilePromiseProvider alloc] initWithFileType:fileType delegate:self];
    provider.userInfo = entry;
    return provider;
}

#pragma mark - NSFilePromiseProviderDelegate

- (NSString *)filePromiseProvider:(NSFilePromiseProvider *)filePromiseProvider fileNameForType:(NSString *)fileType {
    (void)fileType;
    MirrorPhoneFileEntry *entry = (MirrorPhoneFileEntry *)filePromiseProvider.userInfo;
    return entry.name ?: @"file";
}

- (NSOperationQueue *)operationQueueForFilePromiseProvider:(NSFilePromiseProvider *)filePromiseProvider {
    (void)filePromiseProvider;
    return _promiseQueue;
}

- (void)filePromiseProvider:(NSFilePromiseProvider *)filePromiseProvider
          writePromiseToURL:(NSURL *)url
          completionHandler:(void (^)(NSError * _Nullable errorOrNil))completionHandler {
    MirrorPhoneFileEntry *entry = (MirrorPhoneFileEntry *)filePromiseProvider.userInfo;
    if (!entry || !_controller || !url.isFileURL) {
        completionHandler([NSError errorWithDomain:@"SidekickFileTransfer" code:1 userInfo:nil]);
        return;
    }

    uint32_t transferId = atomic_fetch_add(&s_nextPromiseTransferId, 1);
    __block BOOL finished = NO;
    void (^onceComplete)(BOOL) = ^(BOOL ok) {
        @synchronized (self) {
            if (finished) {
                return;
            }
            finished = YES;
        }
        if (ok) {
            completionHandler(nil);
        } else {
            completionHandler([NSError errorWithDomain:@"SidekickFileTransfer" code:2 userInfo:nil]);
        }
    };

    register_pending_pull(transferId, url.path, onceComplete);

    // 60-second safety timeout so Finder never hangs indefinitely on disconnect
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(60 * NSEC_PER_SEC)),
                   dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        char dummy[2];
        sc_pull_completion_cb cb = NULL;
        void *ctx = NULL;
        if (ui_macos_take_pending_pull(transferId, dummy, sizeof(dummy), &cb, &ctx)) {
            if (cb) {
                cb(false, ctx);
            }
        }
    });

    char *pathDup = strdup([entry.path UTF8String] ?: "");
    if (!pathDup) {
        onceComplete(NO);
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_FILE_PULL,
        .file_pull = {
            .transfer_id = transferId,
            .path = pathDup,
        },
    };
    if (!sc_controller_push_msg(_controller, &msg)) {
        free(pathDup);
        onceComplete(NO);
    }
}

@end

void
ui_macos_on_file_list_received(uint32_t request_id, const char *json) {
    NSString *jsonCopy = json ? [NSString stringWithUTF8String:json] : @"[]";
    dispatch_async(dispatch_get_main_queue(), ^{
        @autoreleasepool {
            MirrorPhoneFilesPopoverController *popover = s_activePopover;
            if (popover) {
                [popover handleFileListJson:jsonCopy requestId:request_id];
            }
        }
    });
}
