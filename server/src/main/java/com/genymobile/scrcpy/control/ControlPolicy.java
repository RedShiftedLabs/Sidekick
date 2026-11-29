package com.genymobile.scrcpy.control;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Server-side allow-list and input validation for control messages.
 *
 * <p>The control channel is authenticated (pinned mTLS), but the server still treats every field as untrusted:
 * a stolen client key, a bug in a client, or a malicious fork must not be able to crash the daemon or reach
 * features that were not explicitly enabled.</p>
 *
 * <p>This class has no Android dependency on purpose, so it can be unit-tested on a plain JVM.</p>
 */
public final class ControlPolicy {

    // Feature groups (what the user chose to enable)
    public static final int GROUP_CORE = 1;       // touch, scroll, keys, text, back/screen-on, panels, display power, rotate, resize, reset video
    public static final int GROUP_CLIPBOARD = 1 << 1;
    public static final int GROUP_UHID = 1 << 2;  // virtual keyboard/mouse/gamepad (+ hard keyboard settings shortcut)
    public static final int GROUP_APP = 1 << 3;   // START_APP and SCAN_FILE
    public static final int GROUP_ALL = GROUP_CORE | GROUP_CLIPBOARD | GROUP_UHID | GROUP_APP;

    // Hard limits (bytes unless stated otherwise)
    public static final int MESSAGE_MAX_SIZE = 1 << 18; // 256k, same as the client
    public static final int INJECT_TEXT_MAX_BYTES = 300;
    public static final int CLIPBOARD_TEXT_MAX_BYTES = MESSAGE_MAX_SIZE - 14; // type + sequence + paste flag + length
    public static final int START_APP_MAX_BYTES = 255; // 1-byte length prefix
    public static final int SCAN_FILE_PATH_MAX_BYTES = 256;
    public static final int FILE_PATH_MAX_BYTES = 1024;
    public static final int FILE_NAME_MAX_BYTES = 255;
    public static final int FILE_CHUNK_MAX_BYTES = 65536;
    public static final int UHID_NAME_MAX_BYTES = 127; // kernel: name[128] including the trailing NUL
    public static final int UHID_REPORT_DESC_MAX_BYTES = 4096; // kernel: HID_MAX_DESCRIPTOR_SIZE
    public static final int UHID_INPUT_MAX_BYTES = 64; // the client sends at most 15 (SC_HID_MAX_SIZE)
    public static final int UHID_MAX_DEVICES = 8;
    public static final int DISPLAY_MAX_DIMENSION = 16384;
    public static final long LIST_APPS_COOLDOWN_MS = 1500L;
    public static final int FILE_THUMB_MAX_BYTES = 16 * 1024; // 16 KiB

    private static final Pattern PACKAGE_NAME = Pattern.compile("[A-Za-z0-9_.]{1,255}");
    private static final int APP_LABEL_MAX_CHARS = 128;

    private final int groups;
    private final boolean camera;
    private long lastListAppsMs = -1L;

    public ControlPolicy(int groups, boolean camera) {
        this.groups = groups;
        this.camera = camera;
    }

    /** Everything enabled, for the legacy adb path (bounds are still enforced). */
    public static ControlPolicy allowAll(boolean camera) {
        return new ControlPolicy(GROUP_ALL, camera);
    }

    /**
     * Parse "core,clipboard,uhid,app" (or "all"). Unknown tokens are rejected so that a typo can never silently
     * widen the surface; an empty value enables nothing (the session would be view-only).
     */
    public static int parseGroups(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Missing control group list");
        }
        int result = 0;
        for (String token : value.split(",")) {
            switch (token.trim()) {
                case "":
                    break;
                case "all":
                    result |= GROUP_ALL;
                    break;
                case "core":
                    result |= GROUP_CORE;
                    break;
                case "clipboard":
                    result |= GROUP_CLIPBOARD;
                    break;
                case "uhid":
                    result |= GROUP_UHID;
                    break;
                case "app":
                    result |= GROUP_APP;
                    break;
                default:
                    throw new IllegalArgumentException("Unknown control group: \"" + token + "\"");
            }
        }
        return result;
    }

    /** Whether a message type may be received at all. Checked BEFORE the payload is parsed. */
    public boolean isAllowed(int type) {
        if (camera) {
            // A camera session has a very small control surface
            switch (type) {
                case ControlMessage.TYPE_RESET_VIDEO:
                    return true;
                case ControlMessage.TYPE_CAMERA_SET_TORCH:
                case ControlMessage.TYPE_CAMERA_ZOOM_IN:
                case ControlMessage.TYPE_CAMERA_ZOOM_OUT:
                    return (groups & GROUP_CORE) != 0;
                default:
                    return false;
            }
        }

        switch (type) {
            case ControlMessage.TYPE_INJECT_KEYCODE:
            case ControlMessage.TYPE_INJECT_TEXT:
            case ControlMessage.TYPE_INJECT_TOUCH_EVENT:
            case ControlMessage.TYPE_INJECT_SCROLL_EVENT:
            case ControlMessage.TYPE_BACK_OR_SCREEN_ON:
            case ControlMessage.TYPE_EXPAND_NOTIFICATION_PANEL:
            case ControlMessage.TYPE_EXPAND_SETTINGS_PANEL:
            case ControlMessage.TYPE_COLLAPSE_PANELS:
            case ControlMessage.TYPE_SET_DISPLAY_POWER:
            case ControlMessage.TYPE_ROTATE_DEVICE:
            case ControlMessage.TYPE_RESET_VIDEO:
            case ControlMessage.TYPE_RESIZE_DISPLAY:
            case ControlMessage.TYPE_DISMISS_KEYGUARD:
                return (groups & GROUP_CORE) != 0;
            case ControlMessage.TYPE_GET_CLIPBOARD:
            case ControlMessage.TYPE_SET_CLIPBOARD:
                return (groups & GROUP_CLIPBOARD) != 0;
            case ControlMessage.TYPE_UHID_CREATE:
            case ControlMessage.TYPE_UHID_INPUT:
            case ControlMessage.TYPE_UHID_DESTROY:
            case ControlMessage.TYPE_OPEN_HARD_KEYBOARD_SETTINGS:
                return (groups & GROUP_UHID) != 0;
            case ControlMessage.TYPE_START_APP:
            case ControlMessage.TYPE_SCAN_FILE:
            case ControlMessage.TYPE_FILE_BEGIN:
            case ControlMessage.TYPE_FILE_CHUNK:
            case ControlMessage.TYPE_FILE_END:
            case ControlMessage.TYPE_FILE_LIST:
            case ControlMessage.TYPE_FILE_PULL:
            case ControlMessage.TYPE_LIST_APPS:
            case ControlMessage.TYPE_GET_FILE_THUMB:
                return (groups & GROUP_APP) != 0;
            default:
                // includes CAMERA_* on a display session, and any type added in the future
                return false;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Field validators (no Android dependency)
    // ---------------------------------------------------------------------------------------------

    /**
     * Validate the START_APP argument: optional leading '+' (force stop) then optional '?' (search by label),
     * followed by a package name or an app label.
     */
    public static boolean isValidAppName(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        String name = raw;
        if (name.startsWith("+")) {
            name = name.substring(1);
        }
        boolean searchByName = name.startsWith("?");
        if (searchByName) {
            name = name.substring(1);
        }
        if (name.isEmpty()) {
            return false;
        }
        if (searchByName) {
            if (name.length() > APP_LABEL_MAX_CHARS) {
                return false;
            }
            for (int i = 0; i < name.length(); ++i) {
                if (Character.isISOControl(name.charAt(i))) {
                    return false;
                }
            }
            return true;
        }
        return PACKAGE_NAME.matcher(name).matches();
    }

    /**
     * Validate the SCAN_FILE path. Only files under a shared-storage root are accepted, after resolving
     * symlinks, so "../" tricks and symlinks to private directories cannot escape.
     *
     * @return the canonical path to scan, or {@code null} if the path is rejected
     */
    public static String validateScanFilePath(String path) {
        return validateSharedStoragePath(path, SCAN_FILE_PATH_MAX_BYTES);
    }

    /** Enforce a 1500ms cooldown between LIST_APPS requests. */
    public boolean allowListAppsRequest() {
        return allowListAppsRequest(System.currentTimeMillis());
    }

    synchronized boolean allowListAppsRequest(long nowMs) {
        if (lastListAppsMs >= 0 && nowMs - lastListAppsMs < LIST_APPS_COOLDOWN_MS) {
            return false;
        }
        lastListAppsMs = nowMs;
        return true;
    }

    /**
     * Validate a FILE_LIST / FILE_PULL / GET_FILE_THUMB path using a larger 1024-byte limit while
     * enforcing the same canonical shared-storage confinement.
     */
    public static String validateFilePath(String path) {
        return validateSharedStoragePath(path, FILE_PATH_MAX_BYTES);
    }

    /** Validate a GET_FILE_THUMB path under shared storage. */
    public static String validateFileThumbPath(String path) {
        return validateFilePath(path);
    }

    private static String validateSharedStoragePath(String path, int maxChars) {
        if (path == null || path.isEmpty() || path.length() > maxChars) {
            return null;
        }
        if (path.indexOf('\0') != -1 || !path.startsWith("/")) {
            return null;
        }
        String canonical;
        try {
            canonical = new File(path).getCanonicalPath();
        } catch (IOException e) {
            return null;
        }
        return isUnderSharedStorage(canonical) ? canonical : null;
    }

    static boolean isUnderSharedStorage(String canonical) {
        // /storage/emulated/<userId>/...  (the usual target of /sdcard)
        final String prefix = "/storage/emulated/";
        if (!canonical.startsWith(prefix)) {
            return false;
        }
        int i = prefix.length();
        int digitsStart = i;
        while (i < canonical.length() && Character.isDigit(canonical.charAt(i))) {
            ++i;
        }
        if (i == digitsStart || i >= canonical.length() || canonical.charAt(i) != '/') {
            return false;
        }
        // must name a file inside the root, not the root itself
        return canonical.length() > i + 1;
    }

    public static boolean isValidDisplaySize(int width, int height) {
        return width > 0 && height > 0 && width <= DISPLAY_MAX_DIMENSION && height <= DISPLAY_MAX_DIMENSION;
    }

    /** Validate a basename for in-band file transfer (no path separators, traversal, or control chars). */
    public static boolean isValidFileName(String name) {
        if (name == null || name.isEmpty() || name.length() > FILE_NAME_MAX_BYTES) {
            return false;
        }
        if (".".equals(name) || "..".equals(name)) {
            return false;
        }
        for (int i = 0; i < name.length(); ++i) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }
}
