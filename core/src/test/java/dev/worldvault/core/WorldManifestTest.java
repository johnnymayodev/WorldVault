package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import dev.worldvault.core.WorldManifest.Entry;
import static org.junit.jupiter.api.Assertions.*;

class WorldManifestTest {
    static final byte[] HASH = new byte[32];
    @TempDir Path root;
    final WorldArchive archive = new WorldArchive();
    static final Revision REVISION = new Revision(UUID.randomUUID(), 7, "Test", "1.20.1", 3465, UUID.randomUUID());

    interface Body { void write(DataOutputStream out) throws IOException; }

    /** A manifest with a valid header and any body, for input the writer itself would never produce. */
    static byte[] raw(Body body) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(WorldManifest.MAGIC);
            WorldArchive.writeRevision(out, REVISION);
            body.write(out);
        }
        return bytes.toByteArray();
    }

    static void directory(DataOutputStream out, String path) throws IOException { out.writeByte(1); out.writeUTF(path); }

    static void file(DataOutputStream out, String path, long size) throws IOException {
        out.writeByte(2); out.writeUTF(path); out.writeLong(size); out.write(HASH);
    }

    static byte[] bytes(WorldManifest manifest) throws IOException {
        var out = new ByteArrayOutputStream();
        manifest.write(out);
        return out.toByteArray();
    }

    static WorldManifest read(byte[] bytes) throws IOException { return WorldManifest.read(new ByteArrayInputStream(bytes)); }

    WorldManifest scanned() throws IOException {
        Path world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "level");
        Files.writeString(world.resolve("session.lock"), "lock");
        Files.createDirectories(world.resolve("region"));
        Files.createFile(world.resolve("region/empty.mca"));
        Files.writeString(world.resolve("region/r.0.0.mca"), "chunks");
        Files.createDirectory(world.resolve("region-old"));
        return new WorldManifest(REVISION, archive.scan(world));
    }

    @Test void roundTripsAndMatchesTheFormatOneFingerprint() throws IOException {
        WorldManifest manifest = scanned();
        WorldManifest copy = read(bytes(manifest));
        assertEquals(manifest, copy);
        assertEquals(List.of("level.dat", "region", "region-old", "region/empty.mca", "region/r.0.0.mca"),
                copy.entries().stream().map(Entry::path).toList());
        assertEquals(archive.capture(root.resolve("world"), REVISION, OutputStream.nullOutputStream()), copy.fingerprint());
    }

    @Test void writesTheSameBytesEveryTime() throws IOException {
        WorldManifest manifest = scanned();
        assertArrayEquals(bytes(manifest), bytes(read(bytes(manifest))));
    }

    @Test void keepsNonAsciiPaths() throws IOException {
        var manifest = new WorldManifest(REVISION, List.of(Entry.ofFile("level.dat", 1, HASH), Entry.ofFile("\u6d77\ud83c\udf0a.txt", 0, HASH)));
        assertEquals(manifest, read(bytes(manifest)));
    }

    @Test void olderReaderRejectsItButTheHeaderIsReadable() throws IOException {
        byte[] bytes = bytes(scanned());
        assertEquals(REVISION, archive.inspect(new ByteArrayInputStream(bytes)));
        Path target = root.resolve("target");
        var error = assertThrows(IOException.class, () -> archive.extract(new ByteArrayInputStream(bytes), target));
        assertEquals("Unsupported WorldVault archive format", error.getMessage());
        assertFalse(Files.exists(target));
    }

    @Test void formatOneArchiveIsNotAManifest() throws IOException {
        scanned();
        var out = new ByteArrayOutputStream();
        archive.capture(root.resolve("world"), REVISION, out);
        var error = assertThrows(IOException.class, () -> read(out.toByteArray()));
        assertEquals("Unsupported WorldVault archive format", error.getMessage());
    }

    @Test void truncationIsRejectedAtEveryLength() throws IOException {
        byte[] bytes = bytes(scanned());
        for (int length = 0; length < bytes.length; length++) {
            byte[] cut = Arrays.copyOf(bytes, length);
            assertThrows(IOException.class, () -> read(cut), "length " + length);
        }
    }

    @Test void corruptionIsRejected() throws IOException {
        byte[] bytes = bytes(scanned());
        bytes[bytes.length - 8] ^= 1;
        assertThrows(IOException.class, () -> read(bytes));
    }

    @Test void trailingDataIsRejected() throws IOException {
        assertThrows(IOException.class, () -> read(raw(out -> { file(out, "level.dat", 1); out.writeByte(0); out.writeByte(0); })));
        var joined = new ByteArrayOutputStream();
        byte[] bytes = bytes(scanned());
        joined.write(bytes);
        joined.write(bytes);
        assertThrows(IOException.class, () -> read(joined.toByteArray()));
    }

    static Stream<Arguments> invalid() {
        return Stream.of(
                Arguments.of("duplicate", (Body) out -> { file(out, "level.dat", 1); file(out, "level.dat", 1); }),
                Arguments.of("unsorted", (Body) out -> { file(out, "level.dat", 1); file(out, "a", 1); }),
                Arguments.of("traversal", (Body) out -> { file(out, "../outside", 1); file(out, "level.dat", 1); }),
                Arguments.of("nested traversal", (Body) out -> { directory(out, "a"); file(out, "a/../b", 1); file(out, "level.dat", 1); }),
                Arguments.of("absolute", (Body) out -> { file(out, "/a", 1); file(out, "level.dat", 1); }),
                Arguments.of("backslash", (Body) out -> { file(out, "a\\b", 1); file(out, "level.dat", 1); }),
                Arguments.of("drive", (Body) out -> { file(out, "C:a", 1); file(out, "level.dat", 1); }),
                Arguments.of("root session.lock", (Body) out -> { file(out, "level.dat", 1); file(out, "session.lock", 1); }),
                Arguments.of("no parent", (Body) out -> { file(out, "level.dat", 1); file(out, "region/a", 1); }),
                Arguments.of("file as parent", (Body) out -> { file(out, "level.dat", 1); file(out, "level.dat/a", 1); }),
                Arguments.of("unknown type", (Body) out -> { file(out, "level.dat", 1); out.writeByte(3); out.writeUTF("link"); }),
                Arguments.of("negative size", (Body) out -> file(out, "level.dat", -1)),
                Arguments.of("too large", (Body) out -> file(out, "level.dat", WorldArchive.MAX_BYTES + 1)),
                Arguments.of("too large together", (Body) out -> { file(out, "a", WorldArchive.MAX_BYTES); file(out, "level.dat", 1); }),
                Arguments.of("size overflow", (Body) out -> { file(out, "a", 1); file(out, "level.dat", Long.MAX_VALUE); }),
                Arguments.of("no level.dat", (Body) out -> file(out, "a", 1)),
                Arguments.of("level.dat directory", (Body) out -> directory(out, "level.dat")),
                Arguments.of("empty", (Body) out -> { }));
    }

    @ParameterizedTest(name = "{0}") @MethodSource("invalid")
    void invalidEntriesAreRejected(String name, Body body) throws IOException {
        byte[] bytes = raw(out -> { body.write(out); out.writeByte(0); });
        assertThrows(IOException.class, () -> read(bytes));
    }

    @Test void limitsAreExact() throws IOException {
        byte[] bytes = raw(out -> { file(out, "a", 4); file(out, "level.dat", 6); out.writeByte(0); });
        assertEquals(2, WorldManifest.read(new ByteArrayInputStream(bytes), 10, 2).entries().size());
        assertThrows(IOException.class, () -> WorldManifest.read(new ByteArrayInputStream(bytes), 9, 2));
        assertThrows(IOException.class, () -> WorldManifest.read(new ByteArrayInputStream(bytes), 10, 1));
    }

    @Test void entriesOnlyAcceptARealHash() {
        for (String hash : Arrays.asList(null, "", "../session.lock", "A".repeat(64), "0".repeat(63))) {
            assertThrows(IllegalArgumentException.class, () -> new Entry("level.dat", false, 1, hash));
        }
        assertThrows(IllegalArgumentException.class, () -> new Entry("region", true, 0, "0".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new Entry("region", true, 1, null));
    }
}
