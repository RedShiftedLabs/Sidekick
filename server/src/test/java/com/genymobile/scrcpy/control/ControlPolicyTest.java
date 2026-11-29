package com.genymobile.scrcpy.control;

import org.junit.Assert;
import org.junit.Test;

public class ControlPolicyTest {

  @Test
  public void testParseGroups() {
    Assert.assertEquals(0, ControlPolicy.parseGroups(""));
    Assert.assertEquals(ControlPolicy.GROUP_CORE, ControlPolicy.parseGroups("core"));
    Assert.assertEquals(ControlPolicy.GROUP_CORE | ControlPolicy.GROUP_CLIPBOARD,
                        ControlPolicy.parseGroups("core, clipboard"));
    Assert.assertEquals(ControlPolicy.GROUP_ALL, ControlPolicy.parseGroups("all"));
    Assert.assertEquals(ControlPolicy.GROUP_ALL, ControlPolicy.parseGroups("core,clipboard,uhid,app"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void testParseGroupsRejectsUnknown() {
    ControlPolicy.parseGroups("core,bogus");
  }

  @Test(expected = IllegalArgumentException.class)
  public void testParseGroupsRejectsNull() {
    ControlPolicy.parseGroups(null);
  }

  @Test
  public void testIsAllowedDisplayMode() {
    ControlPolicy coreOnly = new ControlPolicy(ControlPolicy.GROUP_CORE, false);
    Assert.assertTrue(coreOnly.isAllowed(ControlMessage.TYPE_INJECT_TOUCH_EVENT));
    Assert.assertTrue(coreOnly.isAllowed(ControlMessage.TYPE_SET_DISPLAY_POWER));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_GET_CLIPBOARD));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_UHID_CREATE));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_START_APP));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_SCAN_FILE));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_CAMERA_SET_TORCH));

    ControlPolicy all = ControlPolicy.allowAll(false);
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_GET_CLIPBOARD));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_UHID_CREATE));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_START_APP));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_SCAN_FILE));
    // Camera messages rejected in display mode even when GROUP_ALL is set
    Assert.assertFalse(all.isAllowed(ControlMessage.TYPE_CAMERA_SET_TORCH));
    Assert.assertFalse(all.isAllowed(99));
  }

  @Test
  public void testIsAllowedCameraMode() {
    ControlPolicy cameraAll = ControlPolicy.allowAll(true);
    Assert.assertTrue(cameraAll.isAllowed(ControlMessage.TYPE_RESET_VIDEO));
    Assert.assertTrue(cameraAll.isAllowed(ControlMessage.TYPE_CAMERA_SET_TORCH));
    Assert.assertTrue(cameraAll.isAllowed(ControlMessage.TYPE_CAMERA_ZOOM_IN));
    Assert.assertTrue(cameraAll.isAllowed(ControlMessage.TYPE_CAMERA_ZOOM_OUT));
    Assert.assertFalse(cameraAll.isAllowed(ControlMessage.TYPE_INJECT_TOUCH_EVENT));
    Assert.assertFalse(cameraAll.isAllowed(ControlMessage.TYPE_START_APP));

    ControlPolicy cameraNone = new ControlPolicy(0, true);
    Assert.assertTrue(cameraNone.isAllowed(ControlMessage.TYPE_RESET_VIDEO));
    Assert.assertFalse(cameraNone.isAllowed(ControlMessage.TYPE_CAMERA_SET_TORCH));
  }

  @Test
  public void testAppNameValidation() {
    Assert.assertTrue(ControlPolicy.isValidAppName("org.mozilla.firefox"));
    Assert.assertTrue(ControlPolicy.isValidAppName("+org.mozilla.firefox"));
    Assert.assertTrue(ControlPolicy.isValidAppName("?Firefox Nightly"));
    Assert.assertTrue(ControlPolicy.isValidAppName("+?Firefox"));

    Assert.assertFalse(ControlPolicy.isValidAppName(null));
    Assert.assertFalse(ControlPolicy.isValidAppName(""));
    Assert.assertFalse(ControlPolicy.isValidAppName("+"));
    Assert.assertFalse(ControlPolicy.isValidAppName("?"));
    Assert.assertFalse(ControlPolicy.isValidAppName("+?"));
    Assert.assertFalse(ControlPolicy.isValidAppName("com.example; rm -rf /"));
    Assert.assertFalse(ControlPolicy.isValidAppName("com.example/MainActivity"));
    Assert.assertFalse(ControlPolicy.isValidAppName("?bad\nlabel"));
  }

  @Test
  public void testSharedStorageCheck() {
    Assert.assertTrue(ControlPolicy.isUnderSharedStorage("/storage/emulated/0/Download/photo.jpg"));
    Assert.assertTrue(ControlPolicy.isUnderSharedStorage("/storage/emulated/10/DCIM/a.png"));

    Assert.assertFalse(ControlPolicy.isUnderSharedStorage("/storage/emulated/0"));
    Assert.assertFalse(ControlPolicy.isUnderSharedStorage("/storage/emulated/0/"));
    Assert.assertFalse(ControlPolicy.isUnderSharedStorage("/storage/emulated/abc/foo"));
    Assert.assertFalse(ControlPolicy.isUnderSharedStorage("/data/local/tmp/secret"));
    Assert.assertFalse(ControlPolicy.isUnderSharedStorage("/etc/passwd"));
  }

  @Test
  public void testValidateScanFilePathRejectsBadInputs() {
    Assert.assertNull(ControlPolicy.validateScanFilePath(null));
    Assert.assertNull(ControlPolicy.validateScanFilePath(""));
    Assert.assertNull(ControlPolicy.validateScanFilePath("relative/path"));
    Assert.assertNull(ControlPolicy.validateScanFilePath("/storage/emulated/0/a\0b"));
    Assert.assertNull(ControlPolicy.validateScanFilePath("/storage/emulated/0/../../data/local/tmp/x"));
    Assert.assertNull(ControlPolicy.validateScanFilePath("/data/local/tmp/foo"));
  }

  @Test
  public void testDisplaySizeValidation() {
    Assert.assertTrue(ControlPolicy.isValidDisplaySize(1, 1));
    Assert.assertTrue(ControlPolicy.isValidDisplaySize(1920, 1080));
    Assert.assertTrue(ControlPolicy.isValidDisplaySize(16384, 16384));

    Assert.assertFalse(ControlPolicy.isValidDisplaySize(0, 1080));
    Assert.assertFalse(ControlPolicy.isValidDisplaySize(1920, 0));
    Assert.assertFalse(ControlPolicy.isValidDisplaySize(-1, 1080));
    Assert.assertFalse(ControlPolicy.isValidDisplaySize(16385, 1080));
    Assert.assertFalse(ControlPolicy.isValidDisplaySize(1920, 16385));
  }

  @Test
  public void testFileTransferPolicyAndValidation() {
    ControlPolicy coreOnly = new ControlPolicy(ControlPolicy.GROUP_CORE, false);
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_FILE_BEGIN));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_FILE_CHUNK));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_FILE_END));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_FILE_LIST));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_FILE_PULL));

    ControlPolicy all = ControlPolicy.allowAll(false);
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_FILE_BEGIN));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_FILE_CHUNK));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_FILE_END));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_FILE_LIST));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_FILE_PULL));

    Assert.assertTrue(ControlPolicy.isValidFileName("photo.png"));
    Assert.assertFalse(ControlPolicy.isValidFileName(null));
    Assert.assertFalse(ControlPolicy.isValidFileName(""));
    Assert.assertFalse(ControlPolicy.isValidFileName(".."));
    Assert.assertFalse(ControlPolicy.isValidFileName("a/b.png"));
    Assert.assertFalse(ControlPolicy.isValidFileName("a\\b.png"));

    StringBuilder longPath = new StringBuilder("/storage/emulated/0/Download/");
    for (int i = 0; i < 300; ++i) {
      longPath.append('a');
    }
    Assert.assertEquals(longPath.toString(), ControlPolicy.validateFilePath(longPath.toString()));
    Assert.assertNull(ControlPolicy.validateFilePath("/storage/emulated/0/../../data/local/tmp/secret"));
    Assert.assertNull(ControlPolicy.validateFilePath("/data/local/tmp/foo"));
  }

  @Test
  public void testListAppsAndFileThumbPolicyAndCooldown() {
    ControlPolicy coreOnly = new ControlPolicy(ControlPolicy.GROUP_CORE, false);
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_LIST_APPS));
    Assert.assertFalse(coreOnly.isAllowed(ControlMessage.TYPE_GET_FILE_THUMB));

    ControlPolicy cameraAll = ControlPolicy.allowAll(true);
    Assert.assertFalse(cameraAll.isAllowed(ControlMessage.TYPE_LIST_APPS));
    Assert.assertFalse(cameraAll.isAllowed(ControlMessage.TYPE_GET_FILE_THUMB));

    ControlPolicy all = ControlPolicy.allowAll(false);
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_LIST_APPS));
    Assert.assertTrue(all.isAllowed(ControlMessage.TYPE_GET_FILE_THUMB));

    Assert.assertTrue(all.allowListAppsRequest(1000L));
    Assert.assertFalse(all.allowListAppsRequest(1000L + ControlPolicy.LIST_APPS_COOLDOWN_MS - 1));
    Assert.assertTrue(all.allowListAppsRequest(1000L + ControlPolicy.LIST_APPS_COOLDOWN_MS));

    Assert.assertEquals("/storage/emulated/0/DCIM/a.jpg",
        ControlPolicy.validateFileThumbPath("/storage/emulated/0/DCIM/a.jpg"));
    Assert.assertNull(ControlPolicy.validateFileThumbPath("/data/local/tmp/secret.jpg"));
  }
}
