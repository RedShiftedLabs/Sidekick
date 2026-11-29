package com.genymobile.scrcpy.control;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public final class ControlChannel {

    private final ControlMessageReader reader;
    private final DeviceMessageWriter writer;
    private final ControlPolicy policy;

    public ControlChannel(InputStream in, OutputStream out, ControlPolicy policy) {
        reader = new ControlMessageReader(in, policy);
        writer = new DeviceMessageWriter(out);
        this.policy = policy;
    }

    public ControlPolicy getPolicy() {
        return policy;
    }

    public ControlMessage recv() throws IOException {
        return reader.read();
    }

    public void send(DeviceMessage msg) throws IOException {
        writer.write(msg);
    }
}
