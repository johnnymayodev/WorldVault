package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class WorldArchiveTest {
    @TempDir Path root;
    final WorldArchive archive = new WorldArchive();
    final Revision revision = new Revision(UUID.randomUUID(), 1, "Test", "1.20.1", 3465, UUID.randomUUID());

    Path fixture() throws IOException {
        Path world = Files.createDirectory(root.resolve("source"));
        Files.writeString(world.resolve("level.dat"), "level");
        for (String name : List.of("playerdata/player.dat", "dimensions/mod/moon/region/r.0.0.mca", "datapacks/test/data.json")) {
            Path file = world.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, name);
        }
        Files.writeString(world.resolve("session.lock"), "lock");
        return world;
    }

    byte[] capture(Path source) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        archive.capture(source, revision, out);
        return out.toByteArray();
    }

    @Test void fullWorldRoundTripsWithoutLock() throws IOException {
        byte[] bytes = capture(fixture());
        Path target = root.resolve("target");
        assertEquals(revision, archive.extract(new ByteArrayInputStream(bytes), target).revision());
        assertEquals("playerdata/player.dat", Files.readString(target.resolve("playerdata/player.dat")));
        assertTrue(Files.exists(target.resolve("dimensions/mod/moon/region/r.0.0.mca")));
        assertTrue(Files.exists(target.resolve("datapacks/test/data.json")));
        assertFalse(Files.exists(target.resolve("session.lock")));
    }

    @Test void fingerprintsMatchCaptureAndExtractionAndIgnoreOnlyRootLock() throws IOException {
        Path source = fixture();
        String fingerprint = archive.fingerprint(source);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(fingerprint, archive.capture(source, revision, out));
        var extracted = archive.extract(new ByteArrayInputStream(out.toByteArray()), root.resolve("copy"));
        assertEquals(fingerprint, extracted.fingerprint());
        assertEquals(fingerprint, archive.fingerprint(root.resolve("copy")));
        Files.writeString(source.resolve("session.lock"), "different");
        assertEquals(fingerprint, archive.fingerprint(source));
        Files.writeString(source.resolve("level.dat"), "Level");
        assertNotEquals(fingerprint, archive.fingerprint(source));
        Files.writeString(source.resolve("level.dat"), "level");
        Files.move(source.resolve("playerdata/player.dat"), source.resolve("playerdata/renamed.dat"));
        assertNotEquals(fingerprint, archive.fingerprint(source));
    }

    /** Values recorded from the 0.1.1 release. If these change, updated devices see false conflicts. */
    @Test void fingerprintsMatchVersion011() throws IOException {
        Path world = fixture();
        assertEquals("9f181ad66575a509e81a9aa78e8134240bdf117b5fbb28fc350f360b32f4547c", archive.fingerprint(world));
        // "-" and "." sort before "/", upper case before lower case, and only the root lock is skipped.
        Files.createDirectory(world.resolve("region-old"));
        Files.createDirectory(world.resolve("region"));
        Files.createFile(world.resolve("region/r.0.0.mca"));
        Files.writeString(world.resolve("region.txt"), "x");
        Files.writeString(world.resolve("region/session.lock"), "nested");
        Files.writeString(world.resolve("Zed"), "z");
        String expected = "46ca2d5cc19077b700d1c7b8e4fa13e2dddeddf17260c874e210e523d31265c0";
        assertEquals(expected, archive.fingerprint(world));
        assertEquals(expected, archive.capture(world, revision, OutputStream.nullOutputStream()));
    }

    @Test void scanReportsProgressFromTheCallingThread() throws IOException {
        Path world = fixture();
        for (int i = 0; i < 50; i++) Files.write(world.resolve("file-" + i), new byte[i * 1000]);
        List<Long> totals = new ArrayList<>();
        Set<Thread> threads = new HashSet<>();
        var entries = new WorldArchive((phase, bytes) -> {
            assertEquals("hash", phase);
            totals.add(bytes);
            threads.add(Thread.currentThread());
        }).scan(world);
        var files = entries.stream().filter(e -> !e.directory()).toList();
        assertEquals(files.size(), totals.size());
        assertEquals(totals.stream().sorted().toList(), totals);
        assertEquals(files.stream().mapToLong(WorldManifest.Entry::size).sum(), totals.get(totals.size() - 1));
        assertEquals(Set.of(Thread.currentThread()), threads);
    }

    @Test void scanEnforcesLimitsAndRejectsNestedLinks() throws IOException {
        Path world = fixture();
        var entries = archive.scan(world);
        long size = entries.stream().mapToLong(WorldManifest.Entry::size).sum();
        assertEquals(entries, new WorldArchive(size, entries.size()).scan(world));
        assertThrows(IOException.class, () -> new WorldArchive(size - 1, entries.size()).scan(world));
        assertThrows(IOException.class, () -> new WorldArchive(size, entries.size() - 1).scan(world));
        Files.createSymbolicLink(world.resolve("playerdata/linked"), world.resolve("datapacks"));
        assertThrows(IOException.class, () -> archive.scan(world));
    }

    @Test void hashingRejectsAFileThatChangedSize() throws IOException {
        Path file = Files.writeString(root.resolve("file"), "12345");
        assertEquals(5, WorldArchive.hash(file, "file", 5).size());
        assertEquals("World changed during fingerprint", assertThrows(IOException.class, () -> WorldArchive.hash(file, "file", 4)).getMessage());
        assertThrows(EOFException.class, () -> WorldArchive.hash(file, "file", 6));
    }

    @Test void failedScanReportsTheCauseAndLeavesNoFileOpen() throws IOException {
        Path world = fixture();
        for (int i = 0; i < 20; i++) Files.write(world.resolve("file-" + i), new byte[1 << 20]);
        var stopped = new IllegalStateException("stopped");
        assertSame(stopped, assertThrows(IllegalStateException.class,
                () -> new WorldArchive((phase, bytes) -> { throw stopped; }).scan(world)));
        assertNoHashing();
        Path unreadable = world.resolve("file-3");
        Assumptions.assumeTrue(unreadable.toFile().setReadable(false) && !Files.isReadable(unreadable));
        assertThrows(AccessDeniedException.class, () -> archive.scan(world));
        assertNoHashing();
    }

    @Test void interruptedScanStopsAndKeepsTheFlag() throws IOException {
        Path world = fixture();
        Thread.currentThread().interrupt();
        try { assertThrows(IOException.class, () -> archive.scan(world)); }
        finally { assertTrue(Thread.interrupted()); }
        assertNoHashing();
    }

    /** A finished pool thread may linger briefly, so look for one still running archive code. */
    static void assertNoHashing() {
        for (var thread : Thread.getAllStackTraces().entrySet()) {
            if (!thread.getKey().getName().equals("WorldVault hashing")) continue;
            for (var frame : thread.getValue()) assertNotEquals(WorldArchive.class.getName(), frame.getClassName());
        }
    }

    @Test void captureRejectsLinks() throws IOException {
        Path world = fixture();
        Files.createSymbolicLink(world.resolve("linked"), world.resolve("level.dat"));
        assertThrows(IOException.class, () -> capture(world));
    }

    @Test void corruptArchiveIsRemoved() throws IOException {
        byte[] bytes = capture(fixture());
        bytes[bytes.length - 8] ^= 1;
        Path target = root.resolve("target");
        assertThrows(IOException.class, () -> archive.extract(new ByteArrayInputStream(bytes), target));
        assertFalse(Files.exists(target));
    }

    @Test void truncatedArchiveIsRemoved() throws IOException {
        byte[] bytes = capture(fixture());
        Path target = root.resolve("target");
        assertThrows(IOException.class, () -> archive.extract(new ByteArrayInputStream(Arrays.copyOf(bytes, bytes.length / 2)), target));
        assertFalse(Files.exists(target));
    }

    @Test void extractionLimitsAreEnforced() throws IOException {
        byte[] bytes = capture(fixture());
        assertThrows(IOException.class, () -> new WorldArchive(4, 10).extract(new ByteArrayInputStream(bytes), root.resolve("target")));
        assertFalse(Files.exists(root.resolve("target")));
    }

    @Test void traversalIsRejected() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeInt(0x57564131);
            out.writeUTF(revision.worldId().toString());
            out.writeLong(1);
            out.writeUTF("Test");
            out.writeUTF("1.20.1");
            out.writeInt(3465);
            out.writeUTF(revision.owner().toString());
            out.writeByte(2);
            out.writeUTF("../outside");
            out.writeLong(0);
        }
        assertThrows(IOException.class, () -> archive.extract(new ByteArrayInputStream(buffer.toByteArray()), root.resolve("target")));
        assertFalse(Files.exists(root.resolve("outside")));
        assertFalse(Files.exists(root.resolve("target")));
    }

    @Test void existingDestinationIsNeverOverwritten() throws IOException {
        byte[] bytes = capture(fixture());
        Path target = Files.createDirectory(root.resolve("target"));
        Files.writeString(target.resolve("important"), "keep");
        assertThrows(IOException.class, () -> archive.extract(new ByteArrayInputStream(bytes), target));
        assertEquals("keep", Files.readString(target.resolve("important")));
        LocalStore store = new LocalStore(root.resolve("nas"));
        RevisionRepository repository = new RevisionRepository(store, archive);
        Path captured = root.resolve("captured.wva");
        Files.write(captured, bytes);
        try (var lease = repository.lock(revision.worldId())) {
            repository.publish(captured, revision, 0, lease);
            assertThrows(IOException.class, () -> repository.downloadWorld(revision.worldId(), 1, target, lease));
        }
        assertEquals("keep", Files.readString(target.resolve("important")));
    }
}
