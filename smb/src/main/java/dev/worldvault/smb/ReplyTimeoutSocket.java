package dev.worldvault.smb;

import java.io.*;
import java.net.*;

/**
 * Applies its read timeout only while the server owes an answer. A plain timeout also ends a quiet connection, and the lock
 * it holds, when a backup spends longer than that reading local files.
 */
final class ReplyTimeoutSocket extends Socket {
    private volatile long limitNanos;
    /** When the first request since the last answer was sent, or null if nothing is unanswered. */
    private volatile Long waitingSince;

    @Override public void setSoTimeout(int milliseconds) throws SocketException {
        limitNanos = milliseconds * 1_000_000L;
        // Wakes up more often than the limit, because a request can be sent at any time during a read.
        super.setSoTimeout(milliseconds == 0 ? 0 : Math.max(1, milliseconds / 10));
    }

    @Override public OutputStream getOutputStream() throws IOException {
        return new FilterOutputStream(super.getOutputStream()) {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (waitingSince == null) waitingSince = System.nanoTime();
                out.write(b, off, len);
            }
        };
    }

    @Override public InputStream getInputStream() throws IOException {
        return new FilterInputStream(super.getInputStream()) {
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                while (true) {
                    try {
                        int count = in.read(b, off, len);
                        waitingSince = null;
                        return count;
                    } catch (SocketTimeoutException e) {
                        Long since = waitingSince;
                        if (since == null || System.nanoTime() - since < limitNanos) continue;
                        // Closing also releases a write that is stuck because the server stopped reading.
                        ReplyTimeoutSocket.this.close();
                        throw e;
                    }
                }
            }
        };
    }
}
