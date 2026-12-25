package dev.worldvault.core;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/**
 * A format 2 revision: what a world contains, without the file contents. Contents are stored separately by hash.
 * Entries are unique, sorted by path, and follow their parent directory.
 */
public record WorldManifest(Revision revision, List<Entry> entries) {
    static final int MAGIC = 0x57564132;
    private static final int DIRECTORY = 1;
    private static final int FILE = 2;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    /** A directory has no size or hash. */
    public record Entry(String path, boolean directory, long size, String sha256) {
        public Entry {
            VaultStore.path(path);
            boolean valid = directory ? size == 0 && sha256 == null
                    : size >= 0 && sha256 != null && SHA256.matcher(sha256).matches();
            if (!valid || path.equals("session.lock")) throw new IllegalArgumentException("Invalid manifest entry");
        }

        static Entry ofDirectory(String path) { return new Entry(path, true, 0, null); }
        static Entry ofFile(String path, long size, byte[] sha256) {
            return new Entry(path, false, size, HexFormat.of().formatHex(sha256));
        }

        private byte[] digest() { return directory ? new byte[0] : HexFormat.of().parseHex(sha256); }
    }

    public WorldManifest {
        Objects.requireNonNull(revision);
        entries = List.copyOf(entries);
        Set<String> directories = new HashSet<>();
        boolean level = false;
        String previous = "";
        for (Entry entry : entries) {
            String path = entry.path();
            if (path.compareTo(previous) <= 0) throw new IllegalArgumentException("Manifest entries are duplicated or unsorted");
            int slash = path.lastIndexOf('/');
            if (slash > 0 && !directories.contains(path.substring(0, slash))) {
                throw new IllegalArgumentException("Manifest entry has no parent directory");
            }
            if (entry.directory()) directories.add(path);
            else if (path.equals("level.dat")) level = true;
            previous = path;
        }
        if (!level) throw new IllegalArgumentException("Manifest has no level.dat");
    }

    /** Reads a whole manifest and closes the source. */
    public static WorldManifest read(InputStream source) throws IOException {
        return read(source, WorldArchive.MAX_BYTES, WorldArchive.MAX_ENTRIES);
    }

    static WorldManifest read(InputStream source, long maxBytes, int maxEntries) throws IOException {
        return readIfManifest(source, maxBytes, maxEntries).orElseThrow(() -> new IOException(WorldArchive.UNSUPPORTED));
    }

    /** Reads a stored revision of either format. Empty for format 1, which holds its own file contents. */
    static Optional<WorldManifest> readIfManifest(InputStream source) throws IOException {
        return readIfManifest(source, WorldArchive.MAX_BYTES, WorldArchive.MAX_ENTRIES);
    }

    private static Optional<WorldManifest> readIfManifest(InputStream source, long maxBytes, int maxEntries) throws IOException {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(source))) {
            int magic = in.readInt();
            if (magic == WorldArchive.MAGIC) return Optional.empty();
            if (magic != MAGIC) throw new IOException(WorldArchive.UNSUPPORTED);
            Revision revision = WorldArchive.readRevision(in);
            List<Entry> entries = new ArrayList<>();
            long total = 0;
            int type;
            while ((type = in.readUnsignedByte()) != 0) {
                if (type != DIRECTORY && type != FILE) throw new IOException("Unsupported manifest entry");
                if (entries.size() == maxEntries) throw new IOException("Too many manifest entries");
                String path = in.readUTF();
                if (type == DIRECTORY) { entries.add(Entry.ofDirectory(path)); continue; }
                long size = in.readLong();
                if (size > maxBytes - total) throw new IOException("Manifest exceeds world size limit");
                byte[] digest = in.readNBytes(32);
                if (digest.length != 32) throw new EOFException("Truncated manifest");
                entries.add(Entry.ofFile(path, size, digest));
                total += size;
            }
            if (in.read() != -1) throw new IOException("Unexpected data after manifest");
            return Optional.of(new WorldManifest(revision, entries));
        } catch (IllegalArgumentException e) { throw new IOException("Invalid world manifest", e); }
    }

    /** Writes the manifest and closes the destination. */
    public void write(OutputStream destination) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(destination))) {
            out.writeInt(MAGIC);
            WorldArchive.writeRevision(out, revision);
            for (Entry entry : entries) {
                out.writeByte(entry.directory() ? DIRECTORY : FILE);
                out.writeUTF(entry.path());
                if (entry.directory()) continue;
                out.writeLong(entry.size());
                out.write(entry.digest());
            }
            out.writeByte(0);
        }
    }

    /** Distinct file contents by hash, with their sizes. Empty files need no stored content. */
    public Map<String, Long> contents() {
        Map<String, Long> contents = new LinkedHashMap<>();
        for (Entry entry : entries) if (!entry.directory() && entry.size() > 0) contents.put(entry.sha256(), entry.size());
        return contents;
    }

    public String fingerprint() throws IOException { return fingerprint(entries); }

    /** Matches the fingerprint format 1 gives the same world, so values saved by older versions stay valid. */
    static String fingerprint(List<Entry> entries) throws IOException {
        MessageDigest hash = WorldArchive.sha256();
        for (Entry entry : entries) {
            hash.update(WorldArchive.entry(entry.path(), entry.directory() ? DIRECTORY : FILE, entry.size(), entry.digest()));
        }
        return HexFormat.of().formatHex(hash.digest());
    }
}
