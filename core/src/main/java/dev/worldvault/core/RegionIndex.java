package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers the hashes of region files, so a pause reads only those the game wrote to. A hash is reused only while the
 * file's size, modified time and write count are all unchanged: a modified time can lag behind a file that is still open,
 * and a mod may write regions without being counted. Every other file is always hashed.
 *
 * <p>Between sessions the hashes are kept in one file per world. It exists only while the world is closed, so a session
 * that ends without a full hash, such as a crash, leaves nothing for the next one to trust.
 */
public final class RegionIndex {
    private static final System.Logger LOGGER = System.getLogger("WorldVault.RegionIndex");
    private static final int MAGIC = 0x57564931;
    private static final int HASH_BYTES = 32;

    /** Always taken before the file is read, so a change during the read can never look like the hashed content. */
    private record Stamp(long size, Instant modified, long writes) { }
    private record Known(Stamp stamp, String sha256) { }

    private final Path folder;
    private final Map<Path, Long> writes = new ConcurrentHashMap<>();
    private final Map<Path, Known> known = new ConcurrentHashMap<>();

    public RegionIndex(Path folder) { this.folder = folder; }

    /** Counts a write to a region file. Called from the game's storage threads. */
    public void wrote(Path file) { writes.merge(normal(file), 1L, Long::sum); }

    /** Call before a world opens. */
    public void begin(Path world) {
        Path root = normal(world);
        forget(root);
        Path saved = file(root);
        try {
            byte[] content = Files.readAllBytes(saved);
            Files.delete(saved);
            known.putAll(read(root, content));
        } catch (NoSuchFileException e) {
            // The last session did not end with a full hash.
        } catch (IOException | RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault will read all of " + root.getFileName() + " again", e);
        }
    }

    /** Reads only what may have changed. The world must be saved and paused. */
    public List<WorldManifest.Entry> scanPaused(WorldArchive archive, Path world) throws IOException {
        return archive.scan(normal(world), (file, name, attributes) -> hash(file, name, attributes, true));
    }

    /** Reads every file and saves the hashes for the next session. The world must be closed and locked. */
    public List<WorldManifest.Entry> scanClosed(WorldArchive archive, Path world) throws IOException {
        Path root = normal(world);
        List<WorldManifest.Entry> entries = archive.scan(root, (file, name, attributes) -> hash(file, name, attributes, false));
        save(root, entries);
        return entries;
    }

    /** Saves the hashes of a closed world that was just downloaded and checked. */
    public void downloaded(Path world, List<WorldManifest.Entry> entries) {
        Path root = normal(world);
        try {
            for (var entry : entries) {
                if (!region(entry.path())) continue;
                Path file = root.resolve(entry.path());
                known.put(file, new Known(stamp(file, Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)), entry.sha256()));
            }
            save(root, entries);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not index " + root.getFileName(), e);
        }
    }

    /** Makes the next scan read every file. */
    public void forget(Path world) {
        Path root = normal(world);
        known.keySet().removeIf(file -> file.startsWith(root));
    }

    private WorldManifest.Entry hash(Path file, String name, BasicFileAttributes attributes, boolean reuse) throws IOException {
        if (!region(name)) return WorldArchive.hash(file, name, attributes.size());
        Stamp stamp = stamp(file, attributes);
        Known previous = known.get(file);
        if (reuse && previous != null && previous.stamp().equals(stamp)) return new WorldManifest.Entry(name, false, stamp.size(), previous.sha256());
        WorldManifest.Entry entry = WorldArchive.hash(file, name, stamp.size());
        known.put(file, new Known(stamp, entry.sha256()));
        return entry;
    }

    private Stamp stamp(Path file, BasicFileAttributes attributes) {
        return new Stamp(attributes.size(), attributes.lastModifiedTime().toInstant(), writes.getOrDefault(file, 0L));
    }

    private static boolean region(String name) { return name.endsWith(".mca"); }
    private static Path normal(Path path) { return path.toAbsolutePath().normalize(); }
    private Path file(Path root) { return folder.resolve(root.getFileName().toString()); }

    /** Only saves time later, so a failure never fails the backup. The checksum makes a partly written file unreadable. */
    private void save(Path root, List<WorldManifest.Entry> entries) {
        try {
            List<WorldManifest.Entry> regions = entries.stream().filter(entry -> region(entry.path())).toList();
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(content)) {
                out.writeInt(MAGIC);
                out.writeInt(regions.size());
                for (var entry : regions) {
                    Stamp stamp = known.get(root.resolve(entry.path())).stamp();
                    out.writeUTF(entry.path());
                    out.writeLong(stamp.size());
                    out.writeLong(stamp.modified().getEpochSecond());
                    out.writeInt(stamp.modified().getNano());
                    out.write(HexFormat.of().parseHex(entry.sha256()));
                }
                out.write(WorldArchive.sha256().digest(content.toByteArray()));
            }
            Files.createDirectories(folder);
            Files.write(file(root), content.toByteArray());
        } catch (IOException | RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not save the index of " + root.getFileName(), e);
        }
    }

    private Map<Path, Known> read(Path root, byte[] content) throws IOException {
        int length = content.length - HASH_BYTES;
        if (length < 0) throw new EOFException("Truncated region index");
        MessageDigest hash = WorldArchive.sha256();
        hash.update(content, 0, length);
        if (!MessageDigest.isEqual(hash.digest(), Arrays.copyOfRange(content, length, content.length))) throw new IOException("Region index checksum mismatch");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(content, 0, length));
        if (in.readInt() != MAGIC) throw new IOException("Unsupported region index");
        Map<Path, Known> regions = new HashMap<>();
        for (int left = in.readInt(); left > 0; left--) {
            Path file = root.resolve(in.readUTF());
            // Nothing can be writing to the world yet, so the saved hash belongs to the current write count.
            Stamp stamp = new Stamp(in.readLong(), Instant.ofEpochSecond(in.readLong(), in.readInt()), writes.getOrDefault(file, 0L));
            byte[] sha256 = new byte[HASH_BYTES];
            in.readFully(sha256);
            regions.put(file, new Known(stamp, HexFormat.of().formatHex(sha256)));
        }
        return regions;
    }
}
