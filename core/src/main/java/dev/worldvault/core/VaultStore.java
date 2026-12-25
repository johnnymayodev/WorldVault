package dev.worldvault.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

public interface VaultStore extends AutoCloseable {
    List<String> list(String directory) throws IOException;
    /** Every name in the directory with its size in bytes. The size of a subdirectory means nothing. */
    Map<String, Long> sizes(String directory) throws IOException;
    void mkdirs(String directory) throws IOException;
    InputStream read(String path) throws IOException;
    Upload upload(String path) throws IOException;
    void rename(String source, String target) throws IOException;
    void delete(String path) throws IOException;
    void deleteDirectory(String directory) throws IOException;
    Lease acquire(String path) throws IOException;
    @Override void close() throws IOException;

    interface Upload extends AutoCloseable {
        OutputStream stream();
        void flush() throws IOException;
        long size() throws IOException;
        @Override void close() throws IOException;
    }

    interface Lease extends AutoCloseable {
        void check() throws IOException;
        @Override void close() throws IOException;
    }

    /** Another client holds the exclusive handle; the NAS itself is reachable. */
    final class BusyException extends IOException {
        public BusyException(Throwable cause) {
            super("Another device is transferring this cloud world. Wait for it to finish, then try again.", cause);
        }
    }

    static String path(String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.contains("\\")
                || path.contains(":") || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid vault path");
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("Invalid vault path");
            }
        }
        return path;
    }
}
