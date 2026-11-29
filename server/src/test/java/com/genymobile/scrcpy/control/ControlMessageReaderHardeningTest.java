package com.genymobile.scrcpy.control;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class ControlMessageReaderHardeningTest {

  @Test
  public void testPolicyRejectsDisallowedTypeBeforeParsingPayload() throws IOException {
    // Send ONLY the 1-byte type for TYPE_START_APP (no payload bytes at all!)
    // If the reader tried to parse the payload before checking policy, it would throw EOFException instead.
    byte[] packet = new byte[] {(byte) ControlMessage.TYPE_START_APP};
    ControlPolicy coreOnly = new ControlPolicy(ControlPolicy.GROUP_CORE, false);
    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(packet), coreOnly);

    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("not allowed"));
    }
  }

  @Test
  public void testRejectsOversizedInjectTextLengthBeforeAllocating() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_INJECT_TEXT);
    dos.writeInt(ControlPolicy.INJECT_TEXT_MAX_BYTES + 1);
    // No payload bytes needed: must reject on length check immediately

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid buffer length"));
    }
  }

  @Test
  public void testRejectsNegativeIntLength() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_SET_CLIPBOARD);
    dos.writeLong(1L);
    dos.writeByte(0);
    dos.writeInt(0x80000001); // negative int if signed, 2 GiB if unsigned

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid buffer length"));
    }
  }

  @Test
  public void testRejectsOversizedUhidReportDesc() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_UHID_CREATE);
    dos.writeShort(1); // id
    dos.writeShort(0); // vendor
    dos.writeShort(0); // product
    dos.writeByte(0); // empty name
    dos.writeShort(ControlPolicy.UHID_REPORT_DESC_MAX_BYTES + 1);

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid buffer length"));
    }
  }

  @Test
  public void testRejectsOversizedUhidInput() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_UHID_INPUT);
    dos.writeShort(1);
    dos.writeShort(ControlPolicy.UHID_INPUT_MAX_BYTES + 1);

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid buffer length"));
    }
  }

  @Test
  public void testRejectsInvalidStartAppName() throws IOException {
    byte[] bad = "com.evil;id".getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_START_APP);
    dos.writeByte(bad.length);
    dos.write(bad);

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid app name"));
    }
  }

  @Test
  public void testRejectsInvalidResizeDisplayDimensions() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_RESIZE_DISPLAY);
    dos.writeShort(0);
    dos.writeShort(1080);

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid display size"));
    }
  }

  @Test
  public void testRejectsOversizedScanFilePath() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_SCAN_FILE);
    dos.writeInt(ControlPolicy.SCAN_FILE_PATH_MAX_BYTES + 1);

    ControlMessageReader reader = new ControlMessageReader(new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));
    try {
      reader.read();
      Assert.fail("Expected ControlProtocolException");
    } catch (ControlProtocolException e) {
      Assert.assertTrue(e.getMessage().contains("Invalid buffer length"));
    }
  }

  @Test
  public void testReadsListAppsAndGetFileThumb() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(ControlMessage.TYPE_LIST_APPS);
    dos.writeInt(7);
    dos.writeByte(ControlMessage.TYPE_GET_FILE_THUMB);
    dos.writeInt(42);
    byte[] pathBytes = "/storage/emulated/0/DCIM/test.jpg".getBytes(StandardCharsets.UTF_8);
    dos.writeInt(pathBytes.length);
    dos.write(pathBytes);

    ControlMessageReader reader = new ControlMessageReader(
      new ByteArrayInputStream(bos.toByteArray()),
      ControlPolicy.allowAll(false));

    ControlMessage listApps = reader.read();
    Assert.assertEquals(ControlMessage.TYPE_LIST_APPS, listApps.getType());
    Assert.assertEquals(7, listApps.getId());

    ControlMessage getThumb = reader.read();
    Assert.assertEquals(ControlMessage.TYPE_GET_FILE_THUMB, getThumb.getType());
    Assert.assertEquals(42, getThumb.getId());
    Assert.assertEquals("/storage/emulated/0/DCIM/test.jpg", getThumb.getText());
  }
}
