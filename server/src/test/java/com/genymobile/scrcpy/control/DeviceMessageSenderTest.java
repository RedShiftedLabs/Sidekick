package com.genymobile.scrcpy.control;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;

public class DeviceMessageSenderTest {

    @Test
    public void testVibratePrioritizedAndOrderedWhenQueueIsFull() throws IOException, InterruptedException {
        PipedOutputStream pos = new PipedOutputStream();
        PipedInputStream pis = new PipedInputStream(pos, 65536);
        ControlChannel channel = new ControlChannel(new ByteArrayInputStream(new byte[0]), pos, ControlPolicy.allowAll(false));
        DeviceMessageSender sender = new DeviceMessageSender(channel);

        // Fill main queue to capacity (16) before starting sender thread
        for (int i = 0; i < 16; ++i) {
            sender.send(DeviceMessage.createAckClipboard(100L + i));
        }

        // Enqueue vibrate ON -> OFF -> ON -> OFF while main queue is completely full
        sender.send(DeviceMessage.createVibrate(true));
        sender.send(DeviceMessage.createVibrate(true)); // duplicate tail must collapse
        sender.send(DeviceMessage.createVibrate(false));
        sender.send(DeviceMessage.createVibrate(true));
        sender.send(DeviceMessage.createVibrate(false));

        sender.start();

        try {
            DataInputStream dis = new DataInputStream(pis);
            // Vibrate edges must arrive first and in exact alternating order (true, false, true, false)
            boolean[] expectedStates = {true, false, true, false};
            for (boolean expected : expectedStates) {
                Assert.assertEquals(DeviceMessage.TYPE_VIBRATE, dis.readUnsignedByte());
                Assert.assertEquals(expected, dis.readBoolean());
            }

            // Followed by the 16 queued ACK_CLIPBOARD messages
            for (int i = 0; i < 16; ++i) {
                Assert.assertEquals(DeviceMessage.TYPE_ACK_CLIPBOARD, dis.readUnsignedByte());
                Assert.assertEquals(100L + i, dis.readLong());
            }
        } finally {
            sender.stop();
            pos.close();
            pis.close();
            sender.join();
        }
    }

    @Test
    public void testVibrateQueueBoundingPreservesEdgeParity() throws IOException, InterruptedException {
        PipedOutputStream pos = new PipedOutputStream();
        PipedInputStream pis = new PipedInputStream(pos, 65536);
        ControlChannel channel = new ControlChannel(new ByteArrayInputStream(new byte[0]), pos, ControlPolicy.allowAll(false));
        DeviceMessageSender sender = new DeviceMessageSender(channel);

        // Overflow vibrate queue (>8 alternating edges) before starting sender
        for (int i = 0; i < 12; ++i) {
            sender.send(DeviceMessage.createVibrate((i % 2) == 0));
        }
        // Ends on i=11 -> false
        sender.start();

        try {
            DataInputStream dis = new DataInputStream(pis);
            // Capacity is 8: after 12 alternating entries (starting true, ending false),
            // oldest pairs are dropped so parity starts with true and ends with false (6 or 8 items).
            boolean firstType = true;
            boolean lastState = false;
            int count = 0;
            // Read until we drain 8 or fewer messages by sending a sentinel ack afterwards
            sender.send(DeviceMessage.createAckClipboard(999L));
            while (true) {
                int type = dis.readUnsignedByte();
                if (type == DeviceMessage.TYPE_ACK_CLIPBOARD) {
                    Assert.assertEquals(999L, dis.readLong());
                    break;
                }
                Assert.assertEquals(DeviceMessage.TYPE_VIBRATE, type);
                boolean state = dis.readBoolean();
                if (count == 0) {
                    Assert.assertTrue("First retained vibrate edge must be ON", state);
                    firstType = state;
                } else {
                    Assert.assertNotEquals("Adjacent vibrate edges must alternate", lastState, state);
                }
                lastState = state;
                count++;
            }
            Assert.assertTrue(firstType);
            Assert.assertFalse("Final vibrate edge must be OFF", lastState);
            Assert.assertTrue(count >= 2 && count <= 8);
        } finally {
            sender.stop();
            pos.close();
            pis.close();
            sender.join();
        }
    }
}
