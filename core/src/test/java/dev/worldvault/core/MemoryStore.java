package dev.worldvault.core;

import java.io.*;
import java.util.*;

/** An in-memory NAS that can fail any single request. Like SMB, it needs folders to exist and never renames over a file. */
final class MemoryStore implements VaultStore {
    enum Fault {
        /** The request does nothing and fails. */ REFUSED,
        /** The request works but its reply is lost. */ REPLY_LOST,
        /** This and every later request fails. */ OFFLINE,
        /** Only the exclusive handle is gone, so another device may be writing. */ LEASE_LOST
    }

    final Map<String, byte[]> files = new TreeMap<>();
    final Set<String> folders = new TreeSet<>(Set.of("WorldVault"));
    long sent;
    int requests;
    boolean corruptUploads;
    /** Paths that are listed but fail when opened, like files on a bad part of a disk. */
    final Set<String> unreadable = new HashSet<>();
    /** How many of the next opened files are read wrong although they are stored correctly. */
    int misreads;
    /** A rename that did not directly follow a passed lease check. */
    boolean renamedUnchecked;
    /** The injected fault hit a rename that worked. */
    boolean renameReplyLost;
    private Fault fault;
    private int failAt;
    private boolean leaseFailed;
    private boolean checked;
    private boolean leased;

    void fail(Fault fault, int request) { this.fault = fault; failAt = request; requests = 0; }
    void recover() { fault = null; leased = false; leaseFailed = false; renamedUnchecked = false; renameReplyLost = false; }

    private interface Request<T> { T run() throws IOException; }

    private <T> T request(Request<T> request) throws IOException {
        int number = ++requests;
        if (fault == Fault.REFUSED && number == failAt || fault == Fault.OFFLINE && number >= failAt) throw new IOException("Request failed");
        T result = request.run();
        if (fault == Fault.REPLY_LOST && number == failAt) throw new IOException("Reply lost");
        return result;
    }

    private static String parent(String path) { return path.substring(0, path.lastIndexOf('/')); }
    private void requireFolder(String path) throws IOException { if (!folders.contains(path)) throw new IOException("No folder " + path); }
    private byte[] file(String path) throws IOException {
        byte[] data = files.get(VaultStore.path(path));
        if (data == null) throw new FileNotFoundException(path);
        return data;
    }

    private Map<String, Long> children(String directory) throws IOException {
        requireFolder(directory);
        Map<String, Long> children = new TreeMap<>();
        files.forEach((path, data) -> { if (parent(path).equals(directory)) children.put(path.substring(directory.length() + 1), (long) data.length); });
        for (String path : folders) if (path.contains("/") && parent(path).equals(directory)) children.put(path.substring(directory.length() + 1), 0L);
        return children;
    }

    @Override public List<String> list(String directory) throws IOException { checked = false; return request(() -> List.copyOf(children(directory).keySet())); }
    @Override public Map<String, Long> sizes(String directory) throws IOException { return request(() -> children(directory)); }
    @Override public void mkdirs(String directory) throws IOException {
        request(() -> {
            for (int i = directory.indexOf('/'); i > 0; i = directory.indexOf('/', i + 1)) folders.add(directory.substring(0, i));
            return folders.add(directory);
        });
    }

    @Override public InputStream read(String path) throws IOException {
        checked = false;
        if (unreadable.contains(path)) return request(() -> { throw new IOException("Disk error"); });
        byte[] misread = misreads-- > 0 ? file(path).clone() : null;
        if (misread != null) misread[0] ^= 1;
        return request(() -> new FilterInputStream(new ByteArrayInputStream(misread == null ? file(path) : misread)) {
            @Override public int read() throws IOException { return request(super::read); }
            @Override public int read(byte[] b, int offset, int length) throws IOException { return request(() -> super.read(b, offset, length)); }
        });
    }

    @Override public Upload upload(String path) throws IOException {
        checked = false;
        return request(() -> {
            requireFolder(parent(VaultStore.path(path)));
            if (files.putIfAbsent(path, new byte[0]) != null) throw new IOException("File already exists");
            var written = new ByteArrayOutputStream();
            return new Upload() {
                public OutputStream stream() {
                    return new OutputStream() {
                        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
                        @Override public void write(byte[] b, int offset, int length) throws IOException {
                            request(() -> {
                                written.write(b, offset, length);
                                byte[] data = written.toByteArray();
                                if (corruptUploads) data[data.length - 1] ^= 1;
                                sent += length;
                                return files.put(path, data);
                            });
                        }
                    };
                }
                public void flush() throws IOException { request(() -> null); }
                public long size() throws IOException { return request(() -> (long) file(path).length); }
                public void close() throws IOException { request(() -> null); }
            };
        });
    }

    @Override public void rename(String source, String target) throws IOException {
        request(() -> {
            byte[] data = file(source);
            if (files.containsKey(VaultStore.path(target))) throw new IOException("File already exists");
            renamedUnchecked |= !checked;
            renameReplyLost |= fault == Fault.REPLY_LOST && requests == failAt;
            files.remove(source);
            if (unreadable.remove(source)) unreadable.add(target);
            return files.put(target, data);
        });
    }

    @Override public void delete(String path) throws IOException { request(() -> { file(path); return files.remove(path); }); }
    @Override public void deleteDirectory(String directory) throws IOException {
        request(() -> {
            if (!children(directory).isEmpty()) throw new IOException("Folder is not empty");
            return folders.remove(directory);
        });
    }

    @Override public Lease acquire(String path) throws IOException {
        return request(() -> {
            requireFolder(parent(path));
            if (leased) throw new BusyException(null);
            files.putIfAbsent(path, new byte[0]);
            leased = true;
            return new Lease() {
                public void check() throws IOException {
                    request(() -> null);
                    if (fault == Fault.LEASE_LOST && requests >= failAt) leaseFailed = true;
                    checked = !leaseFailed;
                    if (leaseFailed) throw new IOException("Lock lost");
                }
                public void close() { leased = false; }
            };
        });
    }

    @Override public void close() { }
}
