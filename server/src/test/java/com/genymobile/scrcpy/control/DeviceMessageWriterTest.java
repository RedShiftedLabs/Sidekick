package com.genymobile.scrcpy.control;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class DeviceMessageWriterTest {

  @Test
  public void testSerializeClipboard() throws IOException {
    String text = "aéûoç";
    byte[] data = text.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(DeviceMessage.TYPE_CLIPBOARD);
    dos.writeInt(data.length);
    dos.write(data);
    byte[] expected = bos.toByteArray();

    bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    DeviceMessage msg = DeviceMessage.createClipboard(text);
    writer.write(msg);

    byte[] actual = bos.toByteArray();

    Assert.assertArrayEquals(expected, actual);
  }

  @Test
  public void testSerializeAckSetClipboard() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(DeviceMessage.TYPE_ACK_CLIPBOARD);
    dos.writeLong(0x0102030405060708L);
    byte[] expected = bos.toByteArray();

    bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    DeviceMessage msg = DeviceMessage.createAckClipboard(0x0102030405060708L);
    writer.write(msg);

    byte[] actual = bos.toByteArray();

    Assert.assertArrayEquals(expected, actual);
  }

  @Test
  public void testSerializeUhidOutput() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(bos);
    dos.writeByte(DeviceMessage.TYPE_UHID_OUTPUT);
    dos.writeShort(42); // id
    byte[] data = {1, 2, 3, 4, 5};
    dos.writeShort(data.length);
    dos.write(data);
    byte[] expected = bos.toByteArray();

    bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    DeviceMessage msg = DeviceMessage.createUhidOutput(42, data);
    writer.write(msg);

    byte[] actual = bos.toByteArray();

    Assert.assertArrayEquals(expected, actual);
  }

  @Test
  public void testSerializeFileTransferMessages() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    writer.write(DeviceMessage.createFileBegin(7, 12345L, "hello.txt"));
    writer.write(DeviceMessage.createFileChunk(7, new byte[] {10, 20, 30}));
    writer.write(DeviceMessage.createFileEnd(7, false));
    writer.write(DeviceMessage.createFileList(99, "[{\"name\":\"a.png\"}]"));

    byte[] bytes = bos.toByteArray();
    java.io.DataInputStream dis = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));

    Assert.assertEquals(DeviceMessage.TYPE_FILE_BEGIN, dis.readUnsignedByte());
    Assert.assertEquals(7, dis.readInt());
    Assert.assertEquals(12345L, dis.readLong());
    int nameLen = dis.readUnsignedByte();
    byte[] nameBuf = new byte[nameLen];
    dis.readFully(nameBuf);
    Assert.assertEquals("hello.txt", new String(nameBuf, StandardCharsets.UTF_8));

    Assert.assertEquals(DeviceMessage.TYPE_FILE_CHUNK, dis.readUnsignedByte());
    Assert.assertEquals(7, dis.readInt());
    int chunkLen = dis.readInt();
    byte[] chunkBuf = new byte[chunkLen];
    dis.readFully(chunkBuf);
    Assert.assertArrayEquals(new byte[] {10, 20, 30}, chunkBuf);

    Assert.assertEquals(DeviceMessage.TYPE_FILE_END, dis.readUnsignedByte());
    Assert.assertEquals(7, dis.readInt());
    Assert.assertFalse(dis.readBoolean());

    Assert.assertEquals(DeviceMessage.TYPE_FILE_LIST, dis.readUnsignedByte());
    Assert.assertEquals(99, dis.readInt());
    int jsonLen = dis.readInt();
    byte[] jsonBuf = new byte[jsonLen];
    dis.readFully(jsonBuf);
    Assert.assertEquals("[{\"name\":\"a.png\"}]", new String(jsonBuf, StandardCharsets.UTF_8));
    Assert.assertEquals(-1, dis.read());
  }

  @Test
  public void testSerializeVibrate() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    writer.write(DeviceMessage.createVibrate(true));
    writer.write(DeviceMessage.createVibrate(false));

    byte[] expected = new byte[] {
        DeviceMessage.TYPE_VIBRATE, 1,
        DeviceMessage.TYPE_VIBRATE, 0,
    };
    Assert.assertArrayEquals(expected, bos.toByteArray());
  }

  @Test
  public void testSerializeAppListAndFileThumb() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    DeviceMessageWriter writer = new DeviceMessageWriter(bos);

    String appsJson = "[{\"package\":\"com.example\",\"name\":\"Example\",\"system\":false}]";
    byte[] thumbData = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

    writer.write(DeviceMessage.createAppList(7, appsJson));
    writer.write(DeviceMessage.createFileThumb(42, thumbData));

    java.io.DataInputStream dis = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bos.toByteArray()));

    Assert.assertEquals(DeviceMessage.TYPE_APP_LIST, dis.readUnsignedByte());
    Assert.assertEquals(7, dis.readInt());
    int jsonLen = dis.readInt();
    byte[] jsonBuf = new byte[jsonLen];
    dis.readFully(jsonBuf);
    Assert.assertEquals(appsJson, new String(jsonBuf, StandardCharsets.UTF_8));

    Assert.assertEquals(DeviceMessage.TYPE_FILE_THUMB, dis.readUnsignedByte());
    Assert.assertEquals(42, dis.readInt());
    int dataLen = dis.readInt();
    byte[] dataBuf = new byte[dataLen];
    dis.readFully(dataBuf);
    Assert.assertArrayEquals(thumbData, dataBuf);
    Assert.assertEquals(-1, dis.read());
  }
}
