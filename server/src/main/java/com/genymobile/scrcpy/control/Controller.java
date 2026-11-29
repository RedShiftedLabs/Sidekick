package com.genymobile.scrcpy.control;

import com.genymobile.scrcpy.AndroidVersions;
import com.genymobile.scrcpy.AsyncProcessor;
import com.genymobile.scrcpy.CleanUp;
import com.genymobile.scrcpy.Options;
import com.genymobile.scrcpy.device.Device;
import com.genymobile.scrcpy.display.DisplayInfo;
import com.genymobile.scrcpy.model.DeviceApp;
import com.genymobile.scrcpy.model.Point;
import com.genymobile.scrcpy.model.Position;
import com.genymobile.scrcpy.model.Size;
import com.genymobile.scrcpy.util.Ln;
import com.genymobile.scrcpy.util.LogUtils;
import com.genymobile.scrcpy.video.CameraCapture;
import com.genymobile.scrcpy.video.CaptureControl;
import com.genymobile.scrcpy.video.NewDisplayCapture;
import com.genymobile.scrcpy.video.SurfaceCapture;
import com.genymobile.scrcpy.video.VideoSource;
import com.genymobile.scrcpy.video.VirtualDisplayListener;
import com.genymobile.scrcpy.wrappers.ClipboardManager;
import com.genymobile.scrcpy.wrappers.InputManager;
import com.genymobile.scrcpy.wrappers.ServiceManager;
import com.genymobile.scrcpy.wrappers.VibratorManager;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.IVibratorStateListener;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Pair;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class Controller implements AsyncProcessor, VirtualDisplayListener {

    /*
     * For event injection, there are two display ids:
     *  - the displayId passed to the constructor (which comes from --display-id passed by the client, 0 for the main display);
     *  - the virtualDisplayId used for mirroring, notified by the capture instance via the VirtualDisplayListener interface.
     *
     * (In case the ScreenCapture uses the "SurfaceControl API", then both ids are equals, but this is an implementation detail.)
     *
     * In order to make events work correctly in all cases:
     *  - virtualDisplayId must be used for events relative to the display (mouse and touch events with coordinates);
     *  - displayId must be used for other events (like key events).
     *
     * If a new separate virtual display is created (using --new-display), then displayId == Device.DISPLAY_ID_NONE. In that case, all events are
     * sent to the virtual display id.
     */

    private static final class DisplayData {
        private final int virtualDisplayId;
        private final PositionMapper positionMapper;

        private DisplayData(int virtualDisplayId, PositionMapper positionMapper) {
            this.virtualDisplayId = virtualDisplayId;
            this.positionMapper = positionMapper;
        }
    }

    private static final int DEFAULT_DEVICE_ID = 0;

    // control_msg.h values of the pointerId field in inject_touch_event message
    private static final int POINTER_ID_MOUSE = -1;

    // Interval between simulated user activity events
    private static final long KEEP_ACTIVE_INTERVAL_MS = 4000;

    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor();
    private final AtomicReference<ScheduledFuture<?>> pendingDisplayPowerOff = new AtomicReference<>();
    private ExecutorService startAppExecutor;

    private Thread thread;
    private Thread keepActiveThread;

    private UhidManager uhidManager;

    private final boolean camera;
    private final int displayId;
    private final boolean supportsInputEvents;
    private final ControlChannel controlChannel;
    private final CleanUp cleanUp;
    private final DeviceMessageSender sender;
    private final boolean clipboardAutosync;
    private final boolean powerOn;
    private final boolean turnScreenOff;
    private final boolean keepActive;
    private ClipboardManager clipboardManager;
    private android.content.ClipboardManager.OnPrimaryClipChangedListener clipChangedListener;
    private VibratorManager vibratorManager;
    private final Map<Integer, IVibratorStateListener> vibratorListeners = new HashMap<>();
    private final Set<Integer> activeVibrators = new HashSet<>();
    private final AtomicBoolean stopped = new AtomicBoolean();

    private final KeyCharacterMap charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);

    private final AtomicBoolean isSettingClipboard = new AtomicBoolean();

    private final AtomicReference<DisplayData> displayData = new AtomicReference<>();
    private final Object displayDataAvailable = new Object(); // condition variable

    private long lastTouchDown;
    private final PointersState pointersState = new PointersState();
    private final MotionEvent.PointerProperties[] pointerProperties = new MotionEvent.PointerProperties[PointersState.MAX_POINTERS];
    private final MotionEvent.PointerCoords[] pointerCoords = new MotionEvent.PointerCoords[PointersState.MAX_POINTERS];

    private boolean keepDisplayPowerOff;

    // Used for resetting video encoding on RESET_VIDEO message or for sending camera controls
    private SurfaceCapture surfaceCapture;

    // Active in-band Mac -> Android file transfer state
    private int activeFileTransferId = -1;
    private OutputStream activeFileOut;
    private File activeFilePart;
    private File activeFileTarget;
    private long activeFileBytesWritten;

    // Outgoing Android -> Mac file transfer state
    private final Object outgoingFileLock = new Object();
    private final AtomicInteger nextOutgoingTransferId = new AtomicInteger(1);
    private final AtomicInteger latestFileListRequestId = new AtomicInteger(0);
    private ExecutorService fileTransferExecutor;
    private ExecutorService fileListExecutor;
    private ExecutorService listAppsExecutor;
    private ExecutorService fileThumbExecutor;

    public Controller(ControlChannel controlChannel, CleanUp cleanUp, Options options) {
        this.camera = options.getVideoSource() == VideoSource.CAMERA;
        this.controlChannel = controlChannel;
        this.cleanUp = cleanUp;

        if (this.camera) {
            // Unused for camera
            this.displayId = Device.DISPLAY_ID_NONE;
            this.supportsInputEvents = false;
            this.sender = null;
            this.clipboardAutosync = false;
            this.powerOn = false;
            this.turnScreenOff = false;
            this.keepActive = false;
            return;
        }

        this.displayId = options.getDisplayId();

        this.clipboardAutosync = options.getClipboardAutosync();
        this.powerOn = options.getPowerOn();
        this.turnScreenOff = options.getTurnScreenOff();
        this.keepActive = options.getKeepActive();
        initPointers();
        sender = new DeviceMessageSender(controlChannel);

        supportsInputEvents = Device.supportsInputEvents(displayId);
        if (!supportsInputEvents) {
            Ln.w("Input events are not supported for secondary displays before Android 10");
        }

        // Make sure the clipboard manager is always created from the main thread (even if clipboardAutosync is disabled)
        clipboardManager = ServiceManager.getClipboardManager();
        if (clipboardAutosync) {
            // If control and autosync are enabled, synchronize Android clipboard to the computer automatically
            if (clipboardManager != null) {
                clipChangedListener = () -> {
                    if (isSettingClipboard.get()) {
                        // This is a notification for the change we are currently applying, ignore it
                        return;
                    }
                    String text = Device.getClipboardText();
                    if (text != null) {
                        DeviceMessage msg = DeviceMessage.createClipboard(text);
                        sender.send(msg);
                    }
                };
                clipboardManager.addPrimaryClipChangedListener(clipChangedListener);
            } else {
                Ln.w("No clipboard manager, copy-paste between device and computer will not work");
            }
        }

        initVibratorListeners();
    }

    private void initVibratorListeners() {
        if (Build.VERSION.SDK_INT < AndroidVersions.API_31_ANDROID_12) {
            return;
        }
        vibratorManager = ServiceManager.getVibratorManager();
        if (vibratorManager == null) {
            Ln.d("No vibrator manager available");
            return;
        }
        int[] vibratorIds = vibratorManager.getVibratorIds();
        if (vibratorIds.length == 0) {
            Ln.d("No vibrators reported by vibrator_manager");
            return;
        }
        for (int vibratorId : vibratorIds) {
            IVibratorStateListener listener = new IVibratorStateListener.Stub() {
                @Override
                public void onVibrating(boolean vibrating) {
                    if (Ln.isEnabled(Ln.Level.VERBOSE)) {
                        Ln.v("Vibrator " + vibratorId + " vibrating=" + vibrating);
                    }
                    boolean changed;
                    boolean isVibrating;
                    synchronized (activeVibrators) {
                        if (stopped.get()) {
                            return;
                        }
                        boolean wasVibrating = !activeVibrators.isEmpty();
                        if (vibrating) {
                            activeVibrators.add(vibratorId);
                        } else {
                            activeVibrators.remove(vibratorId);
                        }
                        isVibrating = !activeVibrators.isEmpty();
                        changed = (wasVibrating != isVibrating);
                    }
                    if (changed) {
                        sender.send(DeviceMessage.createVibrate(isVibrating));
                    }
                }
            };
            if (vibratorManager.registerVibratorStateListener(vibratorId, listener)) {
                synchronized (vibratorListeners) {
                    vibratorListeners.put(vibratorId, listener);
                }
            }
        }
        synchronized (vibratorListeners) {
            if (!vibratorListeners.isEmpty()) {
                Ln.i("Registered vibrator state listener for " + vibratorListeners.size() + " vibrator(s)");
            } else {
                Ln.w("Failed to register vibrator state listener for " + vibratorIds.length + " vibrator(s)");
            }
        }
    }

    @Override
    public void onNewVirtualDisplay(int virtualDisplayId, PositionMapper positionMapper) {
        DisplayData data = new DisplayData(virtualDisplayId, positionMapper);
        DisplayData old = this.displayData.getAndSet(data);
        if (old == null) {
            // The very first time the Controller is notified of a new virtual display
            synchronized (displayDataAvailable) {
                displayDataAvailable.notify();
            }
        }
    }

    public void setSurfaceCapture(SurfaceCapture surfaceCapture) {
        this.surfaceCapture = surfaceCapture;
    }

    private UhidManager getUhidManager() {
        if (uhidManager == null) {
            int uhidDisplayId = displayId;
            if (Build.VERSION.SDK_INT >= AndroidVersions.API_35_ANDROID_15) {
                if (displayId == Device.DISPLAY_ID_NONE) {
                    // Mirroring a new virtual display id (using --new-display-id feature) on Android >= 15, where the UHID mouse pointer can be
                    // associated to the virtual display
                    try {
                        // Wait for at most 1 second until a virtual display id is known
                        DisplayData data = waitDisplayData(1000);
                        if (data != null) {
                            uhidDisplayId = data.virtualDisplayId;
                        }
                    } catch (InterruptedException e) {
                        // do nothing
                    }
                }
            }

            String displayUniqueId = null;
            if (uhidDisplayId > 0) {
                // Ignore Device.DISPLAY_ID_NONE and 0 (main display)
                DisplayInfo displayInfo = ServiceManager.getDisplayManager().getDisplayInfo(uhidDisplayId);
                if (displayInfo != null) {
                    displayUniqueId = displayInfo.getUniqueId();
                }
            }
            uhidManager = new UhidManager(sender, displayUniqueId);
        }

        return uhidManager;
    }

    private void initPointers() {
        for (int i = 0; i < PointersState.MAX_POINTERS; ++i) {
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.toolType = MotionEvent.TOOL_TYPE_FINGER;

            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.orientation = 0;
            coords.size = 0;

            pointerProperties[i] = props;
            pointerCoords[i] = coords;
        }
    }

    private void control() throws IOException {
        // on start, power on the device
        if (!camera && powerOn && displayId == 0 && !Device.isScreenOn(displayId)) {
            Device.pressReleaseKeycode(KeyEvent.KEYCODE_POWER, displayId, Device.INJECT_MODE_ASYNC);

            // dirty hack
            // After POWER is injected, the device is powered on asynchronously.
            // To turn the device screen off while mirroring, the client will send a message that
            // would be handled before the device is actually powered on, so its effect would
            // be "canceled" once the device is turned back on.
            // Adding this delay prevents to handle the message before the device is actually
            // powered on.
            SystemClock.sleep(500);
        }

        if (!camera && turnScreenOff && supportsInputEvents) {
            setDisplayPower(false);
        }

        boolean alive = true;
        while (!Thread.currentThread().isInterrupted() && alive) {
            alive = handleEvent();
        }
    }

    private void startKeepActiveThread() {
        keepActiveThread = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(KEEP_ACTIVE_INTERVAL_MS);
                    int actionDisplayId = getActionDisplayId();
                    if (actionDisplayId != Device.DISPLAY_ID_NONE) {
                        Device.keepActive(actionDisplayId);
                    }
                }
            } catch (InterruptedException e) {
                // ignore
            } catch (Throwable e) {
                Ln.e("Keep active error", e);
            } finally {
                Ln.d("Keep active thread stopped");
            }
        });
        keepActiveThread.setName("keep-active");
        keepActiveThread.setDaemon(true);
        keepActiveThread.start();
    }

    @Override
    public void start(TerminationListener listener) {
        if (keepActive) {
            startKeepActiveThread();
        }

        thread = new Thread(() -> {
            try {
                control();
            } catch (IOException e) {
                Ln.e("Controller error", e);
            } finally {
                Ln.d("Controller stopped");
                if (uhidManager != null) {
                    uhidManager.closeAll();
                }
                listener.onTerminated(true);
            }
        }, "control-recv");
        thread.start();
        if (sender != null) {
            sender.start();
        }
    }

    @Override
    public void stop() {
        stopped.set(true);
        ScheduledFuture<?> pendingOff = pendingDisplayPowerOff.getAndSet(null);
        if (pendingOff != null) {
            pendingOff.cancel(false);
        }
        if (clipboardManager != null && clipChangedListener != null) {
            clipboardManager.removePrimaryClipChangedListener(clipChangedListener);
            clipChangedListener = null;
        }
        if (vibratorManager != null) {
            Map<Integer, IVibratorStateListener> toUnregister;
            synchronized (vibratorListeners) {
                toUnregister = new HashMap<>(vibratorListeners);
                vibratorListeners.clear();
            }
            for (Map.Entry<Integer, IVibratorStateListener> entry : toUnregister.entrySet()) {
                vibratorManager.unregisterVibratorStateListener(entry.getKey(), entry.getValue());
            }
        }
        synchronized (activeVibrators) {
            activeVibrators.clear();
        }
        if (startAppExecutor != null) {
            startAppExecutor.shutdownNow();
        }
        if (fileTransferExecutor != null) {
            fileTransferExecutor.shutdownNow();
        }
        if (fileListExecutor != null) {
            fileListExecutor.shutdownNow();
        }
        if (listAppsExecutor != null) {
            listAppsExecutor.shutdownNow();
        }
        if (fileThumbExecutor != null) {
            fileThumbExecutor.shutdownNow();
        }
        if (keepActiveThread != null) {
            keepActiveThread.interrupt();
        }
        if (thread != null) {
            thread.interrupt();
        }
        if (sender != null) {
            sender.stop();
        }
        abortActiveFileTransfer();
    }

    public boolean isKeepDisplayPowerOff() {
        return keepDisplayPowerOff;
    }

    @Override
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
        if (sender != null) {
            sender.join();
        }
    }

    private boolean handleEvent() throws IOException {
        ControlMessage msg;
        try {
            msg = controlChannel.recv();
        } catch (ControlProtocolException e) {
            Ln.e("Control protocol error", e);
            return false;
        } catch (IOException e) {
            // this is expected on close
            return false;
        }

        int type = msg.getType();

        // Events for all sources (display or camera)
        switch (type) {
            case ControlMessage.TYPE_RESET_VIDEO:
                resetVideo();
                return true;
            default:
                // fall through
        }

        if (!camera) {
            switch (type) {
                case ControlMessage.TYPE_INJECT_KEYCODE:
                    if (supportsInputEvents) {
                        injectKeycode(msg.getAction(), msg.getKeycode(), msg.getRepeat(), msg.getMetaState());
                    }
                    return true;
                case ControlMessage.TYPE_INJECT_TEXT:
                    if (supportsInputEvents) {
                        injectText(msg.getText());
                    }
                    return true;
                case ControlMessage.TYPE_INJECT_TOUCH_EVENT:
                    if (supportsInputEvents) {
                        injectTouch(
                                msg.getAction(), msg.getPointerId(), msg.getPosition(), msg.getPressure(), msg.getActionButton(), msg.getButtons());
                    }
                    return true;
                case ControlMessage.TYPE_INJECT_SCROLL_EVENT:
                    if (supportsInputEvents) {
                        injectScroll(msg.getPosition(), msg.getHScroll(), msg.getVScroll(), msg.getButtons());
                    }
                    return true;
                case ControlMessage.TYPE_BACK_OR_SCREEN_ON:
                    if (supportsInputEvents) {
                        pressBackOrTurnScreenOn(msg.getAction());
                    }
                    return true;
                case ControlMessage.TYPE_EXPAND_NOTIFICATION_PANEL:
                    Device.expandNotificationPanel();
                    return true;
                case ControlMessage.TYPE_EXPAND_SETTINGS_PANEL:
                    Device.expandSettingsPanel();
                    return true;
                case ControlMessage.TYPE_COLLAPSE_PANELS:
                    Device.collapsePanels();
                    return true;
                case ControlMessage.TYPE_DISMISS_KEYGUARD:
                    Device.dismissKeyguard();
                    return true;
                case ControlMessage.TYPE_GET_CLIPBOARD:
                    getClipboard(msg.getCopyKey());
                    return true;
                case ControlMessage.TYPE_SET_CLIPBOARD:
                    setClipboard(msg.getText(), msg.getPaste(), msg.getSequence());
                    return true;
                case ControlMessage.TYPE_SET_DISPLAY_POWER:
                    if (supportsInputEvents) {
                        setDisplayPower(msg.getOn());
                    }
                    return true;
                case ControlMessage.TYPE_ROTATE_DEVICE:
                    int actionDisplayId = getActionDisplayId();
                    if (actionDisplayId != Device.DISPLAY_ID_NONE) {
                        Device.rotateDevice(actionDisplayId);
                    }
                    return true;
                case ControlMessage.TYPE_UHID_CREATE:
                    getUhidManager().open(msg.getId(), msg.getVendorId(), msg.getProductId(), msg.getText(), msg.getData());
                    return true;
                case ControlMessage.TYPE_UHID_INPUT:
                    getUhidManager().writeInput(msg.getId(), msg.getData());
                    return true;
                case ControlMessage.TYPE_UHID_DESTROY:
                    getUhidManager().close(msg.getId());
                    return true;
                case ControlMessage.TYPE_OPEN_HARD_KEYBOARD_SETTINGS:
                    openHardKeyboardSettings();
                    return true;
                case ControlMessage.TYPE_START_APP:
                    startAppAsync(msg.getText());
                    return true;
                case ControlMessage.TYPE_RESIZE_DISPLAY:
                    resizeDisplay(msg.getWidth(), msg.getHeight());
                    return true;
                case ControlMessage.TYPE_SCAN_FILE:
                    scanFile(msg.getText());
                    return true;
                case ControlMessage.TYPE_FILE_BEGIN:
                    handleFileBegin(msg.getId(), msg.getSequence(), msg.getText());
                    return true;
                case ControlMessage.TYPE_FILE_CHUNK:
                    handleFileChunk(msg.getId(), msg.getData());
                    return true;
                case ControlMessage.TYPE_FILE_END:
                    handleFileEnd(msg.getId(), msg.getOn());
                    return true;
                case ControlMessage.TYPE_FILE_LIST:
                    handleFileListAsync(msg.getId(), msg.getText());
                    return true;
                case ControlMessage.TYPE_FILE_PULL:
                    handleFilePullAsync(msg.getId(), msg.getText());
                    return true;
                case ControlMessage.TYPE_LIST_APPS:
                    handleListAppsAsync(msg.getId());
                    return true;
                case ControlMessage.TYPE_GET_FILE_THUMB:
                    handleGetFileThumbAsync(msg.getId(), msg.getText());
                    return true;
                default:
                    // fall through
            }
        } else {
            assert surfaceCapture instanceof CameraCapture;
            CameraCapture cameraCapture = (CameraCapture) surfaceCapture;
            switch (type) {
                case ControlMessage.TYPE_CAMERA_SET_TORCH:
                    cameraCapture.setTorchEnabled(msg.getOn());
                    return true;
                case ControlMessage.TYPE_CAMERA_ZOOM_IN:
                    cameraCapture.zoomIn();
                    return true;
                case ControlMessage.TYPE_CAMERA_ZOOM_OUT:
                    cameraCapture.zoomOut();
                    return true;
                default:
                    // fall through
            }
        }

        throw new AssertionError("Unexpected message type: " + type);
    }

    private boolean injectKeycode(int action, int keycode, int repeat, int metaState) {
        if (keepDisplayPowerOff && action == KeyEvent.ACTION_UP && (keycode == KeyEvent.KEYCODE_POWER || keycode == KeyEvent.KEYCODE_WAKEUP)) {
            assert displayId != Device.DISPLAY_ID_NONE;
            scheduleDisplayPowerOff(displayId);
        }
        return injectKeyEvent(action, keycode, repeat, metaState, Device.INJECT_MODE_ASYNC);
    }

    private boolean injectChar(char c) {
        String decomposed = KeyComposition.decompose(c);
        char[] chars = decomposed != null ? decomposed.toCharArray() : new char[]{c};
        KeyEvent[] events = charMap.getEvents(chars);
        if (events == null) {
            return false;
        }

        int actionDisplayId = getActionDisplayId();
        if (actionDisplayId != Device.DISPLAY_ID_NONE) {
            for (KeyEvent event : events) {
                if (!Device.injectEvent(event, actionDisplayId, Device.INJECT_MODE_ASYNC)) {
                    return false;
                }
            }
        }
        return true;
    }

    private int injectText(String text) {
        int successCount = 0;
        for (char c : text.toCharArray()) {
            if (!injectChar(c)) {
                Ln.w("Could not inject char u+" + String.format("%04x", (int) c));
                continue;
            }
            successCount++;
        }
        return successCount;
    }

    private Pair<Point, Integer> getEventPointAndDisplayId(Position position) {
        // it hides the field on purpose, to read it with atomic access
        @SuppressWarnings("checkstyle:HiddenField")
        DisplayData displayData = this.displayData.get();
        // In scrcpy, displayData should never be null (a touch event can only be generated from the client when a video frame is present).
        // However, it is possible to send events without video playback when using scrcpy-server alone (except for virtual displays).
        assert displayData != null || displayId != Device.DISPLAY_ID_NONE : "Cannot receive a positional event without a display";

        Point point;
        int targetDisplayId;
        if (displayData != null) {
            point = displayData.positionMapper.map(position);
            if (point == null) {
                if (Ln.isEnabled(Ln.Level.VERBOSE)) {
                    Size eventSize = position.getScreenSize();
                    Size currentSize = displayData.positionMapper.getVideoSize();
                    Ln.v("Ignore positional event generated for size " + eventSize + " (current size is " + currentSize + ")");
                }
                return null;
            }
            targetDisplayId = displayData.virtualDisplayId;
        } else {
            // No display, use the raw coordinates
            point = position.getPoint();
            targetDisplayId = displayId;
        }

        return Pair.create(point, targetDisplayId);
    }

    private boolean injectTouch(int action, long pointerId, Position position, float pressure, int actionButton, int buttons) {
        long now = SystemClock.uptimeMillis();

        Pair<Point, Integer> pair = getEventPointAndDisplayId(position);
        if (pair == null) {
            return false;
        }

        Point point = pair.first;
        int targetDisplayId = pair.second;

        int pointerIndex = pointersState.getPointerIndex(pointerId);
        if (pointerIndex == -1) {
            Ln.w("Too many pointers for touch event");
            return false;
        }
        Pointer pointer = pointersState.get(pointerIndex);
        pointer.setPoint(point);
        pointer.setPressure(pressure);

        int source;
        boolean activeSecondaryButtons = ((actionButton | buttons) & ~MotionEvent.BUTTON_PRIMARY) != 0;
        if (pointerId == POINTER_ID_MOUSE && (action == MotionEvent.ACTION_HOVER_MOVE || activeSecondaryButtons)) {
            // real mouse event, or event incompatible with a finger
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            source = InputDevice.SOURCE_MOUSE;
            pointer.setUp(buttons == 0);
        } else {
            // POINTER_ID_GENERIC_FINGER, POINTER_ID_VIRTUAL_FINGER or real touch from device
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_FINGER;
            source = InputDevice.SOURCE_TOUCHSCREEN;
            // Buttons must not be set for touch events
            buttons = 0;
            pointer.setUp(action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL);
        }

        int pointerCount = pointersState.update(pointerProperties, pointerCoords);
        if (pointerCount == 1) {
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchDown = now;
            }
        } else {
            // secondary pointers must use ACTION_POINTER_* ORed with the pointerIndex
            if (action == MotionEvent.ACTION_UP) {
                action = MotionEvent.ACTION_POINTER_UP | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            } else if (action == MotionEvent.ACTION_DOWN) {
                action = MotionEvent.ACTION_POINTER_DOWN | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        /* If the input device is a mouse (on API >= 23):
         *   - the first button pressed must first generate ACTION_DOWN;
         *   - all button pressed (including the first one) must generate ACTION_BUTTON_PRESS;
         *   - all button released (including the last one) must generate ACTION_BUTTON_RELEASE;
         *   - the last button released must in addition generate ACTION_UP.
         *
         * Otherwise, Chrome does not work properly: <https://github.com/Genymobile/scrcpy/issues/3635>
         */
        if (Build.VERSION.SDK_INT >= AndroidVersions.API_23_ANDROID_6_0 && source == InputDevice.SOURCE_MOUSE) {
            if (action == MotionEvent.ACTION_DOWN) {
                if (actionButton == buttons) {
                    // First button pressed: ACTION_DOWN
                    MotionEvent downEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_DOWN, pointerCount, pointerProperties,
                            pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    if (!Device.injectEvent(downEvent, targetDisplayId, Device.INJECT_MODE_ASYNC)) {
                        return false;
                    }
                }

                // Any button pressed: ACTION_BUTTON_PRESS
                MotionEvent pressEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_PRESS, pointerCount, pointerProperties,
                        pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                if (!InputManager.setActionButton(pressEvent, actionButton)) {
                    return false;
                }
                if (!Device.injectEvent(pressEvent, targetDisplayId, Device.INJECT_MODE_ASYNC)) {
                    return false;
                }

                return true;
            }

            if (action == MotionEvent.ACTION_UP) {
                // Any button released: ACTION_BUTTON_RELEASE
                MotionEvent releaseEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_RELEASE, pointerCount, pointerProperties,
                        pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                if (!InputManager.setActionButton(releaseEvent, actionButton)) {
                    return false;
                }
                if (!Device.injectEvent(releaseEvent, targetDisplayId, Device.INJECT_MODE_ASYNC)) {
                    return false;
                }

                if (buttons == 0) {
                    // Last button released: ACTION_UP
                    MotionEvent upEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_UP, pointerCount, pointerProperties,
                            pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    if (!Device.injectEvent(upEvent, targetDisplayId, Device.INJECT_MODE_ASYNC)) {
                        return false;
                    }
                }

                return true;
            }
        }

        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, action, pointerCount, pointerProperties, pointerCoords, 0, buttons, 1f, 1f,
                DEFAULT_DEVICE_ID, 0, source, 0);
        return Device.injectEvent(event, targetDisplayId, Device.INJECT_MODE_ASYNC);
    }

    private boolean injectScroll(Position position, float hScroll, float vScroll, int buttons) {
        long now = SystemClock.uptimeMillis();

        Pair<Point, Integer> pair = getEventPointAndDisplayId(position);
        if (pair == null) {
            return false;
        }

        Point point = pair.first;
        int targetDisplayId = pair.second;

        MotionEvent.PointerProperties props = pointerProperties[0];
        props.id = 0;

        MotionEvent.PointerCoords coords = pointerCoords[0];
        coords.x = point.getX();
        coords.y = point.getY();
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);

        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_SCROLL, 1, pointerProperties, pointerCoords, 0, buttons, 1f, 1f,
                DEFAULT_DEVICE_ID, 0, InputDevice.SOURCE_MOUSE, 0);
        return Device.injectEvent(event, targetDisplayId, Device.INJECT_MODE_ASYNC);
    }

    /**
     * Schedule a call to set display power to off after a small delay.
     */
    private void scheduleDisplayPowerOff(int targetDisplayId) {
        ScheduledFuture<?> future = EXECUTOR.schedule(() -> {
            Ln.i("Forcing display off");
            Device.setDisplayPower(targetDisplayId, false);
        }, 200, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev = pendingDisplayPowerOff.getAndSet(future);
        if (prev != null) {
            prev.cancel(false);
        }
    }

    private boolean pressBackOrTurnScreenOn(int action) {
        boolean injectBack;
        // Device.isScreenOn(displayId) ignores the displayId below Android 14
        if (Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14) {
            // Inject BACK if the screen is on for the current virtual display id
            int actionDisplayId = getActionDisplayId();
            injectBack = actionDisplayId == Device.DISPLAY_ID_NONE || Device.isScreenOn(actionDisplayId);
        } else {
            // Inject BACK if the display is not the main display, or if the main display is on
            injectBack = displayId != 0 || Device.isScreenOn(0);
        }
        if (injectBack) {
            return injectKeyEvent(action, KeyEvent.KEYCODE_BACK, 0, 0, Device.INJECT_MODE_ASYNC);
        }

        // Screen is off
        // Only press POWER on ACTION_DOWN
        if (action != KeyEvent.ACTION_DOWN) {
            // do nothing
            return true;
        }

        if (keepDisplayPowerOff) {
            assert displayId != Device.DISPLAY_ID_NONE;
            scheduleDisplayPowerOff(displayId);
        }
        return pressReleaseKeycode(KeyEvent.KEYCODE_POWER, Device.INJECT_MODE_ASYNC);
    }

    private void getClipboard(int copyKey) {
        // On Android >= 7, press the COPY or CUT key if requested
        if (copyKey != ControlMessage.COPY_KEY_NONE && Build.VERSION.SDK_INT >= AndroidVersions.API_24_ANDROID_7_0 && supportsInputEvents) {
            int key = copyKey == ControlMessage.COPY_KEY_COPY ? KeyEvent.KEYCODE_COPY : KeyEvent.KEYCODE_CUT;
            // Wait until the event is finished, to ensure that the clipboard text we read just after is the correct one
            pressReleaseKeycode(key, Device.INJECT_MODE_WAIT_FOR_FINISH);
        }

        // If clipboard autosync is enabled, then the device clipboard is synchronized to the computer clipboard whenever it changes, in
        // particular when COPY or CUT are injected, so it should not be synchronized twice. On Android < 7, do not synchronize at all rather than
        // copying an old clipboard content.
        if (!clipboardAutosync) {
            String clipboardText = Device.getClipboardText();
            if (clipboardText != null) {
                DeviceMessage msg = DeviceMessage.createClipboard(clipboardText);
                sender.send(msg);
            }
        }
    }

    private boolean setClipboard(String text, boolean paste, long sequence) {
        isSettingClipboard.set(true);
        boolean ok = Device.setClipboardText(text);
        isSettingClipboard.set(false);
        if (ok) {
            Ln.i("Device clipboard set");
        }

        // On Android >= 7, also press the PASTE key if requested
        if (paste && Build.VERSION.SDK_INT >= AndroidVersions.API_24_ANDROID_7_0 && supportsInputEvents) {
            pressReleaseKeycode(KeyEvent.KEYCODE_PASTE, Device.INJECT_MODE_ASYNC);
        }

        if (sequence != ControlMessage.SEQUENCE_INVALID) {
            // Acknowledgement requested
            DeviceMessage msg = DeviceMessage.createAckClipboard(sequence);
            sender.send(msg);
        }

        return ok;
    }

    private void openHardKeyboardSettings() {
        Intent intent = new Intent("android.settings.HARD_KEYBOARD_SETTINGS");
        ServiceManager.getActivityManager().startActivity(intent);
    }

    private boolean injectKeyEvent(int action, int keyCode, int repeat, int metaState, int injectMode) {
        int actionDisplayId = getActionDisplayId();
        if (actionDisplayId == Device.DISPLAY_ID_NONE) {
            return false;
        }
        return Device.injectKeyEvent(action, keyCode, repeat, metaState, actionDisplayId, injectMode);
    }

    private boolean pressReleaseKeycode(int keyCode, int injectMode) {
        int actionDisplayId = getActionDisplayId();
        if (actionDisplayId == Device.DISPLAY_ID_NONE) {
            return false;
        }
        return Device.pressReleaseKeycode(keyCode, actionDisplayId, injectMode);
    }

    private int getActionDisplayId() {
        if (displayId != Device.DISPLAY_ID_NONE) {
            // Real screen mirrored, use the source display id
            return displayId;
        }

        // Virtual display created by --new-display, use the virtualDisplayId
        DisplayData data = displayData.get();
        if (data == null) {
            return Device.DISPLAY_ID_NONE;
        }

        return data.virtualDisplayId;
    }

    private void startAppAsync(String name) {
        if (startAppExecutor == null) {
            startAppExecutor = Executors.newSingleThreadExecutor();
        }

        // Listing and selecting the app may take a lot of time
        startAppExecutor.submit(() -> startApp(name));
    }

    private void startApp(String name) {
        if (!ControlPolicy.isValidAppName(name)) {
            Ln.w("Rejected invalid app name");
            return;
        }
        boolean forceStopBeforeStart = name.startsWith("+");
        if (forceStopBeforeStart) {
            name = name.substring(1);
        }

        DeviceApp app;
        boolean searchByName = name.startsWith("?");
        if (searchByName) {
            name = name.substring(1);

            Ln.i("Processing Android apps... (this may take some time)");
            List<DeviceApp> apps = Device.findByName(name);
            if (apps.isEmpty()) {
                Ln.w("No app found for name \"" + name + "\"");
                return;
            }

            if (apps.size() > 1) {
                String title = "No unique app found for name \"" + name + "\":";
                Ln.w(LogUtils.buildAppListMessage(title, apps));
                return;
            }

            app = apps.get(0);
        } else {
            app = Device.findByPackageName(name);
            if (app == null) {
                Ln.w("No app found for package \"" + name + "\"");
                return;
            }
        }

        int startAppDisplayId = getStartAppDisplayId();
        if (startAppDisplayId == Device.DISPLAY_ID_NONE) {
            Ln.e("No known display id to start app \"" + name + "\"");
            return;
        }

        Ln.i("Starting app \"" + app.getName() + "\" [" + app.getPackageName() + "] on display " + startAppDisplayId + "...");
        Device.startApp(app.getPackageName(), startAppDisplayId, forceStopBeforeStart);
    }

    private int getStartAppDisplayId() {
        if (displayId != Device.DISPLAY_ID_NONE) {
            return displayId;
        }

        // Mirroring a new virtual display id (using --new-display-id feature)
        try {
            // Wait for at most 1 second until a virtual display id is known
            DisplayData data = waitDisplayData(1000);
            if (data != null) {
                return data.virtualDisplayId;
            }
        } catch (InterruptedException e) {
            // do nothing
        }

        // No display id available
        return Device.DISPLAY_ID_NONE;
    }

    private DisplayData waitDisplayData(long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;

        synchronized (displayDataAvailable) {
            DisplayData data = displayData.get();
            while (data == null) {
                long timeout = deadline - System.currentTimeMillis();
                if (timeout < 0) {
                    return null;
                }
                if (timeout > 0) {
                    displayDataAvailable.wait(timeout);
                }
                data = displayData.get();
            }

            return data;
        }
    }

    private void setDisplayPower(boolean on) {
        // Change the power of the main display when mirroring a virtual display
        int targetDisplayId = displayId != Device.DISPLAY_ID_NONE ? displayId : 0;
        if (on && !Device.isScreenOn(targetDisplayId)) {
            Device.pressReleaseKeycode(KeyEvent.KEYCODE_WAKEUP, targetDisplayId, Device.INJECT_MODE_ASYNC);
        }
        boolean setDisplayPowerOk = Device.setDisplayPower(targetDisplayId, on);
        if (setDisplayPowerOk) {
            // Do not keep display power off for virtual displays: MOD+p must wake up the physical device
            keepDisplayPowerOff = displayId != Device.DISPLAY_ID_NONE && !on;
            Ln.i("Device display turned " + (on ? "on" : "off"));
            if (cleanUp != null) {
                boolean mustRestoreOnExit = !on;
                cleanUp.setRestoreDisplayPower(mustRestoreOnExit);
            }
        }
    }

    private void resetVideo() {
        if (surfaceCapture != null) {
            CaptureControl captureControl = surfaceCapture.getCaptureControl();
            if (captureControl != null) {
                Ln.i("Video capture reset");
                captureControl.reset(CaptureControl.RESET_REASON_CLIENT_RESET);
            } else {
                Ln.w("Ignoring video capture reset: capture control not ready");
            }
        }
    }

    private void resizeDisplay(int width, int height) {
        if (!(surfaceCapture instanceof NewDisplayCapture)) {
            Ln.w("Ignoring resizeDisplay: not a virtual display");
            return;
        }
        if (!ControlPolicy.isValidDisplaySize(width, height)) {
            Ln.w("Rejected invalid display size: " + width + "x" + height);
            return;
        }
        NewDisplayCapture newDisplayCapture = (NewDisplayCapture) surfaceCapture;
        newDisplayCapture.requestResize(width, height);
    }

    private void scanFile(String path) {
        String canonical = ControlPolicy.validateScanFilePath(path);
        if (canonical == null) {
            Ln.w("Rejected scan_file path: " + path);
            return;
        }
        try {
            @SuppressWarnings("deprecation")
            Intent intent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(new File(canonical)));
            Device.sendBroadcast(intent);
        } catch (Throwable t) {
            Ln.e("MediaStore scan failed for " + canonical, t);
        }
    }

    private static File resolveUniqueDownloadTarget(File dir, String fileName) {
        File candidate = new File(dir, fileName);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = fileName.lastIndexOf('.');
        String stem = (dot > 0) ? fileName.substring(0, dot) : fileName;
        String ext = (dot > 0) ? fileName.substring(dot) : "";
        for (int i = 1; i < 10000; ++i) {
            File numbered = new File(dir, stem + " (" + i + ")" + ext);
            if (!numbered.exists()) {
                return numbered;
            }
        }
        return new File(dir, stem + "_" + System.currentTimeMillis() + ext);
    }

    private void abortActiveFileTransfer() {
        if (activeFileOut != null) {
            try {
                activeFileOut.close();
            } catch (IOException ignored) {
                // ignore close errors on abort
            }
            activeFileOut = null;
        }
        if (activeFilePart != null && activeFilePart.exists()) {
            //noinspection ResultOfMethodCallIgnored
            activeFilePart.delete();
        }
        activeFilePart = null;
        activeFileTarget = null;
        activeFileTransferId = -1;
        activeFileBytesWritten = 0;
    }

    private void handleFileBegin(int transferId, long totalSize, String fileName) {
        abortActiveFileTransfer();
        if (!ControlPolicy.isValidFileName(fileName)) {
            Ln.w("Rejected invalid file transfer name: " + fileName);
            return;
        }
        File downloadDir = new File("/sdcard/Download");
        if (!downloadDir.exists() && !downloadDir.mkdirs()) {
            Ln.e("Could not create /sdcard/Download directory");
            return;
        }
        File target = resolveUniqueDownloadTarget(downloadDir, fileName);
        File part = new File(downloadDir, "." + target.getName() + ".sidekick.part");
        try {
            activeFileOut = new BufferedOutputStream(new FileOutputStream(part), 65536);
            activeFilePart = part;
            activeFileTarget = target;
            activeFileTransferId = transferId;
            activeFileBytesWritten = 0;
            Ln.i("Receiving file " + target.getName() + " (" + totalSize + " bytes)...");
        } catch (IOException e) {
            Ln.e("Failed to open file for transfer: " + part.getAbsolutePath(), e);
            abortActiveFileTransfer();
        }
    }

    private void handleFileChunk(int transferId, byte[] data) {
        if (activeFileOut == null || transferId != activeFileTransferId || data == null) {
            return;
        }
        try {
            activeFileOut.write(data);
            activeFileBytesWritten += data.length;
        } catch (IOException e) {
            Ln.e("Failed writing file transfer chunk", e);
            abortActiveFileTransfer();
        }
    }

    private void handleFileEnd(int transferId, boolean cancel) {
        if (transferId != activeFileTransferId || activeFileOut == null) {
            return;
        }
        if (cancel) {
            Ln.i("Cancelled file transfer #" + transferId);
            abortActiveFileTransfer();
            return;
        }
        File part = activeFilePart;
        File target = activeFileTarget;
        long bytes = activeFileBytesWritten;
        try {
            activeFileOut.flush();
            activeFileOut.close();
            activeFileOut = null;
            if (part != null && target != null) {
                if (!part.renameTo(target)) {
                    Ln.e("Failed to finalize transferred file to " + target.getAbsolutePath());
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                } else {
                    Ln.i("Saved transferred file: " + target.getAbsolutePath() + " (" + bytes + " bytes)");
                    scanFile(target.getAbsolutePath());
                }
            }
        } catch (IOException e) {
            Ln.e("Failed to finalize file transfer", e);
            if (part != null && part.exists()) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        } finally {
            activeFileOut = null;
            activeFilePart = null;
            activeFileTarget = null;
            activeFileTransferId = -1;
            activeFileBytesWritten = 0;
        }
    }

    /**
     * Stream a file from Android (e.g. Share Sheet via Companion AdminServer) to the connected desktop client.
     */
    private synchronized ExecutorService getFileTransferExecutor() {
        if (fileTransferExecutor == null) {
            fileTransferExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "file-transfer");
                t.setDaemon(true);
                return t;
            });
        }
        return fileTransferExecutor;
    }

    private synchronized ExecutorService getFileListExecutor() {
        if (fileListExecutor == null) {
            fileListExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "file-list");
                t.setDaemon(true);
                return t;
            });
        }
        return fileListExecutor;
    }

    private synchronized ExecutorService getListAppsExecutor() {
        if (listAppsExecutor == null) {
            listAppsExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "list-apps");
                t.setDaemon(true);
                return t;
            });
        }
        return listAppsExecutor;
    }

    private synchronized ExecutorService getFileThumbExecutor() {
        if (fileThumbExecutor == null) {
            fileThumbExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "file-thumb");
                t.setDaemon(true);
                return t;
            });
        }
        return fileThumbExecutor;
    }

    private static final class ListedFile {
        private final File file;
        private final long size;
        private final long mtime;

        private ListedFile(File file, long size, long mtime) {
            this.file = file;
            this.size = size;
            this.mtime = mtime;
        }
    }

    private static String escapeJsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); ++i) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private void handleFileListAsync(int requestId, String requestedPath) {
        if (sender == null) {
            return;
        }
        latestFileListRequestId.set(requestId);
        getFileListExecutor().submit(() -> {
            if (latestFileListRequestId.get() != requestId) {
                return;
            }
            List<ListedFile> files = new ArrayList<>();
            if (requestedPath == null || requestedPath.isEmpty()) {
                String[] defaults = {"/sdcard/Download", "/sdcard/DCIM/Camera", "/sdcard/Pictures/Screenshots"};
                for (String dirPath : defaults) {
                    if (latestFileListRequestId.get() != requestId) {
                        return;
                    }
                    collectRegularFiles(new File(dirPath), files, requestId);
                }
            } else {
                String canonical = ControlPolicy.validateFilePath(requestedPath);
                if (canonical != null) {
                    collectRegularFiles(new File(canonical), files, requestId);
                }
            }
            if (latestFileListRequestId.get() != requestId) {
                return;
            }
            Collections.sort(files, (a, b) -> Long.compare(b.mtime, a.mtime));
            int limit = Math.min(files.size(), 60);
            StringBuilder json = new StringBuilder(256 + limit * 128);
            json.append('[');
            int totalBytes = 2;
            boolean wroteAny = false;
            for (int i = 0; i < limit; ++i) {
                ListedFile item = files.get(i);
                File f = item.file;
                String canonicalPath;
                try {
                    canonicalPath = f.getCanonicalPath();
                } catch (IOException e) {
                    canonicalPath = f.getAbsolutePath();
                }
                String entry = "{\"name\":\"" + escapeJsonString(f.getName())
                        + "\",\"path\":\"" + escapeJsonString(canonicalPath)
                        + "\",\"size\":" + item.size
                        + ",\"mtime\":" + item.mtime
                        + '}';
                int entryBytes = entry.getBytes(StandardCharsets.UTF_8).length + (wroteAny ? 1 : 0);
                if (totalBytes + entryBytes > 240_000) {
                    break;
                }
                if (wroteAny) {
                    json.append(',');
                }
                json.append(entry);
                totalBytes += entryBytes;
                wroteAny = true;
            }
            json.append(']');
            if (latestFileListRequestId.get() != requestId) {
                return;
            }
            try {
                sender.sendBlocking(DeviceMessage.createFileList(requestId, json.toString()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void collectRegularFiles(File dir, List<ListedFile> out, int requestId) {
        if (!dir.isDirectory()) {
            return;
        }
        String[] names = dir.list();
        if (names == null) {
            return;
        }
        String dirPath = dir.getPath();
        for (int i = 0; i < names.length; ++i) {
            if ((i & 63) == 0 && (latestFileListRequestId.get() != requestId || Thread.currentThread().isInterrupted())) {
                return;
            }
            String name = names[i];
            if (name.startsWith(".")) {
                continue;
            }
            String fullPath = dirPath + '/' + name;
            try {
                StructStat st = Os.stat(fullPath);
                if (OsConstants.S_ISREG(st.st_mode)) {
                    out.add(new ListedFile(new File(fullPath), st.st_size, st.st_mtime * 1000L));
                }
            } catch (ErrnoException e) {
                // Skip unreadable or vanished entries
            }
        }
    }

    private void handleFilePullAsync(int transferId, String requestedPath) {
        if (sender == null) {
            return;
        }
        getFileTransferExecutor().submit(() -> {
            String canonical = ControlPolicy.validateFilePath(requestedPath);
            if (canonical == null) {
                Ln.w("Rejected file_pull path: " + requestedPath);
                try {
                    sender.sendBlocking(DeviceMessage.createFileEnd(transferId, true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            File f = new File(canonical);
            if (!f.isFile() || !ControlPolicy.isValidFileName(f.getName())) {
                Ln.w("file_pull target is invalid: " + canonical);
                try {
                    sender.sendBlocking(DeviceMessage.createFileEnd(transferId, true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            boolean opened = false;
            try (InputStream in = new BufferedInputStream(new FileInputStream(f), ControlPolicy.FILE_CHUNK_MAX_BYTES)) {
                opened = true;
                sendFileToClient(transferId, f.getName(), f.length(), in);
            } catch (IOException e) {
                Ln.e("file_pull failed for " + canonical, e);
                if (!opened) {
                    try {
                        sender.sendBlocking(DeviceMessage.createFileEnd(transferId, true));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
    }

    /**
     * Stream a file from Android (e.g. Share Sheet via Companion AdminServer) to the connected desktop client.
     */
    public boolean sendFileToClient(String fileName, long totalSize, InputStream in) throws IOException {
        return sendFileToClient(nextOutgoingTransferId.getAndIncrement(), fileName, totalSize, in);
    }

    public boolean sendFileToClient(int transferId, String fileName, long totalSize, InputStream in) throws IOException {
        if (sender == null || in == null || !ControlPolicy.isValidFileName(fileName) || totalSize < 0) {
            return false;
        }
        synchronized (outgoingFileLock) {
            boolean ok = true;
            long sent = 0;
            try {
                sender.sendBlocking(DeviceMessage.createFileBegin(transferId, totalSize, fileName));
                byte[] buffer = new byte[ControlPolicy.FILE_CHUNK_MAX_BYTES];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (n == 0) {
                        continue;
                    }
                    byte[] chunk = (n == buffer.length) ? buffer.clone() : Arrays.copyOf(buffer, n);
                    sender.sendBlocking(DeviceMessage.createFileChunk(transferId, chunk));
                    sent += n;
                }
                if (totalSize > 0 && sent != totalSize) {
                    Ln.w("Outgoing file truncated: expected " + totalSize + " bytes, read " + sent);
                    ok = false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ok = false;
            } catch (IOException e) {
                Ln.e("Error reading outgoing file " + fileName, e);
                ok = false;
            }
            try {
                sender.sendBlocking(DeviceMessage.createFileEnd(transferId, !ok));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ok = false;
            }
            if (ok) {
                Ln.i("Sent file to Mac: " + fileName + " (" + sent + " bytes)");
            }
            return ok;
        }
    }

    private void handleListAppsAsync(int requestId) {
        if (sender == null) {
            return;
        }
        ControlPolicy policy = controlChannel.getPolicy();
        if (policy != null && !policy.allowListAppsRequest()) {
            Ln.w("Rejected list_apps request: cooldown active");
            return;
        }
        getListAppsExecutor().submit(() -> {
            List<DeviceApp> apps = Device.listApps();
            StringBuilder json = new StringBuilder(Math.max(256, apps.size() * 80));
            json.append('[');
            int totalBytes = 2; // '[' and ']'
            final int maxBytes = ControlPolicy.MESSAGE_MAX_SIZE - 9; // 256 KiB minus 9-byte DeviceMessage header
            boolean wroteAny = false;
            for (DeviceApp app : apps) {
                String pkg = app.getPackageName() != null ? app.getPackageName() : "";
                String name = app.getName() != null ? app.getName() : "";
                String entry = "{\"package\":\"" + escapeJsonString(pkg)
                        + "\",\"name\":\"" + escapeJsonString(name)
                        + "\",\"system\":" + app.isSystem()
                        + '}';
                int entryBytes = entry.getBytes(StandardCharsets.UTF_8).length + (wroteAny ? 1 : 0);
                if (totalBytes + entryBytes > maxBytes) {
                    break;
                }
                if (wroteAny) {
                    json.append(',');
                }
                json.append(entry);
                totalBytes += entryBytes;
                wroteAny = true;
            }
            json.append(']');
            try {
                sender.sendBlocking(DeviceMessage.createAppList(requestId, json.toString()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void handleGetFileThumbAsync(int requestId, String requestedPath) {
        if (sender == null) {
            return;
        }
        getFileThumbExecutor().submit(() -> {
            String canonical = ControlPolicy.validateFileThumbPath(requestedPath);
            byte[] jpeg = canonical != null ? decodeFileThumbnail(canonical) : null;
            if (canonical == null) {
                Ln.w("Rejected get_file_thumb path: " + requestedPath);
            }
            try {
                sender.sendBlocking(DeviceMessage.createFileThumb(requestId, jpeg != null ? jpeg : new byte[0]));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static byte[] decodeFileThumbnail(String canonicalPath) {
        File file = new File(canonicalPath);
        if (!file.isFile()) {
            return null;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(canonicalPath, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            return null;
        }

        final int targetSize = 96;
        int inSampleSize = 1;
        int halfW = opts.outWidth / 2;
        int halfH = opts.outHeight / 2;
        while ((halfW / inSampleSize) >= targetSize && (halfH / inSampleSize) >= targetSize) {
            inSampleSize *= 2;
        }
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = inSampleSize;
        Bitmap decoded = BitmapFactory.decodeFile(canonicalPath, opts);
        if (decoded == null) {
            return null;
        }

        Bitmap thumb = decoded;
        int w = decoded.getWidth();
        int h = decoded.getHeight();
        if (w > targetSize || h > targetSize) {
            float scale = Math.min((float) targetSize / w, (float) targetSize / h);
            int dstW = Math.max(1, Math.round(w * scale));
            int dstH = Math.max(1, Math.round(h * scale));
            thumb = Bitmap.createScaledBitmap(decoded, dstW, dstH, true);
            if (thumb != decoded) {
                decoded.recycle();
            }
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] jpeg = null;
        for (int quality = 80; quality >= 20; quality -= 20) {
            baos.reset();
            thumb.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            if (baos.size() <= ControlPolicy.FILE_THUMB_MAX_BYTES) {
                jpeg = baos.toByteArray();
                break;
            }
        }
        thumb.recycle();
        return jpeg;
    }
}
