package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Which hashes a scan reuses. Tests make that visible by changing a file without its size, modified time or write count:
 * a scan that still reports the old content did not read the file.
 */
class RegionIndexTest {
    private static final String REGION = "region/r.0.0.mca";
    private static final String NETHER = "DIM-1/region/r.-1.2.mca";
    @TempDir Path root;
    final WorldArchive archive = new WorldArchive();
    Path world;
    RegionIndex index;

    @BeforeEach void setup() throws IOException {
        world = root.resolve("saves/World");
        write(world, "level.dat", "level 1");
        write(world, REGION, "region 1");
        write(world, NETHER, "nether 1");
        write(world, "entities/r.0.0.mca", "entity 1");
        write(world, "region/c.0.0.mcc", "chunks 1");
        restart();
    }

    /** What is left in memory is gone, as after quitting or crashing. */
    void restart() { index = new RegionIndex(root.resolve("index")); }

    static void write(Path world, String file, String content) throws IOException {
        Files.createDirectories(world.resolve(file).getParent());
        Files.writeString(world.resolve(file), content);
    }

    /** Leaves no sign of the change, except that the content differs. */
    static void writeUnseen(Path world, String file, String content) throws IOException {
        Path path = world.resolve(file);
        FileTime modified = Files.getLastModifiedTime(path);
        assertEquals(Files.size(path), content.length());
        Files.writeString(path, content);
        Files.setLastModifiedTime(path, modified);
    }

    String paused() throws IOException { return WorldManifest.fingerprint(index.scanPaused(archive, world)); }
    String closed() throws IOException { return WorldManifest.fingerprint(index.scanClosed(archive, world)); }
    String actual() throws IOException { return archive.fingerprint(world); }
    Path saved() { return root.resolve("index/World"); }

    @Test void aChangedCountSizeOrTimeEachForcesAHash() throws IOException {
        String first = actual();
        assertEquals(first, paused());
        writeUnseen(world, REGION, "region 2");
        assertNotEquals(first, actual());
        assertEquals(first, paused(), "an unchanged region was read again");

        index.wrote(world.resolve(REGION));
        assertEquals(actual(), paused());

        writeUnseen(world, REGION, "region 3");
        assertNotEquals(actual(), paused());
        Files.setLastModifiedTime(world.resolve(REGION), FileTime.fromMillis(Files.getLastModifiedTime(world.resolve(REGION)).toMillis() - 5000));
        assertEquals(actual(), paused(), "an older time is a change too");

        FileTime modified = Files.getLastModifiedTime(world.resolve(REGION));
        write(world, REGION, "region 4 is longer");
        Files.setLastModifiedTime(world.resolve(REGION), modified);
        assertEquals(actual(), paused());
    }

    @Test void onlyTheRegionThatWasWrittenIsReadAgain() throws IOException {
        paused();
        writeUnseen(world, REGION, "region 2");
        String expected = actual();
        writeUnseen(world, NETHER, "nether 2");
        index.wrote(root.resolve("saves/other/../World").resolve(REGION));
        assertEquals(expected, paused());
        index.wrote(world.resolve(NETHER));
        assertEquals(actual(), paused());
    }

    @Test void everyOtherFileIsAlwaysRead() throws IOException {
        paused();
        writeUnseen(world, "level.dat", "level 2");
        assertEquals(actual(), paused());
        writeUnseen(world, "region/c.0.0.mcc", "chunks 2");
        assertEquals(actual(), paused());
        write(world, "data/new.dat", "new");
        write(world, "region/r.5.5.mca", "new region");
        assertEquals(actual(), paused());
        Files.delete(world.resolve(NETHER));
        assertEquals(actual(), paused());
    }

    @Test void aRegionThatChangesDuringTheScanIsReadAgain() throws IOException {
        long bytes = "level 1".length() + 4 * "region 1".length();
        var changing = new WorldArchive((phase, total) -> {
            if (total != bytes) return;
            try { write(world, REGION, "region 2"); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        });
        FileTime old = FileTime.fromMillis(1_000_000);
        Files.setLastModifiedTime(world.resolve(REGION), old);
        String before = actual();
        assertEquals(before, WorldManifest.fingerprint(index.scanPaused(changing, world)));
        assertNotEquals(old, Files.getLastModifiedTime(world.resolve(REGION)));
        assertNotEquals(before, actual());
        assertEquals(actual(), paused());
    }

    @Test void aClosedWorldIsReadInFullAndTheNextSessionReusesIt() throws IOException {
        closed();
        for (String file : List.of(REGION, NETHER, "entities/r.0.0.mca")) writeUnseen(world, file, "unseen 1");
        assertEquals(actual(), closed(), "a closed world must be read in full");
        String first = actual();
        restart();
        index.begin(world);
        writeUnseen(world, REGION, "region 2");
        assertEquals(first, paused());
        index.wrote(world.resolve(REGION));
        assertEquals(actual(), paused());
    }

    @Test void writesFromAnEarlierSessionDoNotHideAReusableHash() throws IOException {
        index.begin(world);
        index.wrote(world.resolve(REGION));
        String first = closed();
        index.begin(world);
        writeUnseen(world, REGION, "region 2");
        assertEquals(first, paused());
    }

    @Test void aSessionWithoutAFullHashAtTheEndLeavesNothingToTrust() throws IOException {
        closed();
        for (boolean crash : List.of(true, false)) {
            index.begin(world);
            assertFalse(Files.exists(saved()));
            paused();
            assertFalse(Files.exists(saved()), "a pause must not save what the session may still change");
            if (crash) restart();
            writeUnseen(world, REGION, crash ? "region 2" : "region 3");
            index.begin(world);
            assertEquals(actual(), paused());
        }
    }

    @Test void aDamagedIndexIsIgnoredAndRemoved() throws IOException {
        closed();
        byte[] content = Files.readAllBytes(saved());
        writeUnseen(world, REGION, "region 2");
        String expected = actual();
        List<byte[]> damaged = new ArrayList<>();
        for (int i = 0; i < content.length; i++) {
            damaged.add(Arrays.copyOf(content, i));
            byte[] flipped = content.clone();
            flipped[i] ^= 1;
            damaged.add(flipped);
        }
        damaged.add(Arrays.copyOf(content, content.length + 1));
        byte[] newer = content.clone();
        newer[3]++;
        damaged.add(checksummed(newer));
        damaged.add(checksummed(Arrays.copyOf(content, content.length - 10)));
        for (byte[] bytes : damaged) {
            Files.write(saved(), bytes);
            index.begin(world);
            assertFalse(Files.exists(saved()));
            assertEquals(expected, paused());
        }
        Files.write(saved(), content);
        index.begin(world);
        assertNotEquals(expected, paused(), "the undamaged index is used");
    }

    private static byte[] checksummed(byte[] content) {
        byte[] body = Arrays.copyOf(content, content.length - 32);
        System.arraycopy(WorldArchive.sha256().digest(body), 0, content, body.length, 32);
        return content;
    }

    @Test void worldsDoNotShareAnything() throws IOException {
        Path other = root.resolve("saves/World 2");
        write(other, "level.dat", "level 1");
        write(other, REGION, "region 1");
        closed();
        index.scanClosed(archive, other);
        String first = archive.fingerprint(other);
        index.begin(world);
        index.forget(world);
        writeUnseen(world, REGION, "region 2");
        writeUnseen(other, REGION, "region 2");
        index.wrote(world.resolve(REGION));
        assertEquals(actual(), paused());
        assertEquals(first, WorldManifest.fingerprint(index.scanPaused(archive, other)));
        restart();
        index.begin(other);
        assertEquals(first, WorldManifest.fingerprint(index.scanPaused(archive, other)));
    }

    @Test void anIndexThatCannotBeSavedOrRemovedOnlyCostsTime() throws IOException {
        write(root, "index", "a file is in the way");
        assertEquals(actual(), closed());
        index.begin(world);
        writeUnseen(world, REGION, "region 2");
        assertEquals(actual(), paused());

        Files.delete(root.resolve("index"));
        write(root, "index/World/stuck", "a folder is in the way");
        assertEquals(actual(), closed());
        index.begin(world);
        writeUnseen(world, REGION, "region 3");
        assertEquals(actual(), paused());
    }

    @Test void aDownloadIsIndexed() throws IOException {
        closed();
        for (String file : List.of(REGION, NETHER)) write(world, file, "download");
        var entries = archive.scan(world);
        index.downloaded(world, entries);
        restart();
        index.begin(world);
        writeUnseen(world, REGION, "region 2");
        assertEquals(WorldManifest.fingerprint(entries), paused());
        index.wrote(world.resolve(REGION));
        assertEquals(actual(), paused());

        Files.delete(world.resolve(REGION));
        index.downloaded(world, entries);
        assertEquals(actual(), paused(), "a world that is already changing again is not indexed");
    }

    @Test void aPauseBackupReadsLittleAndStoresTheExactWorld() throws IOException {
        var store = new LocalStore(root.resolve("nas"));
        var repository = new RevisionRepository(store, archive);
        var preferences = new BackupPreferences(root.resolve("preferences"));
        var owner = UUID.randomUUID();
        preferences.toggle("World", "nas", owner, true);
        var sessions = new SessionManager(root.resolve("sessions"), "nas", repository, archive, index::scanPaused);
        var backups = new BackupCoordinator(preferences, repository, sessions, "nas", owner, root.resolve("replaced"));
        backups.backup("World", world, "World", "1.20.1", 3465);
        assertEquals(actual(), preferences.find("World", "nas", owner).orElseThrow().fingerprint());

        write(world, "level.dat", "level 2");
        write(world, REGION, "region 2");
        index.wrote(world.resolve(REGION));
        backups.backup("World", world, "World", "1.20.1", 3465);
        var setting = preferences.find("World", "nas", owner).orElseThrow();
        assertEquals(actual(), setting.fingerprint());
        try (var lease = repository.lock(setting.worldId())) {
            assertEquals(actual(), repository.downloadWorld(setting.worldId(), 2, root.resolve("restored"), lease).fingerprint());
        }
        assertEquals(actual(), archive.fingerprint(root.resolve("restored")));

        // The NAS no longer has a content whose remembered hash is wrong, so staging notices.
        writeUnseen(world, NETHER, "nether 2");
        try (var objects = Files.walk(root.resolve("nas"))) {
            for (Path object : objects.filter(path -> path.getFileName().toString().equals(IncrementalBackupTest.sha("nether 1"))).toList()) Files.delete(object);
        }
        assertThrows(IOException.class, () -> backups.backup("World", world, "World", "1.20.1", 3465));
        index.forget(world);
        backups.backup("World", world, "World", "1.20.1", 3465);
        assertEquals(actual(), preferences.find("World", "nas", owner).orElseThrow().fingerprint());
        assertEquals(List.of(), sessions.pending());
    }
}
