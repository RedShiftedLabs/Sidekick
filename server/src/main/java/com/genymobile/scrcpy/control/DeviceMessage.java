package com.genymobile.scrcpy.control;

public final class DeviceMessage {

    public static final int TYPE_CLIPBOARD = 0;
    public static final int TYPE_ACK_CLIPBOARD = 1;
    public static final int TYPE_UHID_OUTPUT = 2;
    public static final int TYPE_FILE_BEGIN = 3;
    public static final int TYPE_FILE_CHUNK = 4;
    public static final int TYPE_FILE_END = 5;
    public static final int TYPE_FILE_LIST = 6;
    public static final int TYPE_VIBRATE = 7;
    public static final int TYPE_APP_LIST = 8;
    public static final int TYPE_FILE_THUMB = 9;

    private int type;
    private String text;
    private long sequence;
    private int id;
    private byte[] data;
    private boolean flag;

    private DeviceMessage() {
    }

    public static DeviceMessage createClipboard(String text) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_CLIPBOARD;
        event.text = text;
        return event;
    }

    public static DeviceMessage createAckClipboard(long sequence) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_ACK_CLIPBOARD;
        event.sequence = sequence;
        return event;
    }

    public static DeviceMessage createUhidOutput(int id, byte[] data) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_UHID_OUTPUT;
        event.id = id;
        event.data = data;
        return event;
    }

    public static DeviceMessage createFileBegin(int transferId, long totalSize, String fileName) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_FILE_BEGIN;
        event.id = transferId;
        event.sequence = totalSize;
        event.text = fileName;
        return event;
    }

    public static DeviceMessage createFileChunk(int transferId, byte[] data) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_FILE_CHUNK;
        event.id = transferId;
        event.data = data;
        return event;
    }

    public static DeviceMessage createFileEnd(int transferId, boolean cancel) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_FILE_END;
        event.id = transferId;
        event.flag = cancel;
        return event;
    }

    public static DeviceMessage createFileList(int requestId, String json) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_FILE_LIST;
        event.id = requestId;
        event.text = json;
        return event;
    }

    public static DeviceMessage createVibrate(boolean active) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_VIBRATE;
        event.flag = active;
        return event;
    }

    public static DeviceMessage createAppList(int requestId, String json) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_APP_LIST;
        event.id = requestId;
        event.text = json;
        return event;
    }

    public static DeviceMessage createFileThumb(int requestId, byte[] data) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_FILE_THUMB;
        event.id = requestId;
        event.data = data;
        return event;
    }

    public int getType() {
        return type;
    }

    public String getText() {
        return text;
    }

    public long getSequence() {
        return sequence;
    }

    public int getId() {
        return id;
    }

    public byte[] getData() {
        return data;
    }

    public boolean getFlag() {
        return flag;
    }
}
