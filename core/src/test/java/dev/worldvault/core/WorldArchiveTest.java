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
        assertNoFileWork();
        Path unreadable = world.resolve("file-3");
        Assumptions.assumeTrue(unreadable.toFile().setReadable(false) && !Files.isReadable(unreadable));
        assertThrows(AccessDeniedException.class, () -> archive.scan(world));
        assertNoFileWork();
    }

    @Test void interruptedScanStopsAndKeepsTheFlag() throws IOException {
        Path world = fixture();
        Thread.currentThread().interrupt();
        try { assertThrows(IOException.class, () -> archive.scan(world)); }
        finally { assertTrue(Thread.interrupted()); }
        assertNoFileWork();
    }

    /** A finished pool thread may linger briefly, so look for one still running archive code. */
    static void assertNoFileWork() {
        for (var thread : Thread.getAllStackTraces().entrySet()) {
            if (!thread.getKey().getName().equals("WorldVault files")) continue;
            for (var frame : thread.getValue()) assertNotEquals(WorldArchive.class.getName(), frame.getClassName());
        }
    }

    WorldManifest manifest(Path world) throws IOException { return new WorldManifest(revision, archive.scan(world)); }

    /** Reads a file of the source world as if it were stored on the NAS. */
    static WorldArchive.StoredCopy stored(Path world, List<String> asked) {
        return file -> { asked.add(file.path()); return Files.newInputStream(world.resolve(file.path())); };
    }

    @Test void assemblyTakesEachFileFromTheFirstPlaceThatStillMatches() throws IOException {
        Path world = fixture();
        Files.createDirectories(world.resolve("data/empty"));
        Files.writeString(world.resolve("data/zero.dat"), "");
        var manifest = manifest(world);
        Path near = Files.createDirectories(root.resolve("near/playerdata")).getParent();
        Files.writeString(near.resolve("level.dat"), "LEVEL");
        Files.writeString(near.resolve("playerdata/player.dat"), "playerdata/player.dat");
        Path far = Files.createDirectories(root.resolve("far/datapacks/test/data.json")).getParent().getParent().getParent();
        Files.writeString(far.resolve("level.dat"), "level");
        Files.writeString(far.resolve("playerdata"), "not a folder");
        List<String> asked = new ArrayList<>();
        Path target = root.resolve("target");
        var result = archive.assemble(manifest, List.of(file -> near.resolve(file.path()), file -> far.resolve(file.path())), stored(world, asked), target);
        assertEquals(new WorldArchive.Extracted(revision, archive.fingerprint(world), archive.scan(world)), result);
        assertEquals(result.fingerprint(), archive.fingerprint(target));
        assertEquals(List.of("datapacks/test/data.json", "dimensions/mod/moon/region/r.0.0.mca"), asked);
        assertFalse(Files.exists(target.resolve("session.lock")));
        assertNoFileWork();
    }

    @Test void onlyExactContentIsWritten() throws IOException {
        Path target = root.resolve("file");
        var file = WorldManifest.Entry.ofFile("file", 5, WorldArchive.sha256().digest("12345".getBytes()));
        for (String wrong : List.of("", "1234", "12346", "123456")) {
            assertFalse(WorldArchive.write(new ByteArrayInputStream(wrong.getBytes()), file, target), wrong);
            assertFalse(Files.exists(target));
        }
        assertTrue(WorldArchive.write(new ByteArrayInputStream("12345".getBytes()), file, target));
        assertEquals("12345", Files.readString(target));
        assertThrows(FileAlreadyExistsException.class, () -> WorldArchive.write(new ByteArrayInputStream("12345".getBytes()), file, target));
        assertEquals("12345", Files.readString(target));
    }

    @Test void failedAssemblyRemovesOnlyItsOwnFolder() throws IOException {
        Path world = fixture();
        var manifest = manifest(world);
        Path target = root.resolve("target");
        List<WorldArchive.LocalCopy> local = List.of(file -> world.resolve(file.path()));
        List<WorldArchive.LocalCopy> onlyLevel = List.of(file -> world.resolve(file.path().equals("level.dat") ? "level.dat" : "missing"));
        assertEquals("The NAS backup of datapacks/test/data.json is damaged", assertThrows(IOException.class,
                () -> archive.assemble(manifest, onlyLevel, file -> new ByteArrayInputStream(new byte[(int) file.size()]), target)).getMessage());
        assertFalse(Files.exists(target));
        assertThrows(FileNotFoundException.class, () -> archive.assemble(manifest, onlyLevel, file -> { throw new FileNotFoundException(); }, target));
        assertFalse(Files.exists(target));
        assertEquals("World changed while it was being copied: datapacks/test/data.json",
                assertThrows(IOException.class, () -> archive.assemble(manifest, onlyLevel, null, target)).getMessage());
        assertFalse(Files.exists(target));
        var stopped = new IllegalStateException("stopped");
        assertSame(stopped, assertThrows(IllegalStateException.class,
                () -> new WorldArchive((phase, bytes) -> { throw stopped; }).assemble(manifest, local, null, target)));
        assertFalse(Files.exists(target));
        assertNoFileWork();
        List<WorldManifest.Entry> wrongEmptyFile = new ArrayList<>(manifest.entries());
        wrongEmptyFile.add(new WorldManifest.Entry("zero.dat", false, 0, "0".repeat(64)));
        assertThrows(IOException.class, () -> archive.assemble(new WorldManifest(revision, wrongEmptyFile), local, null, target));
        assertFalse(Files.exists(target));

        Files.createDirectory(target);
        Files.writeString(target.resolve("important"), "keep");
        assertThrows(FileAlreadyExistsException.class, () -> archive.assemble(manifest, local, null, target));
        assertEquals("keep", Files.readString(target.resolve("important")));
    }

    @Test void namesThatCollideOnThisDiskNeverMixContents() throws IOException {
        List<WorldManifest.Entry> entries = new ArrayList<>();
        for (String name : List.of("Map.dat", "level.dat", "map.dat"))
            entries.add(WorldManifest.Entry.ofFile(name, name.length(), WorldArchive.sha256().digest(name.getBytes())));
        var manifest = new WorldManifest(revision, entries);
        Path target = root.resolve("target");
        try {
            archive.assemble(manifest, List.of(), file -> new ByteArrayInputStream(file.path().getBytes()), target);
            assertEquals(manifest.fingerprint(), archive.fingerprint(target));
        } catch (FileAlreadyExistsException e) { assertFalse(Files.exists(target)); }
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
