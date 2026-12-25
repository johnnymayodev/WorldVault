package dev.worldvault.smoke;

import dev.worldvault.core.VaultStore;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

final class FixtureStore implements VaultStore {
    private final Path root;
    volatile boolean failArchiveUpload;
    volatile String failedUpload;
    /** Bytes uploaded so far: everything, and only the contents of world files. */
    final AtomicLong sent = new AtomicLong();
    final AtomicLong sentContents = new AtomicLong();
    FixtureStore(Path root) throws IOException { this.root = root; Files.createDirectories(root); }
    private Path resolve(String name) { return root.resolve(VaultStore.path(name)); }
    public List<String> list(String directory) throws IOException {
        try (var paths = Files.list(resolve(directory))) { return paths.map(p -> p.getFileName().toString()).toList(); }
    }
    public Map<String, Long> sizes(String directory) throws IOException {
        Map<String, Long> sizes = new HashMap<>();
        for (String name : list(directory)) sizes.put(name, Files.size(resolve(directory).resolve(name)));
        return sizes;
    }
    public void mkdirs(String directory) throws IOException { Files.createDirectories(resolve(directory)); }
    public InputStream read(String path) throws IOException { return Files.newInputStream(resolve(path)); }
    public Upload upload(String path) throws IOException {
        if (failArchiveUpload && path.contains("/upload-")) {
            failedUpload = path;
            throw new IOException("Injected fixture archive upload failure");
        }
        FileChannel channel = FileChannel.open(resolve(path), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return new Upload() {
            public OutputStream stream() {
                return new FilterOutputStream(Channels.newOutputStream(channel)) {
                    @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
                    @Override public void write(byte[] b, int offset, int length) throws IOException {
                        out.write(b, offset, length);
                        sent.addAndGet(length);
                        if (path.contains("/objects/")) sentContents.addAndGet(length);
                    }
                };
            }
            public void flush() throws IOException { channel.force(true); }
            public long size() throws IOException { return channel.size(); }
            public void close() throws IOException { channel.close(); }
        };
    }
    public void rename(String source, String target) throws IOException { Files.move(resolve(source), resolve(target)); }
    public void delete(String path) throws IOException { Files.delete(resolve(path)); }
    public void deleteDirectory(String directory) throws IOException { Files.delete(resolve(directory)); }
    public Lease acquire(String path) throws IOException {
        FileChannel channel = FileChannel.open(resolve(path), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock();
        if (lock == null) { channel.close(); throw new IOException("Busy fixture world"); }
        return new Lease() {
            public void check() throws IOException { if (!lock.isValid()) throw new IOException("Fixture lock lost"); }
            public void close() throws IOException { channel.close(); }
        };
    }
    public void close() { }
}
