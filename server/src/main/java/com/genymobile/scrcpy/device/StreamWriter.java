package com.genymobile.scrcpy.device;

import com.genymobile.scrcpy.util.IO;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * Abstraction over writing media packets to either a raw {@link FileDescriptor} (legacy adb
 * LocalSocket) or an {@link OutputStream} (buffered TLS socket).
 */
public interface StreamWriter {

    void write(ByteBuffer buffer) throws IOException;

    void write(byte[] data, int offset, int length) throws IOException;

    void flush() throws IOException;

    static StreamWriter fromFd(FileDescriptor fd) {
        return new FdStreamWriter(fd);
    }

    static StreamWriter fromStream(OutputStream out) {
        return new OutputStreamWriter(out);
    }

    final class FdStreamWriter implements StreamWriter {
        private final FileDescriptor fd;

        FdStreamWriter(FileDescriptor fd) {
            this.fd = fd;
        }

        @Override
        public void write(ByteBuffer buffer) throws IOException {
            IO.writeFully(fd, buffer);
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            IO.writeFully(fd, data, offset, length);
        }

        @Override
        public void flush() {
            // Unbuffered direct fd writes need no flush
        }
    }

    final class OutputStreamWriter implements StreamWriter {
        private final OutputStream out;
        private byte[] scratch = new byte[16 * 1024];

        OutputStreamWriter(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(ByteBuffer buffer) throws IOException {
            int remaining = buffer.remaining();
            if (remaining == 0) {
                return;
            }
            if (buffer.hasArray()) {
                out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), remaining);
                buffer.position(buffer.limit());
                return;
            }
            while (remaining > 0) {
                int chunk = Math.min(remaining, scratch.length);
                buffer.get(scratch, 0, chunk);
                out.write(scratch, 0, chunk);
                remaining -= chunk;
            }
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            if (length > 0) {
                out.write(data, offset, length);
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }
    }
}
