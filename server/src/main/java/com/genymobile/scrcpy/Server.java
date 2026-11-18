package com.genymobile.scrcpy;

import com.genymobile.scrcpy.audio.AudioCapture;
import com.genymobile.scrcpy.audio.AudioCodec;
import com.genymobile.scrcpy.audio.AudioDirectCapture;
import com.genymobile.scrcpy.audio.AudioEncoder;
import com.genymobile.scrcpy.audio.AudioPlaybackCapture;
import com.genymobile.scrcpy.audio.AudioRawRecorder;
import com.genymobile.scrcpy.audio.AudioSource;
import com.genymobile.scrcpy.control.ControlChannel;
import com.genymobile.scrcpy.control.ControlPolicy;
import com.genymobile.scrcpy.control.Controller;
import com.genymobile.scrcpy.device.DesktopConnection;
import com.genymobile.scrcpy.device.Device;
import com.genymobile.scrcpy.device.Streamer;
import com.genymobile.scrcpy.model.ConfigurationException;
import com.genymobile.scrcpy.model.NewDisplay;
import com.genymobile.scrcpy.net.TlsGate;
import com.genymobile.scrcpy.opengl.OpenGLRunner;
import com.genymobile.scrcpy.util.Ln;
import com.genymobile.scrcpy.util.LogUtils;
import com.genymobile.scrcpy.video.CameraCapture;
import com.genymobile.scrcpy.video.NewDisplayCapture;
import com.genymobile.scrcpy.video.ScreenCapture;
import com.genymobile.scrcpy.video.SurfaceCapture;
import com.genymobile.scrcpy.video.SurfaceEncoder;
import com.genymobile.scrcpy.video.VideoSource;
import com.genymobile.scrcpy.wrappers.ServiceManager;

import android.annotation.SuppressLint;
import android.os.Build;
import android.os.Looper;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public final class Server {

    public static final String SERVER_PATH;

    static {
        String[] classPaths = System.getProperty("java.class.path").split(File.pathSeparator);
        // By convention, scrcpy is always executed with the absolute path of scrcpy-server.jar as the first item in the classpath
        SERVER_PATH = classPaths[0];
    }

    private static class Completion {
        private int running;
        private boolean fatalError;
        private final CountDownLatch latch;

        Completion(int running, CountDownLatch latch) {
            this.running = running;
            this.latch = latch;
        }

        synchronized void addCompleted(boolean fatalError) {
            --running;
            if (fatalError) {
                this.fatalError = true;
            }
            if (running == 0 || this.fatalError) {
                if (latch != null) {
                    latch.countDown();
                } else {
                    Looper.getMainLooper().quitSafely();
                }
            }
        }
    }

    private Server() {
        // not instantiable
    }

    private static void validatePlatformOptions(Options options) throws ConfigurationException {
        if (Build.VERSION.SDK_INT < AndroidVersions.API_31_ANDROID_12 && options.getVideoSource() == VideoSource.CAMERA) {
            Ln.e("Camera mirroring is not supported before Android 12");
            throw new ConfigurationException("Camera mirroring is not supported");
        }

        if (Build.VERSION.SDK_INT < AndroidVersions.API_29_ANDROID_10) {
            if (options.getNewDisplay() != null) {
                Ln.e("New virtual display is not supported before Android 10");
                throw new ConfigurationException("New virtual display is not supported");
            }
            if (options.getDisplayImePolicy() != -1) {
                Ln.e("Display IME policy is not supported before Android 10");
                throw new ConfigurationException("Display IME policy is not supported");
            }
        }
    }

    private static void runSession(DesktopConnection connection, Options options, CleanUp cleanUp, boolean daemonMode)
            throws IOException {
        boolean control = options.getControl();
        boolean video = options.getVideo();
        boolean audio = options.getAudio();

        List<AsyncProcessor> asyncProcessors = new ArrayList<>();
        Controller controller = null;

        try {
            if (options.getSendDeviceMeta()) {
                connection.sendDeviceMeta(Device.getDeviceName());
            }

            if (control) {
                ControlChannel controlChannel = connection.getControlChannel();
                controller = new Controller(controlChannel, cleanUp, options);
                asyncProcessors.add(controller);
            }

            if (audio) {
                AudioCodec audioCodec = options.getAudioCodec();
                AudioSource audioSource = options.getAudioSource();
                AudioCapture audioCapture;
                if (audioSource.isDirect()) {
                    audioCapture = new AudioDirectCapture(audioSource);
                } else {
                    audioCapture = new AudioPlaybackCapture(options.getAudioDup());
                }

                Streamer audioStreamer = new Streamer(connection.getAudioWriter(), audioCodec, options.getSendStreamMeta(),
                        options.getSendFrameMeta());
                AsyncProcessor audioRecorder;
                if (audioCodec == AudioCodec.RAW) {
                    audioRecorder = new AudioRawRecorder(audioCapture, audioStreamer);
                } else {
                    audioRecorder = new AudioEncoder(audioCapture, audioStreamer, options);
                }
                asyncProcessors.add(audioRecorder);
            }

            if (video) {
                Streamer videoStreamer = new Streamer(connection.getVideoWriter(), options.getVideoCodec(), options.getSendStreamMeta(),
                        options.getSendFrameMeta());
                SurfaceCapture surfaceCapture;
                if (options.getVideoSource() == VideoSource.DISPLAY) {
                    NewDisplay newDisplay = options.getNewDisplay();
                    if (newDisplay != null) {
                        surfaceCapture = new NewDisplayCapture(controller, options);
                    } else {
                        assert options.getDisplayId() != Device.DISPLAY_ID_NONE;
                        surfaceCapture = new ScreenCapture(controller, options);
                    }
                } else {
                    surfaceCapture = new CameraCapture(options);
                }
                SurfaceEncoder surfaceEncoder = new SurfaceEncoder(surfaceCapture, videoStreamer, options);
                asyncProcessors.add(surfaceEncoder);

                if (controller != null) {
                    controller.setSurfaceCapture(surfaceCapture);
                }
            }

            CountDownLatch latch = daemonMode ? new CountDownLatch(1) : null;
            Completion completion = new Completion(asyncProcessors.size(), latch);
            for (AsyncProcessor asyncProcessor : asyncProcessors) {
                asyncProcessor.start((fatalError) -> {
                    completion.addCompleted(fatalError);
                });
            }

            if (daemonMode) {
                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                Looper.loop(); // interrupted by the Completion implementation
            }
        } finally {
            if (cleanUp != null) {
                cleanUp.interrupt();
            }
            for (AsyncProcessor asyncProcessor : asyncProcessors) {
                asyncProcessor.stop();
            }

            try {
                connection.shutdown();
            } catch (IOException e) {
                // ignore on shutdown
            }

            try {
                if (cleanUp != null) {
                    cleanUp.join();
                }
                for (AsyncProcessor asyncProcessor : asyncProcessors) {
                    asyncProcessor.join();
                }

                if (!daemonMode) {
                    OpenGLRunner.shutdown();
                }
            } catch (InterruptedException e) {
                // ignore
            }

            if (daemonMode && options.getVideoSource() != VideoSource.CAMERA) {
                int targetDisplayId = options.getDisplayId() != Device.DISPLAY_ID_NONE ? options.getDisplayId() : 0;
                if (Device.isScreenOn(targetDisplayId)) {
                    if (options.getPowerOffScreenOnClose()) {
                        Device.powerOffScreen(targetDisplayId);
                    } else if (controller != null && controller.isKeepDisplayPowerOff()) {
                        Device.setDisplayPower(targetDisplayId, true);
                    }
                }
            }

            try {
                connection.close();
            } catch (IOException e) {
                // ignore on close
            }
        }
    }

    private static void scrcpy(Options options) throws IOException, ConfigurationException {
        validatePlatformOptions(options);

        CleanUp cleanUp = null;
        if (options.getCleanup()) {
            cleanUp = CleanUp.start(options);
        }

        int scid = options.getScid();
        boolean tunnelForward = options.isTunnelForward();
        boolean control = options.getControl();
        boolean video = options.getVideo();
        boolean audio = options.getAudio();
        boolean sendDummyByte = options.getSendDummyByte();
        boolean camera = options.getVideoSource() == VideoSource.CAMERA;

        Workarounds.apply();

        DesktopConnection connection = DesktopConnection.open(scid, tunnelForward, video, audio, control, sendDummyByte,
                ControlPolicy.allowAll(camera));
        runSession(connection, options, cleanUp, false);
    }

    private static char[] readPasswordFile(String path) throws IOException {
        if (path == null || path.isEmpty()) {
            return new char[0];
        }
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            return line != null ? line.trim().toCharArray() : new char[0];
        }
    }

    private static void scrcpyTlsDaemon(Options options) throws IOException, GeneralSecurityException, ConfigurationException {
        validatePlatformOptions(options);

        String keystorePath = options.getTlsKeystore();
        String clientsPath = options.getTlsClients();
        if (keystorePath == null || clientsPath == null) {
            throw new ConfigurationException("TLS daemon requires tls_keystore and tls_clients options");
        }

        File keystoreFile = new File(keystorePath);
        File clientsFile = new File(clientsPath);
        File armedFile = options.getTlsArmedFile() != null ? new File(options.getTlsArmedFile()) : null;

        Workarounds.apply();
        // Initialize clipboard manager on the main thread before starting the daemon loop
        ServiceManager.getClipboardManager();

        TlsGate.Log tlsLog = new TlsGate.Log() {
            @Override
            public void info(String message) {
                Ln.i("[TLS] " + message);
            }

            @Override
            public void warn(String message) {
                Ln.w("[TLS] " + message);
            }

            @Override
            public void error(String message, Throwable t) {
                Ln.e("[TLS] " + message, t);
            }
        };

        char[] password = readPasswordFile(options.getTlsKeystorePassFile());
        TlsGate gate;
        try {
            gate = new TlsGate(options.getTlsBind(), options.getTlsPort(), keystoreFile, password, clientsFile, armedFile, tlsLog);
        } finally {
            Arrays.fill(password, '\0');
        }

        boolean camera = options.getVideoSource() == VideoSource.CAMERA;
        ControlPolicy policy = new ControlPolicy(options.getControlGroups(), camera);

        Ln.i("Persistent TLS 1.3 daemon listening on "
                + (options.getTlsBind() != null ? options.getTlsBind() : "0.0.0.0")
                + ":" + gate.getLocalPort());

        Thread daemonThread = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    DesktopConnection connection = null;
                    try {
                        connection = DesktopConnection.openTls(gate, options.getVideo(), options.getAudio(), options.getControl(),
                                options.getSendDummyByte(), policy, tlsLog);
                        if (connection == null) {
                            continue;
                        }
                        Ln.i("TLS session started");
                        runSession(connection, options, null, true);
                        Ln.i("TLS session ended, returning to idle");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Throwable t) {
                        Ln.e("TLS session error", t);
                        if (connection != null) {
                            try {
                                connection.close();
                            } catch (IOException ignored) {
                                // ignore
                            }
                        }
                    } finally {
                        gate.setAccepting(true);
                    }
                }
            } finally {
                try {
                    gate.close();
                } catch (IOException e) {
                    // ignore
                }
                Looper.getMainLooper().quitSafely();
            }
        }, "tls-daemon");
        daemonThread.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            daemonThread.interrupt();
            try {
                gate.close();
            } catch (IOException e) {
                // ignore
            }
        }, "tls-shutdown"));

        Looper.loop();
        try {
            OpenGLRunner.shutdown();
        } catch (InterruptedException e) {
            // ignore
        }
    }

    private static void prepareMainLooper() {
        // Like Looper.prepareMainLooper(), but with quitAllowed set to true
        Looper.prepare();
        synchronized (Looper.class) {
            try {
                @SuppressLint("DiscouragedPrivateApi")
                Field field = Looper.class.getDeclaredField("sMainLooper");
                field.setAccessible(true);
                field.set(null, Looper.myLooper());
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    public static void main(String... args) {
        int status = 0;
        try {
            internalMain(args);
        } catch (Throwable t) {
            Ln.e(t.getMessage(), t);
            status = 1;
        } finally {
            // By default, the Java process exits when all non-daemon threads are terminated.
            // The Android SDK might start some non-daemon threads internally, preventing the scrcpy server to exit.
            // So force the process to exit explicitly.
            System.exit(status);
        }
    }

    private static void internalMain(String... args) throws Exception {
        Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            Ln.e("Exception on thread " + t, e);
            if (defaultHandler != null) {
                defaultHandler.uncaughtException(t, e);
            }
        });

        dropRootPrivileges();

        prepareMainLooper();

        Options options = Options.parse(args);

        Ln.disableSystemStreams();
        Ln.initLogLevel(options.getLogLevel());

        Ln.i("Device: [" + Build.MANUFACTURER + "] " + Build.BRAND + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE + ")");

        if (options.getList()) {
            if (options.getCleanup()) {
                CleanUp.unlinkSelf();
            }

            if (options.getListEncoders()) {
                Ln.i(LogUtils.buildVideoEncoderListMessage());
                Ln.i(LogUtils.buildAudioEncoderListMessage());
            }
            if (options.getListDisplays()) {
                Ln.i(LogUtils.buildDisplayListMessage());
            }
            if (options.getListCameras() || options.getListCameraSizes()) {
                Workarounds.apply();
                Ln.i(LogUtils.buildCameraListMessage(options.getListCameraSizes()));
            }
            if (options.getListApps()) {
                Workarounds.apply();
                Ln.i("Processing Android apps... (this may take some time)");
                Ln.i(LogUtils.buildAppListMessage());
            }
            // Just print the requested data, do not mirror
            return;
        }

        try {
            if (options.getTlsPort() > 0) {
                scrcpyTlsDaemon(options);
            } else {
                scrcpy(options);
            }
        } catch (ConfigurationException e) {
            // Do not print stack trace, a user-friendly error-message has already been logged
        }
    }

    @SuppressWarnings("deprecation")
    private static void dropRootPrivileges() {
        try {
            if (Os.getuid() == 0) {
                // Copy-paste does not work with root user
                // <https://github.com/Genymobile/scrcpy/issues/6224>
                Os.setuid(2000);
            }
        } catch (Exception e) {
            Ln.w("Cannot set UID", e);
        }
    }
}
