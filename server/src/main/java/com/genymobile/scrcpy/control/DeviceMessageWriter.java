package com.genymobile.scrcpy.control;

import com.genymobile.scrcpy.util.StringUtils;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class DeviceMessageWriter {

    private static final int MESSAGE_MAX_SIZE = 1 << 18; // 256k
    public static final int CLIPBOARD_TEXT_MAX_LENGTH = MESSAGE_MAX_SIZE - 5; // type: 1 byte; length: 4 bytes
    public static final int FILE_NAME_MAX_LENGTH = 255;

    private final DataOutputStream dos;

    public DeviceMessageWriter(OutputStream rawOutputStream) {
        dos = new DataOutputStream(new BufferedOutputStream(rawOutputStream));
    }

    public void write(DeviceMessage msg) throws IOException {
        int type = msg.getType();
        dos.writeByte(type);
        switch (type) {
            case DeviceMessage.TYPE_CLIPBOARD:
                writeClipboard(msg);
                break;
            case DeviceMessage.TYPE_ACK_CLIPBOARD:
                dos.writeLong(msg.getSequence());
                break;
            case DeviceMessage.TYPE_UHID_OUTPUT:
                writeUhidOutput(msg);
                break;
            case DeviceMessage.TYPE_FILE_BEGIN:
                writeFileBegin(msg);
                break;
            case DeviceMessage.TYPE_FILE_CHUNK:
                writeFileChunk(msg);
                break;
            case DeviceMessage.TYPE_FILE_END:
                dos.writeInt(msg.getId());
                dos.writeBoolean(msg.getFlag());
                break;
            case DeviceMessage.TYPE_FILE_LIST:
                writeFileList(msg);
                break;
            case DeviceMessage.TYPE_VIBRATE:
                dos.writeBoolean(msg.getFlag());
                break;
            case DeviceMessage.TYPE_APP_LIST:
                writeAppList(msg);
                break;
            case DeviceMessage.TYPE_FILE_THUMB:
                writeFileThumb(msg);
                break;
            default:
                throw new ControlProtocolException("Unknown event type: " + type);
        }
        dos.flush();
    }

    private void writeClipboard(DeviceMessage msg) throws IOException {
        String text = msg.getText();
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int len = StringUtils.getUtf8TruncationIndex(raw, CLIPBOARD_TEXT_MAX_LENGTH);
        dos.writeInt(len);
        dos.write(raw, 0, len);
    }

    private void writeUhidOutput(DeviceMessage msg) throws IOException {
        dos.writeShort(msg.getId());
        byte[] data = msg.getData();
        dos.writeShort(data.length);
        dos.write(data);
    }

    private void writeFileBegin(DeviceMessage msg) throws IOException {
        dos.writeInt(msg.getId());
        dos.writeLong(msg.getSequence());
        byte[] rawName = msg.getText().getBytes(StandardCharsets.UTF_8);
        int nameLen = StringUtils.getUtf8TruncationIndex(rawName, FILE_NAME_MAX_LENGTH);
        dos.writeByte(nameLen);
        dos.write(rawName, 0, nameLen);
    }

    private void writeFileChunk(DeviceMessage msg) throws IOException {
        dos.writeInt(msg.getId());
        byte[] chunk = msg.getData();
        dos.writeInt(chunk.length);
        dos.write(chunk);
    }

    private void writeFileList(DeviceMessage msg) throws IOException {
        dos.writeInt(msg.getId());
        String json = msg.getText() != null ? msg.getText() : "[]";
        byte[] rawJson = json.getBytes(StandardCharsets.UTF_8);
        int maxJsonLen = MESSAGE_MAX_SIZE - 9;
        int jsonLen = StringUtils.getUtf8TruncationIndex(rawJson, maxJsonLen);
        dos.writeInt(jsonLen);
        dos.write(rawJson, 0, jsonLen);
    }

    private void writeAppList(DeviceMessage msg) throws IOException {
        dos.writeInt(msg.getId());
        String json = msg.getText() != null ? msg.getText() : "[]";
        byte[] rawJson = json.getBytes(StandardCharsets.UTF_8);
        int maxJsonLen = MESSAGE_MAX_SIZE - 9; // type(1) + request_id(4) + length(4)
        int jsonLen = StringUtils.getUtf8TruncationIndex(rawJson, maxJsonLen);
        dos.writeInt(jsonLen);
        dos.write(rawJson, 0, jsonLen);
    }

    private void writeFileThumb(DeviceMessage msg) throws IOException {
        dos.writeInt(msg.getId());
        byte[] data = msg.getData();
        if (data == null) {
            dos.writeInt(0);
        } else {
            int dataLen = Math.min(data.length, ControlPolicy.FILE_THUMB_MAX_BYTES);
            dos.writeInt(dataLen);
            dos.write(data, 0, dataLen);
        }
    }
}
