package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;

public final class WorldArchive {
    private static final int MAGIC = 0x57564131;
    private final long maxBytes;
    private final TransferProgress progress;
    private final int maxEntries;

    public WorldArchive() { this(TransferProgress.NONE); }
    public WorldArchive(TransferProgress progress) { this(1L << 40, 1_000_000, progress); }

    public WorldArchive(long maxBytes, int maxEntries) { this(maxBytes, maxEntries, TransferProgress.NONE); }

    private WorldArchive(long maxBytes, int maxEntries, TransferProgress progress) {
        this.progress = Objects.requireNonNull(progress);
        if (maxBytes < 1 || maxEntries < 1) throw new IllegalArgumentException("Invalid archive limits");
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    public String capture(Path world, Revision revision, OutputStream destination) throws IOException {
        if (Files.isSymbolicLink(world) || !Files.isRegularFile(world.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("World must contain a regular level.dat");
        }
        Map<String, byte[]> entries = new TreeMap<>();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(destination));
             var paths = Files.walk(world)) {
            out.writeInt(MAGIC);
            writeRevision(out, revision);
            long total = 0;
            int count = 0;
            for (Path file : paths.filter(p -> !p.equals(world)).sorted().toList()) {
                String name = world.relativize(file).toString().replace(File.separatorChar, '/');
                if (name.equals("session.lock")) continue;
                if (++count > maxEntries) throw new IOException("Too many archive entries");
                VaultStore.path(name);
                if (Files.isSymbolicLink(file)) throw new IOException("World contains a symbolic link");
                boolean directory = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS);
                if (!directory && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("World contains a non-regular file");
                }
                out.writeByte(directory ? 1 : 2);
                out.writeUTF(name);
                if (directory) { entries.put(name, entry(name, 1, 0, new byte[0])); continue; }
                long size = Files.size(file);
                if (size > maxBytes - total) throw new IOException("World exceeds archive size limit");
                total += size;
                progress.update("capture", total);
                out.writeLong(size);
                MessageDigest hash = sha256();
                try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    copy(input, out, size, hash);
                    if (input.read() != -1) throw new IOException("World changed during capture");
                }
                byte[] digest = hash.digest();
                out.write(digest);
                entries.put(name, entry(name, 2, size, digest));
            }
            out.writeByte(0);
        } catch (UncheckedIOException e) { throw e.getCause(); }
        return fingerprint(entries);
    }

    public Revision inspect(InputStream source) throws IOException {
        try (DataInputStream in = open(source)) { return readRevision(in); }
    }

    public record Extracted(Revision revision, String fingerprint) { }

    public Extracted extract(InputStream source, Path destination) throws IOException {
        Files.createDirectory(destination);
        boolean complete = false;
        try (DataInputStream in = open(source)) {
            Revision revision = readRevision(in);
            Map<String, byte[]> entries = new TreeMap<>();
            Set<String> names = new HashSet<>();
            long total = 0;
            int type;
            while ((type = in.readUnsignedByte()) != 0) {
                if (type != 1 && type != 2) throw new IOException("Unsupported archive entry");
                String name = in.readUTF();
                try { VaultStore.path(name); }
                catch (IllegalArgumentException e) { throw new IOException("Unsafe archive path", e); }
                if (name.equals("session.lock") || !names.add(name) || names.size() > maxEntries) {
                    throw new IOException("Invalid or excessive archive entries");
                }
                Path target = destination.resolve(name).normalize();
                if (!target.startsWith(destination.normalize())) throw new IOException("Unsafe archive path");
                if (type == 1) {
                    entries.put(name, entry(name, 1, 0, new byte[0]));
                    Files.createDirectories(target);
                    continue;
                }
                long size = in.readLong();
                if (size < 0 || size > maxBytes - total) throw new IOException("Archive exceeds size limit");
                total += size;
                progress.update("extract", total);
                Files.createDirectories(target.getParent());
                MessageDigest hash = sha256();
                try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    copy(in, out, size, hash);
                }
                byte[] expected = in.readNBytes(32);
                if (expected.length != 32 || !MessageDigest.isEqual(hash.digest(), expected)) {
                    throw new IOException("Archive checksum mismatch");
                }
                entries.put(name, entry(name, 2, size, expected));
            }
            if (in.read() != -1 || !Files.isRegularFile(destination.resolve("level.dat"))) {
                throw new IOException("Invalid world archive");
            }
            complete = true;
            return new Extracted(revision, fingerprint(entries));
        } finally {
            if (!complete) deleteTree(destination);
        }
    }

    public String fingerprint(Path world) throws IOException {
        if (Files.isSymbolicLink(world) || !Files.isRegularFile(world.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("World must contain a regular level.dat");
        }
        Map<String, byte[]> entries = new TreeMap<>();
        long total = 0;
        try (var paths = Files.walk(world)) {
            for (Path file : paths.filter(p -> !p.equals(world)).toList()) {
                String name = world.relativize(file).toString().replace(File.separatorChar, '/');
                if (name.equals("session.lock")) continue;
                VaultStore.path(name);
                if (Files.isSymbolicLink(file)) throw new IOException("World contains a symbolic link");
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                    entries.put(name, entry(name, 1, 0, new byte[0]));
                } else {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("World contains a non-regular file");
                    long size = Files.size(file);
                    if (size > maxBytes - total) throw new IOException("World exceeds archive size limit");
                    total += size;
                    progress.update("hash", total);
                    MessageDigest hash = sha256();
                    try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        copy(in, OutputStream.nullOutputStream(), size, hash);
                        if (in.read() != -1) throw new IOException("World changed during fingerprint");
                    }
                    entries.put(name, entry(name, 2, size, hash.digest()));
                }
                if (entries.size() > maxEntries) throw new IOException("Too many archive entries");
            }
        } catch (UncheckedIOException e) { throw e.getCause(); }
        return fingerprint(entries);
    }

    private static byte[] entry(String name, int type, long size, byte[] digest) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(name);
            out.writeByte(type);
            out.writeLong(size);
            out.write(digest);
        }
        return bytes.toByteArray();
    }

    private static String fingerprint(Map<String, byte[]> entries) {
        MessageDigest hash = sha256();
        entries.values().forEach(hash::update);
        return HexFormat.of().formatHex(hash.digest());
    }

    private static DataInputStream open(InputStream source) throws IOException {
        DataInputStream in = new DataInputStream(new GZIPInputStream(source));
        try {
            if (in.readInt() != MAGIC) throw new IOException("Unsupported WorldVault archive format");
            return in;
        } catch (IOException e) { in.close(); throw e; }
    }

    private static void writeRevision(DataOutputStream out, Revision revision) throws IOException {
        out.writeUTF(revision.worldId().toString());
        out.writeLong(revision.number());
        out.writeUTF(revision.name());
        out.writeUTF(revision.minecraftVersion());
        out.writeInt(revision.dataVersion());
        out.writeUTF(revision.owner().toString());
    }

    private static Revision readRevision(DataInputStream in) throws IOException {
        try {
            return new Revision(UUID.fromString(in.readUTF()), in.readLong(), in.readUTF(), in.readUTF(),
                    in.readInt(), UUID.fromString(in.readUTF()));
        } catch (IllegalArgumentException e) { throw new IOException("Invalid archive metadata", e); }
    }

    private static void copy(InputStream in, OutputStream out, long size, MessageDigest hash) throws IOException {
        byte[] buffer = new byte[65536];
        long remaining = size;
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new EOFException("Truncated archive or changed world");
            out.write(buffer, 0, read);
            hash.update(buffer, 0, read);
            remaining -= read;
        }
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
