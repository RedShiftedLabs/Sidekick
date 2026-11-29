package com.genymobile.scrcpy.device;

import com.genymobile.scrcpy.control.ControlChannel;
import com.genymobile.scrcpy.control.ControlPolicy;
import com.genymobile.scrcpy.net.TlsGate;
import com.genymobile.scrcpy.util.StringUtils;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public final class DesktopConnection implements Closeable {

    private static final int DEVICE_NAME_FIELD_LENGTH = 64;

    private static final String SOCKET_NAME_PREFIX = "scrcpy";

    // All sockets of one session must arrive within this delay after the first one
    private static final long SESSION_ASSEMBLY_TIMEOUT_MS = 10_000;

    /** One of the (up to) three sockets of a session, whatever the transport. */
    private interface Transport extends Closeable {
        InputStream in() throws IOException;

        OutputStream out() throws IOException;

        StreamWriter writer() throws IOException;

        void shutdown() throws IOException;
    }

    private static final class LocalTransport implements Transport {
        private final LocalSocket socket;

        LocalTransport(LocalSocket socket) {
            this.socket = socket;
        }

        @Override
        public InputStream in() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream out() throws IOException {
            return socket.getOutputStream();
        }

        @Override
        public StreamWriter writer() throws IOException {
            return StreamWriter.fromFd(socket.getFileDescriptor());
        }

        @Override
        public void shutdown() throws IOException {
            socket.shutdownInput();
            socket.shutdownOutput();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static final class TlsTransport implements Transport {
        private final Socket socket;
        private final OutputStream out;
        private final StreamWriter writer;

        TlsTransport(Socket socket) throws IOException {
            this.socket = socket;
            // Buffered: packet header + payload leave in as few TLS records as possible (flushed by StreamWriter.flush())
            this.out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
            this.writer = StreamWriter.fromStream(out);
        }

        @Override
        public InputStream in() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream out() {
            return out;
        }

        @Override
        public StreamWriter writer() {
            return writer;
        }

        @Override
        public void shutdown() throws IOException {
            // SSLSocket does not support shutdownInput()/shutdownOutput(): closing sends close_notify
            socket.close();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private final Transport video;
    private final Transport audio;
    private final Transport control;
    private final StreamWriter videoWriter;
    private final StreamWriter audioWriter;
    private final ControlChannel controlChannel;
    private final String peerLabel;
    private final String peerFingerprint;
    private final String peerAddress;

    private DesktopConnection(Transport video, Transport audio, Transport control, ControlPolicy policy,
                              String peerLabel, String peerFingerprint, String peerAddress) throws IOException {
        this.video = video;
        this.audio = audio;
        this.control = control;
        this.peerLabel = peerLabel;
        this.peerFingerprint = peerFingerprint;
        this.peerAddress = peerAddress;

        videoWriter = video != null ? video.writer() : null;
        audioWriter = audio != null ? audio.writer() : null;
        controlChannel = control != null ? new ControlChannel(control.in(), control.out(), policy) : null;
    }

    // ---------------------------------------------------------------------------------------------
    // adb tunnel (unchanged behavior)
    // ---------------------------------------------------------------------------------------------

    private static LocalSocket connect(String abstractName) throws IOException {
        LocalSocket localSocket = new LocalSocket();
        localSocket.connect(new LocalSocketAddress(abstractName));
        return localSocket;
    }

    private static String getSocketName(int scid) {
        if (scid == -1) {
            // If no SCID is set, use "scrcpy" to simplify using scrcpy-server alone
            return SOCKET_NAME_PREFIX;
        }

        return SOCKET_NAME_PREFIX + String.format("_%08x", scid);
    }

    public static DesktopConnection open(int scid, boolean tunnelForward, boolean video, boolean audio, boolean control, boolean sendDummyByte,
            ControlPolicy policy) throws IOException {
        String socketName = getSocketName(scid);

        LocalSocket videoSocket = null;
        LocalSocket audioSocket = null;
        LocalSocket controlSocket = null;
        try {
            if (tunnelForward) {
                try (LocalServerSocket localServerSocket = new LocalServerSocket(socketName)) {
                    if (video) {
                        videoSocket = localServerSocket.accept();
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            videoSocket.getOutputStream().write(0);
                            sendDummyByte = false;
                        }
                    }
                    if (audio) {
                        audioSocket = localServerSocket.accept();
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            audioSocket.getOutputStream().write(0);
                            sendDummyByte = false;
                        }
                    }
                    if (control) {
                        controlSocket = localServerSocket.accept();
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            controlSocket.getOutputStream().write(0);
                            sendDummyByte = false;
                        }
                    }
                }
            } else {
                if (video) {
                    videoSocket = connect(socketName);
                }
                if (audio) {
                    audioSocket = connect(socketName);
                }
                if (control) {
                    controlSocket = connect(socketName);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (videoSocket != null) {
                videoSocket.close();
            }
            if (audioSocket != null) {
                audioSocket.close();
            }
            if (controlSocket != null) {
                controlSocket.close();
            }
            throw e;
        }

        return new DesktopConnection(videoSocket != null ? new LocalTransport(videoSocket) : null,
                audioSocket != null ? new LocalTransport(audioSocket) : null,
                controlSocket != null ? new LocalTransport(controlSocket) : null, policy, null, null, null);
    }

    // ---------------------------------------------------------------------------------------------
    // Authenticated TLS (daemon mode)
    // ---------------------------------------------------------------------------------------------

    /**
     * Wait for one client to open all the sockets of a session over authenticated TLS.
     *
     * <p>Every socket is already authenticated by {@link TlsGate}. Here we additionally require that all the
     * sockets of a session use the SAME pinned key, that each role is claimed once, and that the whole set arrives
     * in time. Otherwise the partial session is discarded and the daemon goes back to idle.</p>
     *
     * @return the connection, or {@code null} if the session could not be assembled
     */
    public static DesktopConnection openTls(TlsGate gate, boolean video, boolean audio, boolean control, boolean sendDummyByte,
            ControlPolicy policy, TlsGate.Log log) throws IOException, InterruptedException {
        return openTls(gate, video, audio, control, sendDummyByte, policy, log, null);
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    public static DesktopConnection openTls(TlsGate gate, boolean video, boolean audio, boolean control, boolean sendDummyByte,
            ControlPolicy policy, TlsGate.Log log, String requiredFingerprint) throws IOException, InterruptedException {
        Socket[] sockets = new Socket[3]; // indexed by role
        boolean[] wanted = new boolean[] {video, audio, control};
        int remaining = (video ? 1 : 0) + (audio ? 1 : 0) + (control ? 1 : 0);

        String fingerprint = requiredFingerprint;
        String label = null;
        String address = null;
        long deadline = 0;
        boolean hasFirstSocket = false;
        boolean assembled = false;
        boolean interrupted = false;
        if (requiredFingerprint != null) {
            gate.setAssemblyFingerprint(requiredFingerprint);
        }
        try {
            while (remaining > 0) {
                TlsGate.Peer peer;
                if (!hasFirstSocket) {
                    // idle: wait as long as needed for the first socket (wakes up regularly to honor interruption)
                    do {
                        peer = gate.poll(1000);
                    } while (peer == null);
                } else {
                    long left = deadline - System.currentTimeMillis();
                    peer = left > 0 ? gate.poll(left) : null;
                    if (peer == null) {
                        log.warn("Incomplete session (timeout), discarding");
                        closeAll(sockets);
                        return null;
                    }
                }

                if (peer.role < 0 || peer.role >= wanted.length) {
                    log.warn("Invalid role " + peer.role + ", dropped");
                    closeQuietly(peer.socket);
                    continue;
                }

                if (fingerprint == null) {
                    fingerprint = peer.fingerprint;
                    // Lock session assembly to this pinned key while remaining sockets connect
                    gate.setAssemblyFingerprint(fingerprint);
                } else if (!fingerprint.equals(peer.fingerprint)) {
                    log.warn("Socket from a different key during session assembly, dropped");
                    closeQuietly(peer.socket);
                    continue;
                }

                if (!hasFirstSocket) {
                    hasFirstSocket = true;
                    label = peer.label;
                    address = peer.address;
                    deadline = System.currentTimeMillis() + SESSION_ASSEMBLY_TIMEOUT_MS;
                    log.info("Client \"" + peer.label + "\" connected from " + peer.address);
                }

                if (!wanted[peer.role] || sockets[peer.role] != null) {
                    log.warn("Unexpected or duplicate role " + peer.role + ", dropped");
                    closeQuietly(peer.socket);
                    continue;
                }
                sockets[peer.role] = peer.socket;
                --remaining;
            }

            // All session sockets arrived: pause new accepts during session transition
            gate.setAccepting(false);
            gate.setAssemblyFingerprint(null);
            assembled = true;
        } catch (InterruptedException e) {
            interrupted = true;
            closeAll(sockets);
            throw e;
        } catch (RuntimeException e) {
            closeAll(sockets);
            throw e;
        } finally {
            if (!assembled) {
                if (interrupted || Thread.currentThread().isInterrupted()) {
                    gate.clearAssembly();
                } else {
                    gate.resetAssembly();
                }
            }
        }

        try {
            Transport videoT = video ? new TlsTransport(sockets[TlsGate.ROLE_VIDEO]) : null;
            Transport audioT = audio ? new TlsTransport(sockets[TlsGate.ROLE_AUDIO]) : null;
            Transport controlT = control ? new TlsTransport(sockets[TlsGate.ROLE_CONTROL]) : null;

            // Same convention as the adb tunnel: the first socket (video, audio, control) gets the dummy byte
            if (sendDummyByte) {
                Transport first = videoT != null ? videoT : (audioT != null ? audioT : controlT);
                if (first != null) {
                    first.out().write(0);
                    first.out().flush();
                }
            }

            return new DesktopConnection(videoT, audioT, controlT, policy, label, fingerprint, address);
        } catch (IOException | RuntimeException e) {
            closeAll(sockets);
            gate.resetAssembly();
            throw e;
        }
    }

    private static void closeAll(Socket[] sockets) {
        for (Socket s : sockets) {
            if (s != null) {
                closeQuietly(s);
            }
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // ignore
        }
    }

    private Transport getFirstTransport() {
        if (video != null) {
            return video;
        }
        if (audio != null) {
            return audio;
        }
        return control;
    }

    public void shutdown() throws IOException {
        if (video != null) {
            video.shutdown();
        }
        if (audio != null) {
            audio.shutdown();
        }
        if (control != null) {
            control.shutdown();
        }
    }

    public void close() throws IOException {
        if (video != null) {
            video.close();
        }
        if (audio != null) {
            audio.close();
        }
        if (control != null) {
            control.close();
        }
    }

    public void sendDeviceMeta(String deviceName) throws IOException {
        byte[] buffer = new byte[DEVICE_NAME_FIELD_LENGTH];

        byte[] deviceNameBytes = deviceName.getBytes(StandardCharsets.UTF_8);
        int len = StringUtils.getUtf8TruncationIndex(deviceNameBytes, DEVICE_NAME_FIELD_LENGTH - 1);
        System.arraycopy(deviceNameBytes, 0, buffer, 0, len);
        // byte[] are always 0-initialized in java, no need to set '\0' explicitly

        StreamWriter writer = getFirstTransport().writer();
        writer.write(ByteBuffer.wrap(buffer, 0, buffer.length));
        writer.flush();
    }

    public StreamWriter getVideoWriter() {
        return videoWriter;
    }

    public StreamWriter getAudioWriter() {
        return audioWriter;
    }

    public ControlChannel getControlChannel() {
        return controlChannel;
    }

    public String getPeerLabel() {
        return peerLabel;
    }

    public String getPeerFingerprint() {
        return peerFingerprint;
    }

    public String getPeerAddress() {
        return peerAddress;
    }
}
