package com.genymobile.scrcpy.control;

import com.genymobile.scrcpy.model.Position;
import com.genymobile.scrcpy.util.Binary;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class ControlMessageReader {

    public static final int CLIPBOARD_TEXT_MAX_LENGTH = ControlPolicy.CLIPBOARD_TEXT_MAX_BYTES;
    public static final int INJECT_TEXT_MAX_LENGTH = ControlPolicy.INJECT_TEXT_MAX_BYTES;

    private final DataInputStream dis;
    private final ControlPolicy policy;

    public ControlMessageReader(InputStream rawInputStream) {
        this(rawInputStream, null);
    }

    public ControlMessageReader(InputStream rawInputStream, ControlPolicy policy) {
        this.dis = new DataInputStream(new BufferedInputStream(rawInputStream));
        this.policy = policy;
    }

    public ControlMessage read() throws IOException {
        int type = dis.readUnsignedByte();
        if (policy != null && !policy.isAllowed(type)) {
            throw new ControlProtocolException("Control message type not allowed: " + type);
        }
        switch (type) {
            case ControlMessage.TYPE_INJECT_KEYCODE:
                return parseInjectKeycode();
            case ControlMessage.TYPE_INJECT_TEXT:
                return parseInjectText();
            case ControlMessage.TYPE_INJECT_TOUCH_EVENT:
                return parseInjectTouchEvent();
            case ControlMessage.TYPE_INJECT_SCROLL_EVENT:
                return parseInjectScrollEvent();
            case ControlMessage.TYPE_BACK_OR_SCREEN_ON:
                return parseBackOrScreenOnEvent();
            case ControlMessage.TYPE_GET_CLIPBOARD:
                return parseGetClipboard();
            case ControlMessage.TYPE_SET_CLIPBOARD:
                return parseSetClipboard();
            case ControlMessage.TYPE_SET_DISPLAY_POWER:
                return parseSetDisplayPower();
            case ControlMessage.TYPE_EXPAND_NOTIFICATION_PANEL:
            case ControlMessage.TYPE_EXPAND_SETTINGS_PANEL:
            case ControlMessage.TYPE_COLLAPSE_PANELS:
            case ControlMessage.TYPE_ROTATE_DEVICE:
            case ControlMessage.TYPE_OPEN_HARD_KEYBOARD_SETTINGS:
            case ControlMessage.TYPE_RESET_VIDEO:
            case ControlMessage.TYPE_CAMERA_ZOOM_IN:
            case ControlMessage.TYPE_CAMERA_ZOOM_OUT:
            case ControlMessage.TYPE_DISMISS_KEYGUARD:
                return ControlMessage.createEmpty(type);
            case ControlMessage.TYPE_LIST_APPS:
                return ControlMessage.createListApps(dis.readInt());
            case ControlMessage.TYPE_UHID_CREATE:
                return parseUhidCreate();
            case ControlMessage.TYPE_UHID_INPUT:
                return parseUhidInput();
            case ControlMessage.TYPE_UHID_DESTROY:
                return parseUhidDestroy();
            case ControlMessage.TYPE_START_APP:
                return parseStartApp();
            case ControlMessage.TYPE_CAMERA_SET_TORCH:
                return parseCameraSetTorch();
            case ControlMessage.TYPE_RESIZE_DISPLAY:
                return parseResizeDisplay();
            case ControlMessage.TYPE_SCAN_FILE:
                return parseScanFile();
            case ControlMessage.TYPE_FILE_BEGIN:
                return parseFileBegin();
            case ControlMessage.TYPE_FILE_CHUNK:
                return parseFileChunk();
            case ControlMessage.TYPE_FILE_END:
                return parseFileEnd();
            case ControlMessage.TYPE_FILE_LIST:
                return parseFileList();
            case ControlMessage.TYPE_FILE_PULL:
                return parseFilePull();
            case ControlMessage.TYPE_GET_FILE_THUMB:
                return parseGetFileThumb();
            default:
                throw new ControlProtocolException("Unknown event type: " + type);
        }
    }

    private ControlMessage parseInjectKeycode() throws IOException {
        int action = dis.readUnsignedByte();
        int keycode = dis.readInt();
        int repeat = dis.readInt();
        int metaState = dis.readInt();
        return ControlMessage.createInjectKeycode(action, keycode, repeat, metaState);
    }

    private int parseBufferLength(int sizeBytes, int maxLength) throws IOException {
        assert sizeBytes > 0 && sizeBytes <= 4;
        int value = 0;
        for (int i = 0; i < sizeBytes; ++i) {
            value = (value << 8) | dis.readUnsignedByte();
        }
        if (value < 0 || value > maxLength) {
            throw new ControlProtocolException("Invalid buffer length: " + value + " (max " + maxLength + ")");
        }
        return value;
    }

    private String parseString(int sizeBytes, int maxLength) throws IOException {
        assert sizeBytes > 0 && sizeBytes <= 4;
        byte[] data = parseByteArray(sizeBytes, maxLength);
        return new String(data, StandardCharsets.UTF_8);
    }

    private byte[] parseByteArray(int sizeBytes, int maxLength) throws IOException {
        int len = parseBufferLength(sizeBytes, maxLength);
        byte[] data = new byte[len];
        dis.readFully(data);
        return data;
    }

    private ControlMessage parseInjectText() throws IOException {
        String text = parseString(4, ControlPolicy.INJECT_TEXT_MAX_BYTES);
        return ControlMessage.createInjectText(text);
    }

    private ControlMessage parseInjectTouchEvent() throws IOException {
        int action = dis.readUnsignedByte();
        long pointerId = dis.readLong();
        Position position = parsePosition();
        float pressure = Binary.u16FixedPointToFloat(dis.readShort());
        int actionButton = dis.readInt();
        int buttons = dis.readInt();
        return ControlMessage.createInjectTouchEvent(action, pointerId, position, pressure, actionButton, buttons);
    }

    private ControlMessage parseInjectScrollEvent() throws IOException {
        Position position = parsePosition();
        // Binary.i16FixedPointToFloat() decodes values assuming the full range is [-1, 1], but the actual range is [-16, 16].
        float hScroll = Binary.i16FixedPointToFloat(dis.readShort()) * 16;
        float vScroll = Binary.i16FixedPointToFloat(dis.readShort()) * 16;
        int buttons = dis.readInt();
        return ControlMessage.createInjectScrollEvent(position, hScroll, vScroll, buttons);
    }

    private ControlMessage parseBackOrScreenOnEvent() throws IOException {
        int action = dis.readUnsignedByte();
        return ControlMessage.createBackOrScreenOn(action);
    }

    private ControlMessage parseGetClipboard() throws IOException {
        int copyKey = dis.readUnsignedByte();
        return ControlMessage.createGetClipboard(copyKey);
    }

    private ControlMessage parseSetClipboard() throws IOException {
        long sequence = dis.readLong();
        boolean paste = dis.readByte() != 0;
        String text = parseString(4, ControlPolicy.CLIPBOARD_TEXT_MAX_BYTES);
        return ControlMessage.createSetClipboard(sequence, text, paste);
    }

    private ControlMessage parseSetDisplayPower() throws IOException {
        boolean on = dis.readBoolean();
        return ControlMessage.createSetDisplayPower(on);
    }

    private ControlMessage parseUhidCreate() throws IOException {
        int id = dis.readUnsignedShort();
        int vendorId = dis.readUnsignedShort();
        int productId = dis.readUnsignedShort();
        String name = parseString(1, ControlPolicy.UHID_NAME_MAX_BYTES);
        byte[] data = parseByteArray(2, ControlPolicy.UHID_REPORT_DESC_MAX_BYTES);
        return ControlMessage.createUhidCreate(id, vendorId, productId, name, data);
    }

    private ControlMessage parseUhidInput() throws IOException {
        int id = dis.readUnsignedShort();
        byte[] data = parseByteArray(2, ControlPolicy.UHID_INPUT_MAX_BYTES);
        return ControlMessage.createUhidInput(id, data);
    }

    private ControlMessage parseUhidDestroy() throws IOException {
        int id = dis.readUnsignedShort();
        return ControlMessage.createUhidDestroy(id);
    }

    private ControlMessage parseStartApp() throws IOException {
        String name = parseString(1, ControlPolicy.START_APP_MAX_BYTES);
        if (!ControlPolicy.isValidAppName(name)) {
            throw new ControlProtocolException("Invalid app name");
        }
        return ControlMessage.createStartApp(name);
    }

    private ControlMessage parseCameraSetTorch() throws IOException {
        boolean on = dis.readBoolean();
        return ControlMessage.createCameraSetTorch(on);
    }

    private ControlMessage parseResizeDisplay() throws IOException {
        int width = dis.readUnsignedShort();
        int height = dis.readUnsignedShort();
        if (!ControlPolicy.isValidDisplaySize(width, height)) {
            throw new ControlProtocolException("Invalid display size: " + width + "x" + height);
        }
        return ControlMessage.createResizeDisplay(width, height);
    }

    private ControlMessage parseScanFile() throws IOException {
        String path = parseString(4, ControlPolicy.SCAN_FILE_PATH_MAX_BYTES);
        if (path.isEmpty() || path.indexOf('\0') != -1 || !path.startsWith("/")) {
            throw new ControlProtocolException("Invalid scan file path");
        }
        return ControlMessage.createScanFile(path);
    }

    private ControlMessage parseFileBegin() throws IOException {
        int transferId = dis.readInt();
        long totalSize = dis.readLong();
        String fileName = parseString(1, ControlPolicy.FILE_NAME_MAX_BYTES);
        if (totalSize < 0 || !ControlPolicy.isValidFileName(fileName)) {
            throw new ControlProtocolException("Invalid file transfer metadata");
        }
        return ControlMessage.createFileBegin(transferId, totalSize, fileName);
    }

    private ControlMessage parseFileChunk() throws IOException {
        int transferId = dis.readInt();
        byte[] data = parseByteArray(4, ControlPolicy.FILE_CHUNK_MAX_BYTES);
        return ControlMessage.createFileChunk(transferId, data);
    }

    private ControlMessage parseFileEnd() throws IOException {
        int transferId = dis.readInt();
        boolean cancel = dis.readBoolean();
        return ControlMessage.createFileEnd(transferId, cancel);
    }

    private ControlMessage parseFileList() throws IOException {
        int requestId = dis.readInt();
        String path = parseString(4, ControlPolicy.FILE_PATH_MAX_BYTES);
        if (path.indexOf('\0') != -1 || (!path.isEmpty() && !path.startsWith("/"))) {
            throw new ControlProtocolException("Invalid file list path");
        }
        return ControlMessage.createFileList(requestId, path);
    }

    private ControlMessage parseFilePull() throws IOException {
        int transferId = dis.readInt();
        String path = parseString(4, ControlPolicy.FILE_PATH_MAX_BYTES);
        if (path.isEmpty() || path.indexOf('\0') != -1 || !path.startsWith("/")) {
            throw new ControlProtocolException("Invalid file pull path");
        }
        return ControlMessage.createFilePull(transferId, path);
    }

    private ControlMessage parseGetFileThumb() throws IOException {
        int requestId = dis.readInt();
        String path = parseString(4, ControlPolicy.FILE_PATH_MAX_BYTES);
        if (path.isEmpty() || path.indexOf('\0') != -1 || !path.startsWith("/")) {
            throw new ControlProtocolException("Invalid file thumb path");
        }
        return ControlMessage.createGetFileThumb(requestId, path);
    }

    private Position parsePosition() throws IOException {
        int x = dis.readInt();
        int y = dis.readInt();
        int screenWidth = dis.readUnsignedShort();
        int screenHeight = dis.readUnsignedShort();
        return new Position(x, y, screenWidth, screenHeight);
    }
}
