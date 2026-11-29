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

static void remove_pending_pull(uint32_t transferId) {
    ensure_pending_pulls_init();
    @synchronized (s_pendingPulls) {
        [s_pendingPulls removeObjectForKey:@(transferId)];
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

bool
ui_macos_cancel_pending_pull(uint32_t transfer_id) {
    ensure_pending_pulls_init();
    MirrorPendingPull *entry = nil;
    @synchronized (s_pendingPulls) {
        NSNumber *key = @(transfer_id);
        entry = s_pendingPulls[key];
        if (entry) {
            [s_pendingPulls removeObjectForKey:key];
        }
    }
    if (!entry) {
        return false;
    }
    if (entry.completion) {
        entry.completion(NO);
    }
    return true;
}

@interface MirrorPhoneFileEntry : NSObject
@property (nonatomic, copy) NSString *name;
@property (nonatomic, copy) NSString *path;
@property (nonatomic, assign) int64_t size;
@property (nonatomic, assign) int64_t mtime;
@property (nonatomic, assign) BOOL isDirectory;
@end

@implementation MirrorPhoneFileEntry
@end

@interface MirrorPhoneFilesPopoverController () <NSTableViewDataSource, NSTableViewDelegate, NSFilePromiseProviderDelegate, NSSearchFieldDelegate>
@property (nonatomic, strong) NSPopover *popover;
@property (nonatomic, strong) NSSegmentedControl *folderSegment;
@property (nonatomic, strong) NSButton *refreshButton;
@property (nonatomic, strong) NSSearchField *searchField;
@property (nonatomic, strong) NSScrollView *scrollView;
@property (nonatomic, strong) NSTableView *tableView;
@property (nonatomic, strong) NSView *emptyStateView;
@property (nonatomic, strong) NSTextField *emptyLabel;
@property (nonatomic, strong) NSProgressIndicator *spinner;
@property (nonatomic, strong) NSTextField *statusLabel;
@property (nonatomic, strong) NSButton *openDownloadsButton;
@property (nonatomic, strong) NSDateFormatter *dateFormatter;
@property (nonatomic, strong) NSArray<MirrorPhoneFileEntry *> *allFiles;
@property (nonatomic, strong) NSArray<MirrorPhoneFileEntry *> *files;
@property (nonatomic, strong) NSOperationQueue *promiseQueue;
@property (nonatomic, assign) uint32_t latestRequestId;
@property (nonatomic, strong) NSMutableArray<NSString *> *navigationStack;
@property (nonatomic, strong) NSButton *breadcrumbBackButton;
@property (nonatomic, strong) NSTextField *breadcrumbLabel;
@property (nonatomic, strong) NSCache<NSString *, NSImage *> *thumbnailCache;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSString *> *pendingThumbRequests;
@property (nonatomic, strong) NSMutableSet<NSString *> *failedThumbPaths;
@property (nonatomic, assign) BOOL isLoading;
@end

@implementation MirrorPhoneFilesPopoverController

- (instancetype)initWithController:(struct sc_controller *)controller {
    self = [super init];
    if (self) {
        _controller = controller;
        _allFiles = @[];
        _files = @[];
        _dateFormatter = [[NSDateFormatter alloc] init];
        _dateFormatter.dateStyle = NSDateFormatterShortStyle;
        _dateFormatter.timeStyle = NSDateFormatterShortStyle;
        _dateFormatter.doesRelativeDateFormatting = YES;
        _promiseQueue = [[NSOperationQueue alloc] init];
        _promiseQueue.maxConcurrentOperationCount = 2;
        _promiseQueue.qualityOfService = NSQualityOfServiceUserInitiated;
        _navigationStack = [NSMutableArray array];
        _thumbnailCache = [[NSCache alloc] init];
        _thumbnailCache.countLimit = 128;
        _pendingThumbRequests = [NSMutableDictionary dictionary];
        _failedThumbPaths = [NSMutableSet set];
    }
    return self;
}

- (void)ensurePopoverBuilt {
    if (_popover) {
        return;
    }

    NSViewController *vc = [[NSViewController alloc] init];
    const CGFloat width = 380.0;
    const CGFloat height = 464.0;
    NSRect frame = NSMakeRect(0, 0, width, height);
    NSVisualEffectView *root = [[NSVisualEffectView alloc] initWithFrame:frame];
    root.material = NSVisualEffectMaterialPopover;
    root.blendingMode = NSVisualEffectBlendingModeBehindWindow;
    root.state = NSVisualEffectStateActive;

    // Header: Segmented folder selector + SF Symbol Refresh button
    _folderSegment = [NSSegmentedControl segmentedControlWithLabels:@[@"Recent", @"Downloads", @"Camera", @"Shots"]
                                                       trackingMode:NSSegmentSwitchTrackingSelectOne
                                                             target:self
                                                             action:@selector(onFolderChanged:)];
    _folderSegment.selectedSegment = 0;
    _folderSegment.controlSize = NSControlSizeRegular;
    _folderSegment.frame = NSMakeRect(14, height - 38, width - 58, 24);
    [root addSubview:_folderSegment];

    NSImage *refreshImg = [NSImage imageWithSystemSymbolName:@"arrow.clockwise"
                                    accessibilityDescription:@"Refresh"];
    if (refreshImg) {
        NSImageSymbolConfiguration *cfg = [NSImageSymbolConfiguration configurationWithPointSize:13.0
                                                                                          weight:NSFontWeightMedium];
        refreshImg = [refreshImg imageWithSymbolConfiguration:cfg];
        _refreshButton = [NSButton buttonWithImage:refreshImg target:self action:@selector(onRefreshClicked:)];
        _refreshButton.imagePosition = NSImageOnly;
        _refreshButton.bordered = NO;
        _refreshButton.contentTintColor = [NSColor secondaryLabelColor];
    } else {
        _refreshButton = [NSButton buttonWithTitle:@"Refresh" target:self action:@selector(onRefreshClicked:)];
        _refreshButton.bezelStyle = NSBezelStyleInline;
    }
    _refreshButton.toolTip = @"Refresh folder";
    _refreshButton.frame = NSMakeRect(width - 40, height - 38, 26, 24);
    [root addSubview:_refreshButton];

    // Search filter bar
    _searchField = [[NSSearchField alloc] initWithFrame:NSMakeRect(14, height - 70, width - 28, 24)];
    _searchField.placeholderString = @"Filter files…";
    _searchField.controlSize = NSControlSizeSmall;
    _searchField.font = [NSFont systemFontOfSize:12.0];
    _searchField.delegate = self;
    _searchField.sendsSearchStringImmediately = YES;
    [root addSubview:_searchField];

    // Breadcrumb bar for subfolder drill-down
    _breadcrumbBackButton = [NSButton buttonWithTitle:@"◀ Back" target:self action:@selector(onBreadcrumbBackClicked:)];
    _breadcrumbBackButton.bezelStyle = NSBezelStyleInline;
    _breadcrumbBackButton.controlSize = NSControlSizeSmall;
    _breadcrumbBackButton.frame = NSMakeRect(14, height - 96, 56, 20);
    _breadcrumbBackButton.hidden = YES;
    [root addSubview:_breadcrumbBackButton];

    _breadcrumbLabel = [NSTextField labelWithString:@""];
    _breadcrumbLabel.font = [NSFont systemFontOfSize:11.0 weight:NSFontWeightMedium];
    _breadcrumbLabel.textColor = [NSColor secondaryLabelColor];
    _breadcrumbLabel.lineBreakMode = NSLineBreakByTruncatingHead;
    _breadcrumbLabel.frame = NSMakeRect(76, height - 95, width - 90, 18);
    _breadcrumbLabel.hidden = YES;
    [root addSubview:_breadcrumbLabel];

    // Subtle top divider
    NSBox *topDivider = [[NSBox alloc] initWithFrame:NSMakeRect(0, height - 102, width, 1)];
    topDivider.boxType = NSBoxSeparator;
    [root addSubview:topDivider];

    // Borderless table view inside translucent popover
    NSRect scrollFrame = NSMakeRect(0, 36, width, height - 139);
    _scrollView = [[NSScrollView alloc] initWithFrame:scrollFrame];
    _scrollView.hasVerticalScroller = YES;
    _scrollView.borderType = NSNoBorder;
    _scrollView.drawsBackground = NO;
    _scrollView.autohidesScrollers = YES;

    _tableView = [[NSTableView alloc] initWithFrame:_scrollView.bounds];
    _tableView.headerView = nil;
    _tableView.rowHeight = 40.0;
    _tableView.intercellSpacing = NSMakeSize(0, 2.0);
    _tableView.backgroundColor = [NSColor clearColor];
    _tableView.style = NSTableViewStyleInset;
    _tableView.dataSource = self;
    _tableView.delegate = self;
    _tableView.allowsMultipleSelection = YES;
    _tableView.target = self;
    _tableView.doubleAction = @selector(onRowDoubleClicked:);
    [_tableView setDraggingSourceOperationMask:NSDragOperationCopy forLocal:NO];
    [_tableView setDraggingSourceOperationMask:NSDragOperationCopy forLocal:YES];

    NSMenu *ctxMenu = [[NSMenu alloc] initWithTitle:@"File Actions"];
    [ctxMenu addItemWithTitle:@"Save to ~/Downloads/Sidekick"
                       action:@selector(onContextSaveClicked:)
                keyEquivalent:@""].target = self;
    [ctxMenu addItemWithTitle:@"Copy Filename"
                       action:@selector(onContextCopyNameClicked:)
                keyEquivalent:@""].target = self;
    [ctxMenu addItem:[NSMenuItem separatorItem]];
    [ctxMenu addItemWithTitle:@"Refresh"
                       action:@selector(onRefreshClicked:)
                keyEquivalent:@""].target = self;
    _tableView.menu = ctxMenu;

    NSTableColumn *col = [[NSTableColumn alloc] initWithIdentifier:@"file"];
    col.width = width - 28;
    [_tableView addTableColumn:col];

    _scrollView.documentView = _tableView;
    [root addSubview:_scrollView];

    // Empty state view (shown when folder has no files or search has no matches)
    _emptyStateView = [[NSView alloc] initWithFrame:scrollFrame];
    _emptyStateView.hidden = YES;

    NSImageView *emptyIcon = [[NSImageView alloc] initWithFrame:NSMakeRect((scrollFrame.size.width - 36) / 2.0,
                                                                           scrollFrame.size.height / 2.0 + 6,
                                                                           36, 36)];
    NSImage *folderImg = [NSImage imageWithSystemSymbolName:@"folder" accessibilityDescription:nil];
    if (folderImg) {
        NSImageSymbolConfiguration *emptyCfg = [NSImageSymbolConfiguration configurationWithPointSize:28.0
                                                                                               weight:NSFontWeightLight];
        emptyIcon.image = [folderImg imageWithSymbolConfiguration:emptyCfg];
        emptyIcon.contentTintColor = [NSColor tertiaryLabelColor];
    }
    [_emptyStateView addSubview:emptyIcon];

    _emptyLabel = [NSTextField labelWithString:@"No files in this folder"];
    _emptyLabel.font = [NSFont systemFontOfSize:12.0 weight:NSFontWeightMedium];
    _emptyLabel.textColor = [NSColor secondaryLabelColor];
    _emptyLabel.alignment = NSTextAlignmentCenter;
    _emptyLabel.frame = NSMakeRect(20, scrollFrame.size.height / 2.0 - 18, scrollFrame.size.width - 40, 18);
    [_emptyStateView addSubview:_emptyLabel];
    [root addSubview:_emptyStateView];

    // Subtle bottom divider
    NSBox *bottomDivider = [[NSBox alloc] initWithFrame:NSMakeRect(0, 35, width, 1)];
    bottomDivider.boxType = NSBoxSeparator;
    [root addSubview:bottomDivider];

    // Footer: loading spinner + status / hint + Open Downloads button
    _spinner = [[NSProgressIndicator alloc] initWithFrame:NSMakeRect(14, 10, 16, 16)];
    _spinner.style = NSProgressIndicatorStyleSpinning;
    _spinner.controlSize = NSControlSizeSmall;
    _spinner.displayedWhenStopped = NO;
    [root addSubview:_spinner];

    _statusLabel = [NSTextField labelWithString:@"Drag out to Finder, or double-click to save"];
    _statusLabel.font = [NSFont systemFontOfSize:11.0];
    _statusLabel.textColor = [NSColor secondaryLabelColor];
    _statusLabel.lineBreakMode = NSLineBreakByTruncatingTail;
    _statusLabel.frame = NSMakeRect(14, 10, width - 52, 16);
    [root addSubview:_statusLabel];

    NSImage *openDirImg = [NSImage imageWithSystemSymbolName:@"folder.badge.person.crop"
                                    accessibilityDescription:@"Open Sidekick Downloads"];
    if (!openDirImg) {
        openDirImg = [NSImage imageWithSystemSymbolName:@"folder"
                               accessibilityDescription:@"Open Sidekick Downloads"];
    }
    if (openDirImg) {
        NSImageSymbolConfiguration *dirCfg = [NSImageSymbolConfiguration configurationWithPointSize:12.5
                                                                                             weight:NSFontWeightRegular];
        openDirImg = [openDirImg imageWithSymbolConfiguration:dirCfg];
        _openDownloadsButton = [NSButton buttonWithImage:openDirImg target:self action:@selector(onOpenDownloadsClicked:)];
        _openDownloadsButton.imagePosition = NSImageOnly;
        _openDownloadsButton.bordered = NO;
        _openDownloadsButton.contentTintColor = [NSColor secondaryLabelColor];
    } else {
        _openDownloadsButton = [NSButton buttonWithTitle:@"Open" target:self action:@selector(onOpenDownloadsClicked:)];
        _openDownloadsButton.bezelStyle = NSBezelStyleInline;
    }
    _openDownloadsButton.toolTip = @"Open ~/Downloads/Sidekick in Finder";
    _openDownloadsButton.frame = NSMakeRect(width - 36, 7, 24, 22);
    [root addSubview:_openDownloadsButton];

    vc.view = root;

    _popover = [[NSPopover alloc] init];
    _popover.contentViewController = vc;
    _popover.behavior = NSPopoverBehaviorTransient;
    _popover.animates = YES;
}

- (NSString *)selectedFolderPath {
    if (_navigationStack.count > 0) {
        return _navigationStack.lastObject;
    }
    switch (_folderSegment.selectedSegment) {
        case 1:  return @"/sdcard/Download";
        case 2:  return @"/sdcard/DCIM/Camera";
        case 3:  return @"/sdcard/Pictures/Screenshots";
        default: return @"";
    }
}

- (void)updateBreadcrumbUI {
    BOOL hasSubfolder = (_navigationStack.count > 0);
    _breadcrumbBackButton.hidden = !hasSubfolder;
    _breadcrumbLabel.hidden = !hasSubfolder;
    if (hasSubfolder) {
        _breadcrumbLabel.stringValue = [_navigationStack componentsJoinedByString:@" › "];
    } else {
        _breadcrumbLabel.stringValue = @"";
    }
}

- (void)onBreadcrumbBackClicked:(id)sender {
    (void)sender;
    if (_navigationStack.count > 0) {
        [_navigationStack removeLastObject];
        [self updateBreadcrumbUI];
        [self refreshCurrentFolder];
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
    if (anchorView.window) {
        if (anchorView.window.isMiniaturized) {
            [anchorView.window deminiaturize:nil];
        }
        [NSApp activateIgnoringOtherApps:YES];
        [anchorView.window makeKeyAndOrderFront:nil];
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
    [_navigationStack removeAllObjects];
    [self updateBreadcrumbUI];
    [self refreshCurrentFolder];
}

- (void)onRefreshClicked:(id)sender {
    (void)sender;
    [self refreshCurrentFolder];
}

- (void)setLoading:(BOOL)loading status:(NSString *)status {
    const CGFloat width = 380.0;
    _isLoading = loading;
    if (loading) {
        [_spinner startAnimation:nil];
        _statusLabel.frame = NSMakeRect(36, 10, width - 74, 16);
        _emptyStateView.hidden = YES;
    } else {
        [_spinner stopAnimation:nil];
        _statusLabel.frame = NSMakeRect(14, 10, width - 52, 16);
        _emptyStateView.hidden = (_files.count > 0);
    }
    if (status) {
        _statusLabel.stringValue = status;
    }
}

- (void)applyFilterAndReload {
    NSString *query = [_searchField.stringValue stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (query.length > 0) {
        NSMutableArray<MirrorPhoneFileEntry *> *filtered = [NSMutableArray array];
        for (MirrorPhoneFileEntry *entry in _allFiles) {
            if (entry.name && [entry.name rangeOfString:query options:NSCaseInsensitiveSearch].location != NSNotFound) {
                [filtered addObject:entry];
            }
        }
        _files = filtered;
        _emptyLabel.stringValue = [NSString stringWithFormat:@"No matches for “%@”", query];
    } else {
        _files = _allFiles;
        _emptyLabel.stringValue = @"No files in this folder";
    }
    [_tableView reloadData];
    if (_files.count == 0) {
        NSString *msg = (query.length > 0)
            ? @"No matching files"
            : @"No files found in this folder";
        [self setLoading:NO status:msg];
    } else if (query.length > 0) {
        NSString *msg = [NSString stringWithFormat:@"%lu of %lu files — drag or double-click",
                         (unsigned long)_files.count, (unsigned long)_allFiles.count];
        [self setLoading:NO status:msg];
    } else {
        NSString *msg = [NSString stringWithFormat:@"%lu files — drag out or double-click",
                         (unsigned long)_files.count];
        [self setLoading:NO status:msg];
    }
}

- (void)controlTextDidChange:(NSNotification *)obj {
    if (obj.object == _searchField) {
        [self applyFilterAndReload];
    }
}

- (void)refreshCurrentFolder {
    if (!_controller) {
        [self setLoading:NO status:@"Not connected to device"];
        return;
    }
    s_activePopover = self;
    @synchronized (_pendingThumbRequests) {
        [_pendingThumbRequests removeAllObjects];
    }
    [_failedThumbPaths removeAllObjects];
    uint32_t reqId = atomic_fetch_add(&s_nextRequestId, 1);
    _latestRequestId = reqId;
    [self setLoading:YES status:@"Loading phone files…"];

    NSString *pathStr = [self selectedFolderPath] ?: @"";
    char *pathDup = strdup([pathStr UTF8String] ?: "");
    if (!pathDup) {
        [self setLoading:NO status:@"Out of memory"];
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
        [self setLoading:NO status:@"Failed to request file list"];
        return;
    }

    __weak MirrorPhoneFilesPopoverController *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(6 * NSEC_PER_SEC)),
                   dispatch_get_main_queue(), ^{
        MirrorPhoneFilesPopoverController *strongSelf = weakSelf;
        if (strongSelf && strongSelf.latestRequestId == reqId && strongSelf.isLoading) {
            [strongSelf setLoading:NO status:@"Timed out loading phone files"];
        }
    });
}

- (void)handleFileListJson:(NSString *)json requestId:(uint32_t)requestId {
    if (requestId != _latestRequestId) {
        return;
    }
    NSData *data = [json dataUsingEncoding:NSUTF8StringEncoding];
    if (!data) {
        [self setLoading:NO status:@"Invalid file list response"];
        return;
    }
    NSError *err = nil;
    id parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:&err];
    if (![parsed isKindOfClass:[NSArray class]]) {
        [self setLoading:NO status:@"Could not parse file list"];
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
        NSString *typeStr = [dict[@"type"] isKindOfClass:[NSString class]] ? dict[@"type"] : nil;
        entry.isDirectory = [dict[@"is_dir"] boolValue] || [dict[@"isDir"] boolValue] || [typeStr isEqualToString:@"dir"];
        [items addObject:entry];
    }
    _allFiles = items;
    [self applyFilterAndReload];
}

- (void)pullEntryToDownloads:(MirrorPhoneFileEntry *)entry {
    if (!entry || !_controller) {
        return;
    }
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
    if (sc_controller_push_msg(_controller, &msg)) {
        _statusLabel.stringValue = [NSString stringWithFormat:@"Saving %@…", entry.name ?: @"file"];
    } else {
        free(pathDup);
    }
}

- (void)onRowDoubleClicked:(id)sender {
    (void)sender;
    NSInteger row = _tableView.clickedRow;
    if (row < 0 || row >= (NSInteger)_files.count) {
        return;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    if (entry.isDirectory && entry.path.length > 0) {
        [_navigationStack addObject:entry.path];
        [self updateBreadcrumbUI];
        [self refreshCurrentFolder];
        return;
    }
    NSIndexSet *sel = _tableView.selectedRowIndexes;
    if (sel.count > 1 && [sel containsIndex:(NSUInteger)row]) {
        [sel enumerateIndexesUsingBlock:^(NSUInteger idx, BOOL *stop) {
            (void)stop;
            if (idx < self->_files.count && !self->_files[idx].isDirectory) {
                [self pullEntryToDownloads:self->_files[idx]];
            }
        }];
        return;
    }
    [self pullEntryToDownloads:entry];
}

- (void)onContextSaveClicked:(id)sender {
    (void)sender;
    NSIndexSet *sel = _tableView.selectedRowIndexes;
    if (sel.count > 1) {
        [sel enumerateIndexesUsingBlock:^(NSUInteger idx, BOOL *stop) {
            (void)stop;
            if (idx < self->_files.count && !self->_files[idx].isDirectory) {
                [self pullEntryToDownloads:self->_files[idx]];
            }
        }];
        return;
    }
    NSInteger row = _tableView.clickedRow;
    if (row < 0) {
        row = _tableView.selectedRow;
    }
    if (row < 0 || row >= (NSInteger)_files.count) {
        return;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    if (!entry.isDirectory) {
        [self pullEntryToDownloads:entry];
    }
}

- (void)onContextCopyNameClicked:(id)sender {
    (void)sender;
    NSInteger row = _tableView.clickedRow;
    if (row < 0) {
        row = _tableView.selectedRow;
    }
    if (row < 0 || row >= (NSInteger)_files.count) {
        return;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    if (entry.name) {
        NSPasteboard *pb = [NSPasteboard generalPasteboard];
        [pb clearContents];
        [pb setString:entry.name forType:NSPasteboardTypeString];
        _statusLabel.stringValue = @"Copied filename";
    }
}

- (void)onOpenDownloadsClicked:(id)sender {
    (void)sender;
    NSString *downloads = [NSSearchPathForDirectoriesInDomains(NSDownloadsDirectory, NSUserDomainMask, YES) firstObject];
    if (!downloads) {
        return;
    }
    NSString *sidekickDir = [downloads stringByAppendingPathComponent:@"Sidekick"];
    [[NSFileManager defaultManager] createDirectoryAtPath:sidekickDir
                              withIntermediateDirectories:YES
                                               attributes:nil
                                                    error:nil];
    [[NSWorkspace sharedWorkspace] openURL:[NSURL fileURLWithPath:sidekickDir]];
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
        cell = [[NSTableCellView alloc] initWithFrame:NSMakeRect(0, 0, 352, 40)];
        cell.identifier = @"FileCell";

        NSImageView *iv = [[NSImageView alloc] initWithFrame:NSMakeRect(6, 8, 24, 24)];
        [cell addSubview:iv];
        cell.imageView = iv;

        NSTextField *nameField = [NSTextField labelWithString:@""];
        nameField.font = [NSFont systemFontOfSize:12.5 weight:NSFontWeightMedium];
        nameField.lineBreakMode = NSLineBreakByTruncatingMiddle;
        nameField.frame = NSMakeRect(36, 20, 232, 16);
        [cell addSubview:nameField];
        cell.textField = nameField;

        NSTextField *dateField = [NSTextField labelWithString:@""];
        dateField.tag = 102;
        dateField.font = [NSFont systemFontOfSize:10.5 weight:NSFontWeightRegular];
        dateField.textColor = [NSColor secondaryLabelColor];
        dateField.lineBreakMode = NSLineBreakByTruncatingTail;
        dateField.frame = NSMakeRect(36, 4, 232, 14);
        [cell addSubview:dateField];

        NSTextField *sizeField = [NSTextField labelWithString:@""];
        sizeField.tag = 101;
        sizeField.font = [NSFont monospacedDigitSystemFontOfSize:11.0 weight:NSFontWeightRegular];
        sizeField.textColor = [NSColor secondaryLabelColor];
        sizeField.alignment = NSTextAlignmentRight;
        sizeField.frame = NSMakeRect(272, 12, 74, 16);
        [cell addSubview:sizeField];
    }

    cell.textField.stringValue = entry.name ?: @"";
    NSTextField *sizeField = [cell viewWithTag:101];
    sizeField.stringValue = entry.isDirectory
        ? @"Folder"
        : [NSByteCountFormatter stringFromByteCount:entry.size
                                         countStyle:NSByteCountFormatterCountStyleFile];

    NSTextField *dateField = [cell viewWithTag:102];
    if (entry.mtime > 0) {
        NSDate *date = [NSDate dateWithTimeIntervalSince1970:(NSTimeInterval)entry.mtime / 1000.0];
        dateField.stringValue = [_dateFormatter stringFromDate:date] ?: @"";
    } else if (entry.isDirectory) {
        dateField.stringValue = @"Double-click to open";
    } else {
        NSString *extLabel = entry.name.pathExtension.uppercaseString;
        dateField.stringValue = extLabel.length > 0 ? [NSString stringWithFormat:@"%@ file", extLabel] : @"File";
    }

    if (entry.isDirectory) {
        NSImage *dirImg = [NSImage imageWithSystemSymbolName:@"folder.fill" accessibilityDescription:@"Folder"];
        cell.imageView.image = dirImg ?: [[NSWorkspace sharedWorkspace] iconForContentType:UTTypeFolder];
        return cell;
    }

    NSString *ext = [entry.name.pathExtension lowercaseString];
    BOOL isImage = ([ext isEqualToString:@"jpg"] || [ext isEqualToString:@"jpeg"] ||
                    [ext isEqualToString:@"png"] || [ext isEqualToString:@"webp"] ||
                    [ext isEqualToString:@"heic"] || [ext isEqualToString:@"gif"]);
    if (isImage && entry.path.length > 0) {
        NSImage *cached = [_thumbnailCache objectForKey:entry.path];
        if (cached) {
            cell.imageView.image = cached;
            return cell;
        }
        if (![_failedThumbPaths containsObject:entry.path]) {
            [self requestThumbnailForPath:entry.path];
        }
    }

    UTType *ut = (ext.length > 0) ? [UTType typeWithFilenameExtension:ext] : nil;
    cell.imageView.image = [[NSWorkspace sharedWorkspace] iconForContentType:(ut ?: UTTypeData)];
    return cell;
}

- (void)requestThumbnailForPath:(NSString *)path {
    if (!_controller || path.length == 0) {
        return;
    }
    @synchronized (_pendingThumbRequests) {
        for (NSString *pendingPath in _pendingThumbRequests.allValues) {
            if ([pendingPath isEqualToString:path]) {
                return;
            }
        }
        if (_pendingThumbRequests.count > 24) {
            return;
        }
    }
    uint32_t reqId = atomic_fetch_add(&s_nextRequestId, 1);
    @synchronized (_pendingThumbRequests) {
        _pendingThumbRequests[@(reqId)] = path;
    }
    char *pathDup = path.UTF8String ? strdup(path.UTF8String) : NULL;
    if (!pathDup) {
        @synchronized (_pendingThumbRequests) {
            [_pendingThumbRequests removeObjectForKey:@(reqId)];
        }
        return;
    }
    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_GET_FILE_THUMB,
        .get_file_thumb = {
            .request_id = reqId,
            .path = pathDup,
        },
    };
    if (!sc_controller_push_msg(_controller, &msg)) {
        free(pathDup);
        @synchronized (_pendingThumbRequests) {
            [_pendingThumbRequests removeObjectForKey:@(reqId)];
        }
        return;
    }

    __weak MirrorPhoneFilesPopoverController *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(8 * NSEC_PER_SEC)),
                   dispatch_get_main_queue(), ^{
        MirrorPhoneFilesPopoverController *strongSelf = weakSelf;
        if (!strongSelf) {
            return;
        }
        @synchronized (strongSelf.pendingThumbRequests) {
            [strongSelf.pendingThumbRequests removeObjectForKey:@(reqId)];
        }
    });
}

- (void)handleThumbnailData:(NSData *)data requestId:(uint32_t)requestId {
    NSString *path = nil;
    @synchronized (_pendingThumbRequests) {
        path = _pendingThumbRequests[@(requestId)];
        [_pendingThumbRequests removeObjectForKey:@(requestId)];
    }
    if (!path) {
        return;
    }
    if (data.length == 0) {
        [_failedThumbPaths addObject:path];
        return;
    }
    NSImage *img = [[NSImage alloc] initWithData:data];
    if (!img) {
        [_failedThumbPaths addObject:path];
        return;
    }
    img.size = NSMakeSize(96, 96);
    [_thumbnailCache setObject:img forKey:path];
    for (NSUInteger i = 0; i < _files.count; ++i) {
        if ([_files[i].path isEqualToString:path]) {
            [_tableView reloadDataForRowIndexes:[NSIndexSet indexSetWithIndex:i]
                                  columnIndexes:[NSIndexSet indexSetWithIndex:0]];
            break;
        }
    }
}

- (id<NSPasteboardWriting>)tableView:(NSTableView *)tableView pasteboardWriterForRow:(NSInteger)row {
    (void)tableView;
    if (row < 0 || row >= (NSInteger)_files.count) {
        return nil;
    }
    MirrorPhoneFileEntry *entry = _files[(NSUInteger)row];
    if (entry.isDirectory) {
        return nil;
    }
    NSString *ext = [entry.name pathExtension];
    UTType *ut = (ext.length > 0) ? [UTType typeWithFilenameExtension:ext conformingToType:UTTypeData] : nil;
    if (!ut || ![ut conformsToType:UTTypeData]) {
        ut = UTTypeData;
    }
    NSString *fileType = ut.identifier;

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

- (void)detachController {
    @synchronized (self) {
        _controller = NULL;
    }
    @synchronized (_pendingThumbRequests) {
        [_pendingThumbRequests removeAllObjects];
    }
    ensure_pending_pulls_init();
    NSArray<MirrorPendingPull *> *remaining = nil;
    @synchronized (s_pendingPulls) {
        remaining = [s_pendingPulls allValues];
        [s_pendingPulls removeAllObjects];
    }
    for (MirrorPendingPull *entry in remaining) {
        if (entry.completion) {
            entry.completion(NO);
        }
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        if (self.isLoading) {
            [self setLoading:NO status:@"Disconnected"];
        }
    });
}

- (void)filePromiseProvider:(NSFilePromiseProvider *)filePromiseProvider
          writePromiseToURL:(NSURL *)url
          completionHandler:(void (^)(NSError * _Nullable errorOrNil))completionHandler {
    MirrorPhoneFileEntry *entry = (MirrorPhoneFileEntry *)filePromiseProvider.userInfo;
    if (!entry || entry.isDirectory || entry.path.length == 0 || !url.isFileURL) {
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
        ui_macos_cancel_pending_pull(transferId);
    });

    char *pathDup = strdup([entry.path UTF8String] ?: "");
    if (!pathDup) {
        remove_pending_pull(transferId);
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
    BOOL pushed = NO;
    @synchronized (self) {
        if (_controller) {
            pushed = sc_controller_push_msg(_controller, &msg) ? YES : NO;
        }
    }
    if (!pushed) {
        free(pathDup);
        remove_pending_pull(transferId);
        onceComplete(NO);
    }
}

@end

void
ui_macos_on_file_list_received(uint32_t request_id, const char *json) {
    @autoreleasepool {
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
}

void
ui_macos_on_file_thumb_received(uint32_t request_id,
                                const uint8_t *data,
                                uint32_t size) {
    @autoreleasepool {
        NSData *thumbData = (data && size > 0) ? [NSData dataWithBytes:data length:size] : nil;
        dispatch_async(dispatch_get_main_queue(), ^{
            @autoreleasepool {
                MirrorPhoneFilesPopoverController *popover = s_activePopover;
                if (popover) {
                    [popover handleThumbnailData:thumbData requestId:request_id];
                }
            }
        });
    }
}
