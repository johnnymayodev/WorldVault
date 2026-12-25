package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.ToLongFunction;
import java.util.zip.*;

public final class WorldArchive {
    static final int MAGIC = 0x57564131;
    static final String UNSUPPORTED = "Unsupported WorldVault archive format";
    static final long MAX_BYTES = 1L << 40;
    static final int MAX_ENTRIES = 1_000_000;
    private static final int FILE_THREADS = 4;
    private final long maxBytes;
    private final TransferProgress progress;
    private final int maxEntries;

    public WorldArchive() { this(TransferProgress.NONE); }
    public WorldArchive(TransferProgress progress) { this(MAX_BYTES, MAX_ENTRIES, progress); }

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

    /** Reads the revision header of either format. */
    public Revision inspect(InputStream source) throws IOException {
        try (DataInputStream in = open(source, MAGIC, WorldManifest.MAGIC)) { return readRevision(in); }
    }

    public record Extracted(Revision revision, String fingerprint, List<WorldManifest.Entry> entries) { }

    public Extracted extract(InputStream source, Path destination) throws IOException {
        Files.createDirectory(destination);
        boolean complete = false;
        try (DataInputStream in = open(source, MAGIC)) {
            Revision revision = readRevision(in);
            Map<String, WorldManifest.Entry> entries = new TreeMap<>();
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
                    entries.put(name, WorldManifest.Entry.ofDirectory(name));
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
                entries.put(name, WorldManifest.Entry.ofFile(name, size, expected));
            }
            if (in.read() != -1 || !Files.isRegularFile(destination.resolve("level.dat"))) {
                throw new IOException("Invalid world archive");
            }
            complete = true;
            List<WorldManifest.Entry> files = List.copyOf(entries.values());
            return new Extracted(revision, WorldManifest.fingerprint(files), files);
        } finally {
            if (!complete) deleteTree(destination);
        }
    }

    /** Where a local copy of a file might be. It may be missing or different, so its content is always checked. */
    @FunctionalInterface interface LocalCopy { Path find(WorldManifest.Entry file); }
    /** Opens the NAS copy of a file. */
    @FunctionalInterface interface StoredCopy { InputStream open(WorldManifest.Entry file) throws IOException; }

    /**
     * Builds a world in a new folder, taking each file from the first place that holds exactly the listed content.
     * Without {@code stored}, every file must be available locally. A failure removes only the new folder.
     */
    Extracted assemble(WorldManifest manifest, List<LocalCopy> local, StoredCopy stored, Path destination) throws IOException {
        Files.createDirectory(destination);
        boolean complete = false;
        try {
            List<Callable<Attempt>> attempts = new ArrayList<>();
            for (var entry : manifest.entries()) {
                Path target = destination.resolve(entry.path());
                if (entry.directory()) Files.createDirectories(target);
                else if (entry.size() > 0) attempts.add(() -> copyLocal(entry, local, target));
                else if (!write(InputStream.nullInputStream(), entry, target)) throw new IOException("Invalid world manifest");
            }
            List<Attempt> finished = inParallel("extract", attempts, attempt -> attempt.copied() ? attempt.file().size() : 0);
            long total = 0;
            for (Attempt attempt : finished) if (attempt.copied()) total += attempt.file().size();
            for (Attempt attempt : finished) {
                if (attempt.copied()) continue;
                if (stored == null) throw attempt.reason();
                WorldManifest.Entry file = attempt.file();
                total += file.size();
                progress.update("extract", total);
                try (InputStream in = stored.open(file)) {
                    if (!write(in, file, destination.resolve(file.path()))) throw new IOException("The NAS backup of " + file.path() + " is damaged");
                }
            }
            complete = true;
            return new Extracted(manifest.revision(), manifest.fingerprint(), manifest.entries());
        } finally {
            if (!complete) deleteTree(destination);
        }
    }

    /** No local place still has the content, so trying again cannot help. */
    static final class GoneException extends IOException {
        private GoneException(IOException reason) { super(reason.getMessage(), reason); }
    }

    /**
     * Makes a folder of files named by hash hold each given content, copying those it lacks from the first local place
     * that still has them.
     */
    void collect(WorldManifest manifest, Set<String> contents, List<LocalCopy> local, Path destination) throws IOException {
        Map<String, WorldManifest.Entry> files = new LinkedHashMap<>();
        for (var entry : manifest.entries()) if (contents.contains(entry.sha256())) files.putIfAbsent(entry.sha256(), entry);
        List<Callable<WorldManifest.Entry>> copies = new ArrayList<>();
        for (var file : files.values()) copies.add(() -> {
            Path target = destination.resolve(file.sha256());
            if (holds(target, file)) return file;
            Path partial = destination.resolve(file.sha256() + ".tmp");
            Files.deleteIfExists(partial);
            Attempt attempt = copyLocal(file, local, partial);
            if (!attempt.copied()) throw new GoneException(attempt.reason());
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            return file;
        });
        inParallel("capture", copies, WorldManifest.Entry::size);
    }

    private static boolean holds(Path path, WorldManifest.Entry file) {
        try {
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == file.size()
                    && hash(path, file.path(), file.size()).equals(file);
        } catch (IOException e) { return false; }
    }

    /** The reason is set only when a local copy was tried and could not be used. */
    private record Attempt(WorldManifest.Entry file, boolean copied, IOException reason) { }

    private static Attempt copyLocal(WorldManifest.Entry file, List<LocalCopy> local, Path target) {
        IOException reason = null;
        for (LocalCopy place : local) {
            Path source = place.find(file);
            try {
                if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) && Files.size(source) == file.size()) {
                    try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                        if (write(in, file, target)) return new Attempt(file, true, null);
                    }
                }
                reason = new IOException("World changed while it was being copied: " + file.path());
            } catch (IOException e) { reason = e; }
        }
        return new Attempt(file, false, reason);
    }

    /** Creates the file only if the source holds exactly the listed content. */
    static boolean write(InputStream source, WorldManifest.Entry file, Path target) throws IOException {
        boolean matches = false;
        OutputStream created = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW);
        try {
            MessageDigest hash = sha256();
            try (created) { copy(source, created, file.size(), hash); }
            matches = source.read() == -1 && HexFormat.of().formatHex(hash.digest()).equals(file.sha256());
        } catch (EOFException e) {
            return false;
        } finally {
            if (!matches) Files.delete(target);
        }
        return matches;
    }

    public String fingerprint(Path world) throws IOException {
        return WorldManifest.fingerprint(scan(world));
    }

    /** Lists a world's directories and hashed files, sorted by path. No file is still open when this returns or fails. */
    public List<WorldManifest.Entry> scan(Path world) throws IOException {
        return scan(world, (file, name, attributes) -> hash(file, name, attributes.size()));
    }

    /** Called from several threads at once, with attributes read before the file. */
    @FunctionalInterface interface Hasher { WorldManifest.Entry hash(Path file, String name, BasicFileAttributes attributes) throws IOException; }

    List<WorldManifest.Entry> scan(Path world, Hasher hasher) throws IOException {
        if (Files.isSymbolicLink(world) || !Files.isRegularFile(world.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("World must contain a regular level.dat");
        }
        List<WorldManifest.Entry> entries = new ArrayList<>();
        List<Callable<WorldManifest.Entry>> files = new ArrayList<>();
        long total = 0;
        try (var paths = Files.walk(world)) {
            for (Path file : paths.filter(p -> !p.equals(world)).toList()) {
                String name = world.relativize(file).toString().replace(File.separatorChar, '/');
                if (name.equals("session.lock")) continue;
                if (entries.size() + files.size() == maxEntries) throw new IOException("Too many archive entries");
                VaultStore.path(name);
                var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink()) throw new IOException("World contains a symbolic link");
                if (attributes.isDirectory()) { entries.add(WorldManifest.Entry.ofDirectory(name)); continue; }
                if (!attributes.isRegularFile()) throw new IOException("World contains a non-regular file");
                long size = attributes.size();
                if (size > maxBytes - total) throw new IOException("World exceeds archive size limit");
                total += size;
                files.add(() -> hasher.hash(file, name, attributes));
            }
        } catch (UncheckedIOException e) { throw e.getCause(); }
        entries.addAll(inParallel("hash", files, WorldManifest.Entry::size));
        entries.sort(Comparator.comparing(WorldManifest.Entry::path));
        return List.copyOf(entries);
    }

    /**
     * Only local file work leaves the calling thread; progress is still reported from it. No work is still running
     * when this returns or fails.
     */
    private <T> List<T> inParallel(String phase, List<Callable<T>> work, ToLongFunction<T> bytes) throws IOException {
        if (work.isEmpty()) return List.of();
        int threads = Math.min(work.size(), Math.min(FILE_THREADS, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread thread = new Thread(r, "WorldVault files"); thread.setDaemon(true); return thread;
        });
        try {
            List<T> results = new ArrayList<>();
            long total = 0;
            for (Future<T> pending : work.stream().map(pool::submit).toList()) {
                T result = pending.get();
                results.add(result);
                total += bytes.applyAsLong(result);
                progress.update(phase, total);
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading the world", e);
        } catch (ExecutionException e) {
            throw Waits.failure(e);
        } finally { Waits.stop(pool); }
    }

    static WorldManifest.Entry hash(Path file, String name, long size) throws IOException {
        MessageDigest hash = sha256();
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            copy(in, OutputStream.nullOutputStream(), size, hash);
            if (in.read() != -1) throw new IOException("World changed during fingerprint");
        }
        return WorldManifest.Entry.ofFile(name, size, hash.digest());
    }

    static byte[] entry(String name, int type, long size, byte[] digest) throws IOException {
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

    static DataInputStream open(InputStream source, int... formats) throws IOException {
        DataInputStream in = new DataInputStream(new GZIPInputStream(source));
        try {
            int magic = in.readInt();
            for (int format : formats) if (magic == format) return in;
            throw new IOException(UNSUPPORTED);
        } catch (IOException e) { in.close(); throw e; }
    }

    static void writeRevision(DataOutputStream out, Revision revision) throws IOException {
        out.writeUTF(revision.worldId().toString());
        out.writeLong(revision.number());
        out.writeUTF(revision.name());
        out.writeUTF(revision.minecraftVersion());
        out.writeInt(revision.dataVersion());
        out.writeUTF(revision.owner().toString());
    }

    static Revision readRevision(DataInputStream in) throws IOException {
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
