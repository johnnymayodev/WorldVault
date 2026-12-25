package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import dev.worldvault.core.MemoryStore.Fault;
import static dev.worldvault.core.IncrementalBackupTest.sha;
import static org.junit.jupiter.api.Assertions.*;

/** Finding and repairing NAS files that were damaged after they were stored. */
class SpotCheckTest {
    private static final BooleanSupplier NO = () -> false;
    private static final BooleanSupplier YES = () -> true;
    @TempDir Path root;
    MemoryStore nas = new MemoryStore();
    IncrementalBackupTest.Device device;
    UUID world;

    @BeforeEach void setup() throws IOException {
        device = new IncrementalBackupTest().new Device(root.resolve("device"), nas);
        device.enable();
        device.write("level.dat", "level 1");
        for (int i = 0; i < 5; i++) device.write("region/r.0." + i + ".mca", "region " + i);
        device.write("data/copy.dat", "region 0");
        device.backup();
        world = device.setting().worldId();
    }

    String object(String hash) { return "WorldVault/" + world + "/objects/" + hash; }
    Set<String> objects() {
        Set<String> names = new TreeSet<>();
        for (String name : nas.files.keySet()) if (name.startsWith(object(""))) names.add(name.substring(object("").length()));
        return names;
    }
    /** The disk changed the stored bytes, but the size still looks right. */
    void damage(String hash) { nas.files.put(object(hash), "damaged".getBytes()); }
    SpotCheck check(BooleanSupplier closing, BooleanSupplier waiting) { return new SpotCheck(root.resolve("checks"), closing, waiting); }
    int run(SpotCheck check) { return check.run(device.repository, world, device.world); }
    int checkAll() { return run(check(NO, NO)); }
    int checkOne() { return run(check(NO, YES)); }
    String position() throws IOException { return Files.readString(root.resolve("checks/" + world)); }
    void assertRestores() throws IOException { assertEquals(device.fingerprint(), device.stored(device.setting().revision())); }

    @Test void damageIsFoundWithinOneRotationAndRepaired() throws IOException {
        List<String> stored = List.copyOf(objects());
        assertEquals(6, stored.size());
        List<Runnable> damages = new ArrayList<>();
        for (String hash : stored) {
            damages.add(() -> damage(hash));
            damages.add(() -> nas.files.put(object(hash), new byte[0]));
            damages.add(() -> nas.unreadable.add(object(hash)));
        }
        for (int i = 0; i < damages.size(); i++) {
            String hash = stored.get(i / 3);
            damages.get(i).run();
            assertThrows(IOException.class, () -> device.stored(1));
            for (int run = 0; run < stored.size(); run++) assertEquals(0, checkOne());
            assertTrue(objects().contains(hash + ".damaged"));
            assertRestores();
            try (var lease = device.repository.lock(world)) { device.repository.prune(world, lease); }
            assertEquals(new TreeSet<>(stored), objects(), "the next backup removes the damaged file");
        }
    }

    @Test void eachCheckContinuesWhereTheLastOneStopped() throws IOException {
        List<String> stored = List.copyOf(objects());
        nas.files.put(object("upload-" + UUID.randomUUID() + ".tmp"), new byte[3]);
        for (int run = 0; run < 13; run++) {
            checkOne();
            assertEquals(stored.get(run % 6), position());
        }
        String last = position();
        checkAll();
        assertEquals(last, position(), "a full check ends where it began");
        for (String odd : List.of("", "~ not a hash")) {
            Files.writeString(root.resolve("checks/" + world), odd);
            checkOne();
            assertEquals(stored.get(0), position());
        }
    }

    @Test void aFileThatCannotBeRepairedIsSetAsideReportedOnceAndReplacedByALaterBackup() throws IOException {
        damage(sha("region 1"));
        damage(sha("region 0"));
        device.write("region/r.0.1.mca", "changed!");
        device.write("data/copy.dat", "changed?");
        assertEquals(1, checkAll(), "the second file has another copy in the world");
        assertTrue(objects().contains(sha("region 1") + ".damaged"));
        assertFalse(objects().contains(sha("region 1")));
        assertEquals(0, checkAll());
        device.write("region/r.0.1.mca", "region 1");
        device.backup();
        assertRestores();
        assertNotEquals(device.fingerprint(), device.stored(1), "the older backup can be restored again too");
        assertFalse(objects().contains(sha("region 1") + ".damaged"));
    }

    @Test void aFileOnlyAnOlderOrFullBackupNeedsCannotBeRepaired() throws IOException {
        device.write("region/r.0.1.mca", "region 9");
        device.backup();
        damage(sha("region 1"));
        assertEquals(1, checkAll());
        assertRestores();

        Path archive = root.resolve("full");
        try (var out = Files.newOutputStream(archive)) { new WorldArchive().capture(device.world, device.revision(3), out); }
        try (var lease = device.repository.lock(world)) { device.repository.publish(archive, device.revision(3), 2, lease); }
        damage(sha("region 2"));
        assertEquals(1, checkAll());
        assertTrue(objects().contains(sha("region 2") + ".damaged"));
    }

    @Test void damageFoundTwiceReplacesTheOldDamagedFile() throws IOException {
        for (int i = 0; i < 2; i++) {
            damage(sha("region 1"));
            assertEquals(0, checkAll());
            assertRestores();
        }
        assertEquals(7, objects().size());
    }

    @Test void oneBadReadOfAGoodFileChangesNothing() throws IOException {
        Set<String> stored = objects();
        nas.misreads = 1;
        assertEquals(0, checkAll());
        assertEquals(stored, objects());
    }

    @Test void closingTheGameSkipsTheCheck() throws IOException {
        damage(sha("region 1"));
        nas.requests = 0;
        assertEquals(0, run(check(YES, NO)));
        assertEquals(0, nas.requests);
        assertFalse(Files.exists(root.resolve("checks")));
    }

    @Test void closingTheGameDuringACheckLeavesEveryFileAlone() throws IOException {
        Set<String> stored = objects();
        List<String> order = List.copyOf(stored);
        for (int allowed = 1; allowed <= 6; allowed++) {
            Files.createDirectories(root.resolve("checks"));
            Files.writeString(root.resolve("checks/" + world), "");
            int[] asked = {0};
            int limit = allowed;
            assertEquals(0, run(check(() -> asked[0]++ >= limit, NO)));
            assertEquals(limit + 1, asked[0], "stopped at once");
            assertEquals(stored, objects());
            assertEquals(limit == 1 ? "" : order.get(limit - 2), position(), "the unfinished file is checked next time");
        }
    }

    @Test void aRepairFinishesEvenIfTheGameCloses() throws IOException {
        damage(List.copyOf(objects()).get(0));
        assertEquals(0, run(check(() -> objects().stream().anyMatch(name -> name.endsWith(".damaged")), NO)));
        assertRestores();
    }

    @Test void aCheckStopsAfterTwoSecondsOr64Megabytes() throws IOException {
        long[] now = {0};
        List<String> order = List.copyOf(objects());
        run(new SpotCheck(root.resolve("checks"), NO, NO, () -> now[0] += 700_000_000));
        assertEquals(order.get(1), position(), "0.7 and 1.4 seconds after the start, but not 2.1");

        Files.delete(root.resolve("checks/" + world));
        for (String hash : order) nas.files.remove(object(hash));
        byte[] large = new byte[30_000_000];
        List<String> sorted = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            large[0] = (byte) i;
            sorted.add(HexFormat.of().formatHex(WorldArchive.sha256().digest(large)));
            nas.files.put(object(sorted.get(i)), large.clone());
        }
        Collections.sort(sorted);
        checkAll();
        assertEquals(sorted.get(1), position());
        nas.files.put(object("f".repeat(64)), new byte[70_000_000]);
        Files.writeString(root.resolve("checks/" + world), sorted.get(3));
        assertEquals(1, checkAll(), "a file above the limit is still checked when it is next");
        assertEquals("f".repeat(64), position());
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void aFailedCheckLosesNothingAndIsNeverReportedAsAFailure(Fault fault) throws IOException {
        String hash = sha("region 1");
        damage(hash);
        var before = new MemoryStore();
        before.files.putAll(nas.files);
        before.folders.addAll(nas.folders);
        for (int request = 1; ; request++) {
            nas.files.clear();
            nas.files.putAll(before.files);
            nas.fail(fault, request);
            int unrepaired = checkAll();
            boolean finished = nas.requests < request;
            assertFalse(nas.renamedUnchecked, "renamed without checking the lock, request " + request);
            nas.recover();
            for (String name : objects()) assertTrue(!name.endsWith(".damaged") || name.equals(hash + ".damaged"), "set aside a good file: " + name);
            if (!objects().contains(hash)) assertEquals(1, unrepaired, "not reported after request " + request);
            assertEquals(0, checkAll());
            // Whatever the failure left behind, the next backup completes.
            var next = new IncrementalBackupTest().new Device(root.resolve(fault + "-" + request), nas);
            Files.delete(next.world);
            IncrementalBackupTest.copy(device.world, next.world);
            var manifest = new WorldManifest(device.revision(2), new WorldArchive().scan(next.world));
            Path contents = Files.createDirectories(next.folder.resolve("contents")), saved = next.folder.resolve("manifest");
            try (var out = Files.newOutputStream(saved)) { manifest.write(out); }
            try (var lease = next.repository.lock(world)) {
                new WorldArchive().collect(manifest, next.repository.missing(manifest), List.of(file -> next.world.resolve(file.path())), contents);
                next.repository.publish(saved, contents, 1, lease, LeaseHeartbeat.NONE, missing -> { });
                assertEquals(manifest.fingerprint(), next.repository.downloadWorld(world, 2, next.folder.resolve("restored"), lease).fingerprint());
            }
            if (finished) {
                assertTrue(request > 30);
                return;
            }
        }
    }

    @Test void aPositionThatCannotBeSavedOnlyRepeatsWork() throws IOException {
        Files.writeString(root.resolve("checks"), "in the way");
        damage(List.copyOf(objects()).get(0));
        assertEquals(0, checkOne());
        assertRestores();
    }

    @Test void nothingStoredOrABusyWorldIsFine() throws IOException {
        assertEquals(0, check(NO, NO).run(device.repository, UUID.randomUUID(), device.world));
        damage(sha("region 1"));
        try (var lease = device.repository.lock(world)) { assertEquals(0, checkAll()); }
        assertEquals(0, checkAll());
        assertRestores();
    }
}
