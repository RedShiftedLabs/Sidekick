package com.genymobile.scrcpy.control;

import com.genymobile.scrcpy.util.Ln;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;

public final class DeviceMessageSender {

    private static final int QUEUE_CAPACITY = 16;
    private static final int VIBRATE_QUEUE_CAPACITY = 8;

    private final ControlChannel controlChannel;

    private Thread thread;
    private final Object lock = new Object();
    private final Deque<DeviceMessage> queue = new ArrayDeque<>(QUEUE_CAPACITY);
    private final Deque<DeviceMessage> vibrateQueue = new ArrayDeque<>(VIBRATE_QUEUE_CAPACITY);

    public DeviceMessageSender(ControlChannel controlChannel) {
        this.controlChannel = controlChannel;
    }

    public void send(DeviceMessage msg) {
        synchronized (lock) {
            if (msg.getType() == DeviceMessage.TYPE_VIBRATE) {
                enqueueVibrateLocked(msg);
                return;
            }
            if (queue.size() >= QUEUE_CAPACITY) {
                Ln.w("Device message dropped: " + msg.getType());
                return;
            }
            queue.addLast(msg);
            lock.notifyAll();
        }
    }

    public void sendBlocking(DeviceMessage msg) throws InterruptedException {
        synchronized (lock) {
            if (msg.getType() == DeviceMessage.TYPE_VIBRATE) {
                enqueueVibrateLocked(msg);
                return;
            }
            while (queue.size() >= QUEUE_CAPACITY) {
                lock.wait();
            }
            queue.addLast(msg);
            lock.notifyAll();
        }
    }

    private void enqueueVibrateLocked(DeviceMessage msg) {
        DeviceMessage tail = vibrateQueue.peekLast();
        if (tail != null && tail.getFlag() == msg.getFlag()) {
            return;
        }
        if (vibrateQueue.size() >= VIBRATE_QUEUE_CAPACITY) {
            // Drop oldest ON/OFF pair to bound queue size without inverting edge order
            vibrateQueue.removeFirst();
            if (!vibrateQueue.isEmpty()) {
                vibrateQueue.removeFirst();
            }
        }
        vibrateQueue.addLast(msg);
        lock.notifyAll();
    }

    private void loop() throws IOException, InterruptedException {
        while (!Thread.currentThread().isInterrupted()) {
            DeviceMessage msg;
            synchronized (lock) {
                while (vibrateQueue.isEmpty() && queue.isEmpty()) {
                    lock.wait();
                }
                if (!vibrateQueue.isEmpty()) {
                    msg = vibrateQueue.removeFirst();
                } else {
                    msg = queue.removeFirst();
                    lock.notifyAll();
                }
            }
            controlChannel.send(msg);
        }
    }

    public void start() {
        thread = new Thread(() -> {
            try {
                loop();
            } catch (IOException | InterruptedException e) {
                // this is expected on close
            } finally {
                Ln.d("Device message sender stopped");
            }
        }, "control-send");
        thread.start();
    }

    public void stop() {
        if (thread != null) {
            thread.interrupt();
        }
    }

    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
    }
}
