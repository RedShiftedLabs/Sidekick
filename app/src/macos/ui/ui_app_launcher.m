#import "ui_app_launcher.h"
#import "ui_spring.h"
#import "ui_haptics.h"
#include <stdatomic.h>
#include <string.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wmacro-redefined"
#include "controller.h"
#include "control_msg.h"
#include "util/log.h"
#pragma clang diagnostic pop

@interface MirrorAppEntry : NSObject
@property (nonatomic, copy) NSString *name;
@property (nonatomic, copy) NSString *packageName;
@property (nonatomic, assign) BOOL isSystem;
@property (nonatomic, assign) NSInteger matchScore;
@end

@implementation MirrorAppEntry
@end

static __weak MirrorAppLauncherPopoverController *s_activeAppLauncher = nil;
static atomic_uint_fast32_t s_nextAppListReqId = 1;

static NSInteger
fuzzy_score(NSString *query, NSString *text) {
    if (query.length == 0) {
        return 1;
    }
    if (text.length == 0) {
        return 0;
    }
    NSString *q = query.lowercaseString;
    NSString *t = text.lowercaseString;

    NSRange exact = [t rangeOfString:q];
    if (exact.location == 0) {
        return 1000 - (NSInteger)t.length;
    }
    if (exact.location != NSNotFound) {
        return 500 - (NSInteger)exact.location;
    }

    NSUInteger qi = 0;
    NSUInteger ti = 0;
    NSInteger score = 100;
    while (qi < q.length && ti < t.length) {
        if ([q characterAtIndex:qi] == [t characterAtIndex:ti]) {
            qi++;
            score += 10;
        }
        ti++;
    }
    return (qi == q.length) ? score : 0;
}

@interface MirrorAppLauncherPopoverController () <NSTableViewDataSource, NSTableViewDelegate, NSTextFieldDelegate>
@property (nonatomic, strong) NSPopover *popover;
@property (nonatomic, strong) NSTextField *searchField;
@property (nonatomic, strong) NSTableView *tableView;
@property (nonatomic, strong) NSProgressIndicator *spinner;
@property (nonatomic, strong) NSTextField *hintLabel;
@property (nonatomic, strong) NSArray<MirrorAppEntry *> *allApps;
@property (nonatomic, strong) NSArray<MirrorAppEntry *> *filteredApps;
@property (nonatomic, assign) uint32_t latestRequestId;
@property (nonatomic, assign) NSTimeInterval lastFetchTime;
- (void)launchSelectedAppInVirtualDisplay:(BOOL)virtualDisplay;
@end

@interface MirrorAppLauncherRootView : NSVisualEffectView
@property (nonatomic, weak) MirrorAppLauncherPopoverController *owner;
@end

@implementation MirrorAppLauncherRootView

- (BOOL)performKeyEquivalent:(NSEvent *)event {
    if (event.type == NSEventTypeKeyDown) {
        unsigned short keyCode = event.keyCode;
        NSEventModifierFlags mods = (event.modifierFlags & NSEventModifierFlagDeviceIndependentFlagsMask);
        BOOL isReturn = (keyCode == 36 || keyCode == 76);
        if (isReturn && (mods & NSEventModifierFlagCommand) != 0) {
            if (self.owner) {
                [self.owner launchSelectedAppInVirtualDisplay:YES];
                return YES;
            }
        }
        if (keyCode == 53) {
            if (self.owner) {
                [self.owner close];
                return YES;
            }
        }
    }
    return [super performKeyEquivalent:event];
}

- (void)keyDown:(NSEvent *)event {
    unsigned short keyCode = event.keyCode;
    if (keyCode == 36 || keyCode == 76) {
        BOOL cmdDown = ((event.modifierFlags & NSEventModifierFlagCommand) != 0);
        if (self.owner) {
            [self.owner launchSelectedAppInVirtualDisplay:cmdDown];
            return;
        }
    }
    if (keyCode == 53) {
        if (self.owner) {
            [self.owner close];
            return;
        }
    }
    [super keyDown:event];
}

@end

@implementation MirrorAppLauncherPopoverController

- (instancetype)initWithController:(struct sc_controller *)controller {
    self = [super init];
    if (self) {
        _controller = controller;
        _allApps = @[];
        _filteredApps = @[];
    }
    return self;
}

- (void)dealloc {
    _onLaunchVirtualDisplay = nil;
}

- (void)ensurePopoverBuilt {
    if (_popover) {
        return;
    }

    NSViewController *vc = [[NSViewController alloc] init];
    const CGFloat width = 360.0;
    const CGFloat height = 400.0;
    MirrorAppLauncherRootView *root = [[MirrorAppLauncherRootView alloc] initWithFrame:NSMakeRect(0, 0, width, height)];
    root.owner = self;
    root.material = sc_prefers_reduced_transparency()
                        ? NSVisualEffectMaterialWindowBackground
                        : NSVisualEffectMaterialHUDWindow;
    root.blendingMode = NSVisualEffectBlendingModeBehindWindow;
    root.state = NSVisualEffectStateActive;

    _searchField = [[NSTextField alloc] initWithFrame:NSMakeRect(14, height - 42, width - 28, 28)];
    _searchField.placeholderString = @"Search Android apps…";
    _searchField.font = [NSFont systemFontOfSize:14.0 weight:NSFontWeightRegular];
    _searchField.bezeled = YES;
    _searchField.bezelStyle = NSTextFieldRoundedBezel;
    _searchField.focusRingType = NSFocusRingTypeNone;
    _searchField.delegate = self;
    [root addSubview:_searchField];

    NSBox *divider = [[NSBox alloc] initWithFrame:NSMakeRect(0, height - 50, width, 1)];
    divider.boxType = NSBoxSeparator;
    [root addSubview:divider];

    NSScrollView *scrollView = [[NSScrollView alloc] initWithFrame:NSMakeRect(0, 28, width, height - 78)];
    scrollView.hasVerticalScroller = YES;
    scrollView.borderType = NSNoBorder;
    scrollView.drawsBackground = NO;

    _tableView = [[NSTableView alloc] initWithFrame:scrollView.bounds];
    _tableView.headerView = nil;
    _tableView.rowHeight = 36.0;
    _tableView.backgroundColor = [NSColor clearColor];
    _tableView.style = NSTableViewStyleInset;
    _tableView.dataSource = self;
    _tableView.delegate = self;
    _tableView.target = self;
    _tableView.doubleAction = @selector(onRowDoubleClicked:);

    NSTableColumn *col = [[NSTableColumn alloc] initWithIdentifier:@"app"];
    col.width = width - 24;
    [_tableView addTableColumn:col];

    scrollView.documentView = _tableView;
    [root addSubview:scrollView];

    NSBox *bottomDiv = [[NSBox alloc] initWithFrame:NSMakeRect(0, 27, width, 1)];
    bottomDiv.boxType = NSBoxSeparator;
    [root addSubview:bottomDiv];

    _spinner = [[NSProgressIndicator alloc] initWithFrame:NSMakeRect(12, 6, 14, 14)];
    _spinner.style = NSProgressIndicatorStyleSpinning;
    _spinner.controlSize = NSControlSizeSmall;
    _spinner.displayedWhenStopped = NO;
    [root addSubview:_spinner];

    _hintLabel = [NSTextField labelWithString:@"↵ Launch  •  ⌘↵ Virtual Display"];
    _hintLabel.font = [NSFont systemFontOfSize:10.5 weight:NSFontWeightMedium];
    _hintLabel.textColor = [NSColor secondaryLabelColor];
    _hintLabel.alignment = NSTextAlignmentRight;
    _hintLabel.frame = NSMakeRect(32, 6, width - 46, 15);
    [root addSubview:_hintLabel];

    vc.view = root;
    _popover = [[NSPopover alloc] init];
    _popover.contentViewController = vc;
    _popover.behavior = NSPopoverBehaviorTransient;
    _popover.animates = YES;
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
    s_activeAppLauncher = self;
    NSRect rect = NSMakeRect((anchorView.bounds.size.width - 10) * 0.5,
                             anchorView.bounds.size.height - 54, 10, 10);
    [_popover showRelativeToRect:rect ofView:anchorView preferredEdge:NSRectEdgeMinY];
    [_popover.contentViewController.view.window makeFirstResponder:_searchField];
    [self requestAppList];
}

- (void)close {
    if (_popover.isShown) {
        [_popover close];
    }
}

- (void)detachController {
    _controller = NULL;
}

- (void)requestAppList {
    if (!_controller) {
        _hintLabel.stringValue = @"Not connected";
        return;
    }
    NSTimeInterval now = [NSDate timeIntervalSinceReferenceDate];
    if (_allApps.count > 0 && (now - _lastFetchTime) < 2.0) {
        [_spinner stopAnimation:nil];
        return;
    }
    uint32_t reqId = atomic_fetch_add(&s_nextAppListReqId, 1);
    _latestRequestId = reqId;
    _lastFetchTime = now;
    _hintLabel.stringValue = @"↵ Launch  •  ⌘↵ Virtual Display";
    [_spinner startAnimation:nil];

    struct sc_control_msg msg = {
        .type = SC_CONTROL_MSG_TYPE_LIST_APPS,
        .list_apps = { .request_id = reqId },
    };
    if (!sc_controller_push_msg(_controller, &msg)) {
        [_spinner stopAnimation:nil];
        _hintLabel.stringValue = @"Failed to query apps";
        return;
    }

    __weak MirrorAppLauncherPopoverController *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3 * NSEC_PER_SEC)),
                   dispatch_get_main_queue(), ^{
        MirrorAppLauncherPopoverController *strongSelf = weakSelf;
        if (strongSelf && strongSelf.latestRequestId == reqId) {
            [strongSelf.spinner stopAnimation:nil];
        }
    });
}

- (void)handleAppListJson:(NSString *)json requestId:(uint32_t)requestId {
    if (requestId != _latestRequestId) {
        return;
    }
    [_spinner stopAnimation:nil];
    NSData *data = [json dataUsingEncoding:NSUTF8StringEncoding];
    if (!data) {
        return;
    }
    id parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    NSArray *arr = nil;
    if ([parsed isKindOfClass:[NSArray class]]) {
        arr = (NSArray *)parsed;
    } else if ([parsed isKindOfClass:[NSDictionary class]] && [parsed[@"apps"] isKindOfClass:[NSArray class]]) {
        arr = parsed[@"apps"];
    }
    if (!arr) {
        return;
    }

    NSMutableArray<MirrorAppEntry *> *entries = [NSMutableArray arrayWithCapacity:arr.count];
    for (id obj in arr) {
        if (![obj isKindOfClass:[NSDictionary class]]) {
            continue;
        }
        NSDictionary *d = (NSDictionary *)obj;
        NSString *name = [d[@"name"] isKindOfClass:[NSString class]] ? d[@"name"] : nil;
        NSString *pkg = [d[@"package"] isKindOfClass:[NSString class]] ? d[@"package"] : nil;
        if (!pkg) {
            pkg = [d[@"packageName"] isKindOfClass:[NSString class]] ? d[@"packageName"] : nil;
        }
        if (name.length == 0 && pkg.length == 0) {
            continue;
        }
        MirrorAppEntry *entry = [[MirrorAppEntry alloc] init];
        entry.name = name ?: pkg;
        entry.packageName = pkg ?: name;
        entry.isSystem = [d[@"system"] boolValue];
        [entries addObject:entry];
    }
    [entries sortUsingComparator:^NSComparisonResult(MirrorAppEntry *a, MirrorAppEntry *b) {
        return [a.name localizedCaseInsensitiveCompare:b.name];
    }];
    _allApps = entries;
    [self applySearchFilter];
}

- (void)applySearchFilter {
    NSString *q = [_searchField.stringValue stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (q.length == 0) {
        _filteredApps = _allApps;
    } else {
        NSMutableArray<MirrorAppEntry *> *matches = [NSMutableArray array];
        for (MirrorAppEntry *entry in _allApps) {
            NSInteger sName = fuzzy_score(q, entry.name);
            NSInteger sPkg = fuzzy_score(q, entry.packageName) / 2;
            NSInteger best = MAX(sName, sPkg);
            if (best > 0) {
                entry.matchScore = best;
                [matches addObject:entry];
            }
        }
        [matches sortUsingComparator:^NSComparisonResult(MirrorAppEntry *a, MirrorAppEntry *b) {
            if (a.matchScore != b.matchScore) {
                return (a.matchScore > b.matchScore) ? NSOrderedAscending : NSOrderedDescending;
            }
            return [a.name localizedCaseInsensitiveCompare:b.name];
        }];
        _filteredApps = matches;
    }
    [_tableView reloadData];
    if (_filteredApps.count > 0) {
        [_tableView selectRowIndexes:[NSIndexSet indexSetWithIndex:0] byExtendingSelection:NO];
    }
}

- (void)launchSelectedAppInVirtualDisplay:(BOOL)virtualDisplay {
    NSInteger row = _tableView.selectedRow;
    if (row < 0 || row >= (NSInteger)_filteredApps.count) {
        return;
    }
    MirrorAppEntry *entry = _filteredApps[(NSUInteger)row];
    ui_haptics_play_tap();
    [self close];

    if (virtualDisplay && _onLaunchVirtualDisplay) {
        _onLaunchVirtualDisplay(entry.packageName, entry.name);
        return;
    }

    if (_controller && entry.packageName.length > 0) {
        char *dup = strdup(entry.packageName.UTF8String);
        if (dup) {
            struct sc_control_msg msg = {
                .type = SC_CONTROL_MSG_TYPE_START_APP,
                .start_app = { .name = dup },
            };
            if (!sc_controller_push_msg(_controller, &msg)) {
                free(dup);
            }
        }
    }
}

- (void)onRowDoubleClicked:(id)sender {
    (void)sender;
    BOOL cmdDown = (([NSEvent modifierFlags] & NSEventModifierFlagCommand) != 0);
    [self launchSelectedAppInVirtualDisplay:cmdDown];
}

#pragma mark - NSTextFieldDelegate

- (void)controlTextDidChange:(NSNotification *)obj {
    if (obj.object == _searchField) {
        [self applySearchFilter];
    }
}

- (BOOL)control:(NSControl *)control textView:(NSTextView *)textView doCommandBySelector:(SEL)commandSelector {
    (void)control;
    (void)textView;
    if (commandSelector == @selector(moveDown:)) {
        NSInteger next = MIN((NSInteger)_filteredApps.count - 1, _tableView.selectedRow + 1);
        if (next >= 0) {
            [_tableView selectRowIndexes:[NSIndexSet indexSetWithIndex:(NSUInteger)next] byExtendingSelection:NO];
            [_tableView scrollRowToVisible:next];
        }
        return YES;
    }
    if (commandSelector == @selector(moveUp:)) {
        NSInteger prev = MAX(0, _tableView.selectedRow - 1);
        if (_filteredApps.count > 0) {
            [_tableView selectRowIndexes:[NSIndexSet indexSetWithIndex:(NSUInteger)prev] byExtendingSelection:NO];
            [_tableView scrollRowToVisible:prev];
        }
        return YES;
    }
    if (commandSelector == @selector(insertNewline:)) {
        BOOL cmdDown = (([NSEvent modifierFlags] & NSEventModifierFlagCommand) != 0);
        [self launchSelectedAppInVirtualDisplay:cmdDown];
        return YES;
    }
    if (commandSelector == @selector(cancelOperation:)) {
        [self close];
        return YES;
    }
    return NO;
}

#pragma mark - NSTableViewDataSource & Delegate

- (NSInteger)numberOfRowsInTableView:(NSTableView *)tableView {
    (void)tableView;
    return (NSInteger)_filteredApps.count;
}

- (NSView *)tableView:(NSTableView *)tableView viewForTableColumn:(NSTableColumn *)tableColumn row:(NSInteger)row {
    (void)tableColumn;
    MirrorAppEntry *entry = _filteredApps[(NSUInteger)row];
    NSTableCellView *cell = [tableView makeViewWithIdentifier:@"AppCell" owner:self];
    if (!cell) {
        cell = [[NSTableCellView alloc] initWithFrame:NSMakeRect(0, 0, 336, 36)];
        cell.identifier = @"AppCell";

        NSTextField *nameField = [NSTextField labelWithString:@""];
        nameField.font = [NSFont systemFontOfSize:12.5 weight:NSFontWeightMedium];
        nameField.lineBreakMode = NSLineBreakByTruncatingTail;
        nameField.frame = NSMakeRect(10, 17, 316, 16);
        [cell addSubview:nameField];
        cell.textField = nameField;

        NSTextField *pkgField = [NSTextField labelWithString:@""];
        pkgField.tag = 201;
        pkgField.font = [NSFont systemFontOfSize:10.0 weight:NSFontWeightRegular];
        pkgField.textColor = [NSColor secondaryLabelColor];
        pkgField.lineBreakMode = NSLineBreakByTruncatingMiddle;
        pkgField.frame = NSMakeRect(10, 3, 316, 13);
        [cell addSubview:pkgField];
    }
    cell.textField.stringValue = entry.name ?: @"";
    NSTextField *pkgField = [cell viewWithTag:201];
    pkgField.stringValue = entry.packageName ?: @"";
    return cell;
}

@end

void
ui_macos_on_app_list_received(uint32_t request_id, const char *json) {
    @autoreleasepool {
        NSString *jsonCopy = json ? [NSString stringWithUTF8String:json] : @"[]";
        dispatch_async(dispatch_get_main_queue(), ^{
            @autoreleasepool {
                MirrorAppLauncherPopoverController *launcher = s_activeAppLauncher;
                if (launcher) {
                    [launcher handleAppListJson:jsonCopy requestId:request_id];
                }
            }
        });
    }
}
