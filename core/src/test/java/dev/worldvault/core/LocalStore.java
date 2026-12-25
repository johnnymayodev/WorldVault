package dev.worldvault.core;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;

final class LocalStore implements VaultStore {
    private final Path root;
    boolean failList;
    boolean failUpload;
    boolean failDelete;
    boolean loseLease;
    boolean uncertainRename;
    boolean failRead;
    int failRenames;
    final List<String> reads = new ArrayList<>();

    LocalStore(Path root) throws IOException { this.root = root; Files.createDirectories(root); }
    private Path resolve(String path) { return root.resolve(VaultStore.path(path)); }
    @Override public List<String> list(String directory) throws IOException {
        if (failList) throw new IOException("Fixture access denied");
        try (var paths = Files.list(resolve(directory))) { return paths.map(p -> p.getFileName().toString()).toList(); }
    }
    @Override public Map<String, Long> sizes(String directory) throws IOException {
        Map<String, Long> sizes = new HashMap<>();
        for (String name : list(directory)) sizes.put(name, Files.size(resolve(directory).resolve(name)));
        return sizes;
    }
    @Override public void mkdirs(String directory) throws IOException { Files.createDirectories(resolve(directory)); }
    @Override public InputStream read(String path) throws IOException {
        reads.add(path);
        if (failRead && path.endsWith(".wva")) throw new IOException("NAS read failed");
        return Files.newInputStream(resolve(path));
    }
    @Override public Upload upload(String path) throws IOException {
        FileChannel channel = FileChannel.open(resolve(path), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return new Upload() {
            public OutputStream stream() {
                if (!failUpload) return Channels.newOutputStream(channel);
                return new OutputStream() { public void write(int b) throws IOException { throw new IOException("Interrupted upload"); } };
            }
            public void flush() throws IOException { channel.force(true); }
            public long size() throws IOException { return channel.size(); }
            public void close() throws IOException { channel.close(); }
        };
    }
    @Override public void rename(String source, String target) throws IOException {
        if (failRenames > 0) { failRenames--; throw new IOException("Rename failed"); }
        Files.move(resolve(source), resolve(target));
        if (uncertainRename) throw new IOException("Connection lost after rename");
    }
    @Override public void delete(String path) throws IOException {
        if (failDelete) throw new IOException("NAS deletion failed");
        Files.delete(resolve(path));
    }
    @Override public void deleteDirectory(String directory) throws IOException { Files.delete(resolve(directory)); }
    @Override public Lease acquire(String path) throws IOException {
        FileChannel channel = FileChannel.open(resolve(path), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try { lock = channel.tryLock(); }
        catch (OverlappingFileLockException e) { channel.close(); throw new BusyException(e); }
        if (lock == null) { channel.close(); throw new BusyException(null); }
        return new Lease() {
            boolean lost;
            public void check() throws IOException {
                lost |= loseLease;
                if (lost || !lock.isValid()) throw new IOException("Lock lost");
            }
            public void close() throws IOException { channel.close(); }
        };
    }
    @Override public void close() { }
}
