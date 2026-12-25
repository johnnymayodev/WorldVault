package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

/** Whole backups with the incremental session layout: staging, retrying, and sessions left behind by 0.1.1. */
class IncrementalBackupTest {
    @TempDir Path root;
    final UUID owner = UUID.randomUUID();
    LocalStore store;
    Device device;

    /** One device's saved state and world. Creating it again on the same folder is a restart. */
    final class Device {
        final Path folder;
        final Path world;
        final RevisionRepository repository;
        final BackupPreferences preferences;
        final SessionManager sessions;
        final BackupCoordinator backups;

        Device(Path folder, VaultStore nas) throws IOException { this(folder, nas, new WorldArchive()); }
        Device(Path folder, VaultStore nas, WorldArchive archive) throws IOException {
            this.folder = folder;
            world = Files.createDirectories(folder.resolve("world"));
            repository = new RevisionRepository(nas, archive);
            preferences = new BackupPreferences(folder.resolve("preferences.properties"));
            sessions = new SessionManager(folder.resolve("cache"), "nas", repository, archive);
            backups = new BackupCoordinator(preferences, repository, sessions, "nas", owner, folder.resolve("replaced"));
        }

        void enable() throws IOException { preferences.toggle("World", "nas", owner, true); }
        BackupPreferences.Setting setting() { return preferences.find("World", "nas", owner).orElseThrow(); }
        Revision revision(long number) { return new Revision(setting().worldId(), number, "World", "1.20.1", 3465, owner); }
        void backup() throws IOException { backup(() -> { }); }
        void backup(SessionManager.CaptureConfirmation captured) throws IOException { backups.backup("World", world, "World", "1.20.1", 3465, captured); }
        void write(String file, String content) throws IOException {
            Files.createDirectories(world.resolve(file).getParent());
            Files.writeString(world.resolve(file), content);
        }
        String fingerprint() throws IOException { return new WorldArchive().fingerprint(world); }
        String stored(long number) throws IOException {
            Path restored = Files.createTempDirectory(folder, "restored-").resolve("world");
            try (var lease = repository.lock(setting().worldId())) { return repository.downloadWorld(setting().worldId(), number, restored, lease).fingerprint(); }
        }
        SessionRecord pending() throws IOException {
            assertEquals(1, sessions.pending().size());
            return sessions.pending().get(0);
        }
        Path pendingFolder() throws IOException { return sessions.directory(pending()); }
        Path cloud() { return root.resolve("nas/WorldVault/" + setting().worldId()); }
        boolean incremental(long number) throws IOException {
            try (var in = Files.newInputStream(cloud().resolve(String.format("%020d.wva", number)))) { return WorldManifest.readIfManifest(in).isPresent(); }
        }
        void assertNothingStaged() throws IOException { assertEquals(Set.of(), names(folder.resolve("cache"))); }
    }

    static Set<String> names(Path folder) throws IOException {
        if (!Files.exists(folder)) return Set.of();
        try (var paths = Files.list(folder)) { return new TreeSet<>(paths.map(path -> path.getFileName().toString()).toList()); }
    }

    static String sha(String content) { return HexFormat.of().formatHex(WorldArchive.sha256().digest(content.getBytes())); }

    @BeforeEach void setup() throws IOException {
        store = new LocalStore(root.resolve("nas"));
        device = new Device(root.resolve("device"), store);
        device.enable();
        device.write("level.dat", "level 1");
        device.write("region/r.0.0.mca", "kept region");
        device.write("region/r.0.1.mca", "old region");
    }

    void restart() throws IOException { device = new Device(device.folder, store); }

    /** Revision 1 is on the NAS and a snapshot of later progress could not be uploaded. Returns its fingerprint. */
    String snapshotWaits() throws IOException {
        device.backup();
        device.write("level.dat", "level 2");
        device.write("region/r.0.1.mca", "new region");
        store.failUpload = true;
        assertThrows(IOException.class, device::backup);
        store.failUpload = false;
        restart();
        return device.fingerprint();
    }

    @Test void stagesAndUploadsOnlyWhatTheNasLacks() throws IOException {
        device.write("region/empty.mca", "");
        device.backup();
        assertTrue(device.incremental(1));
        device.write("level.dat", "level 2");
        device.write("data/a.dat", "same");
        device.write("data/b.dat", "same");
        device.backup(() -> {
            assertEquals(SessionRecord.State.PREPARING, device.pending().state());
            assertEquals(Set.of("manifest", "objects", "session.properties"), names(device.pendingFolder()));
            assertEquals(new TreeSet<>(Set.of(sha("level 2"), sha("same"))), names(device.pendingFolder().resolve("objects")));
            assertEquals(3, names(device.cloud().resolve("objects")).size(), "nothing is uploaded before the world is released");
        });
        assertEquals(device.fingerprint(), device.stored(2));
        assertEquals(device.fingerprint(), device.setting().fingerprint());
        device.assertNothingStaged();
        device.backup(() -> assertEquals(Set.of(), names(device.pendingFolder().resolve("objects"))));
        assertEquals(3, device.setting().revision());
        assertEquals(device.fingerprint(), device.stored(3));
    }

    @Test void aWorldThatChangesDuringStagingUploadsNothingAndLeavesNoStaging() throws IOException {
        long bytes = "level 1".length() + "kept region".length() + "old region".length();
        for (String change : List.of("OLD region", "short", "old region and more", "")) {
            device.write("region/r.0.1.mca", "old region");
            var changing = new Device(device.folder, store, new WorldArchive((phase, total) -> {
                if (!phase.equals("hash") || total != bytes) return;
                try {
                    if (change.isEmpty()) Files.delete(device.world.resolve("region/r.0.1.mca"));
                    else device.write("region/r.0.1.mca", change);
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }));
            assertThrows(IOException.class, changing::backup);
            device.assertNothingStaged();
            device.write("region/r.0.1.mca", "old region");
            var resumed = new IOException("world resumed");
            assertSame(resumed, assertThrows(IOException.class, () -> changing.backup(() -> { throw resumed; })));
            assertEquals(1, resumed.getSuppressed().length);
            device.assertNothingStaged();
            assertEquals(Set.of(), names(device.cloud().resolve("objects")));
        }
        assertEquals(0, device.repository.latest(device.setting().worldId()));
        device.backup();
        assertEquals(device.fingerprint(), device.stored(1));
    }

    @Test void aRetryPublishesTheSnapshotAndNotLaterProgress() throws IOException {
        String snapshot = snapshotWaits();
        assertEquals(new TreeSet<>(Set.of(sha("level 2"), sha("new region"))), names(device.pendingFolder().resolve("objects")));
        device.write("level.dat", "level 3");
        device.write("region/r.0.0.mca", "changed at last");
        device.backup();
        assertEquals(snapshot, device.stored(2));
        assertEquals(device.fingerprint(), device.stored(3));
        assertEquals(3, device.setting().revision());
        device.assertNothingStaged();
    }

    @Test void aRetryReplacesLostFilesFromTheLocalWorld() throws IOException {
        String snapshot = snapshotWaits();
        Path staged = device.pendingFolder().resolve("objects");
        Files.writeString(staged.resolve(sha("level 2")), "LEVEL 2");
        Files.delete(staged.resolve(sha("new region")));
        Files.writeString(staged.resolve(sha("new region") + ".tmp"), "left by a crash");
        Files.delete(device.cloud().resolve("objects/" + sha("kept region")));
        device.backup();
        assertEquals(snapshot, device.stored(2));
        assertEquals(snapshot, device.stored(3));
        assertFalse(Files.exists(device.folder.resolve("replaced")));
        device.assertNothingStaged();
    }

    @Test void aRetryFindsEveryFileInTheSnapshotWithoutTheLocalWorld() throws IOException {
        String snapshot = snapshotWaits();
        device.sessions.completeWorld(device.pending(), List.of());
        WorldArchive.deleteTree(device.cloud().resolve("objects"));
        WorldArchive.deleteTree(device.pendingFolder().resolve("objects"));
        for (String file : List.of("level.dat", "region/r.0.0.mca", "region/r.0.1.mca")) device.write(file, "played since");
        device.backup();
        assertTrue(device.incremental(2), "a snapshot that was given its whole world still uses its manifest");
        assertEquals(snapshot, device.stored(2));
        assertEquals(device.fingerprint(), device.stored(3));
    }

    @FunctionalInterface interface Damage { void apply(Path session) throws IOException; }

    @Test void aSnapshotThatLostAFileNeverBlocksLaterBackups() throws IOException {
        Map<String, Damage> cases = new LinkedHashMap<>();
        cases.put("staged file is gone", session -> Files.delete(session.resolve("objects/" + sha("level 2"))));
        cases.put("staged file is damaged", session -> Files.writeString(session.resolve("objects/" + sha("level 2")), "LEVEL 2"));
        cases.put("staged files are gone", session -> WorldArchive.deleteTree(session.resolve("objects")));
        cases.put("NAS file is gone", session -> Files.delete(device.cloud().resolve("objects/" + sha("kept region"))));
        cases.put("manifest is gone", session -> Files.delete(session.resolve("manifest")));
        cases.put("manifest is damaged", session -> Files.writeString(session.resolve("manifest"), "damaged"));
        cases.put("manifest is of another revision", session -> {
            try (var out = Files.newOutputStream(session.resolve("manifest"))) {
                new WorldManifest(device.revision(9), new WorldArchive().scan(device.world)).write(out);
            }
        });
        for (var damage : cases.entrySet()) for (boolean uploading : List.of(true, false)) {
            device = new Device(root.resolve(damage.getKey() + uploading), store);
            device.enable();
            for (var file : Map.of("level.dat", "level 1", "region/r.0.0.mca", "kept region", "region/r.0.1.mca", "old region").entrySet())
                device.write(file.getKey(), file.getValue());
            snapshotWaits();
            var lost = device.pending();
            assertEquals(SessionRecord.State.PUBLISHING, lost.state());
            if (!uploading) lost.withState(SessionRecord.State.READY).save(device.sessions.directory(lost));
            damage.getValue().apply(device.pendingFolder());
            var left = names(device.pendingFolder());
            device.write("level.dat", "level 3");
            device.write("region/r.0.0.mca", "KEPT region");

            store.failUpload = true;
            assertThrows(IOException.class, device::backup, damage.getKey());
            store.failUpload = false;
            assertEquals(2, device.sessions.pending().size(), "nothing is given up before a backup succeeds");
            assertTrue(device.sessions.pending().contains(lost.withState(SessionRecord.State.PREPARING)));
            assertEquals(1, device.setting().revision());

            restart();
            device.backup();
            device.assertNothingStaged();
            assertEquals(3, device.setting().revision());
            assertEquals(device.fingerprint(), device.stored(2));
            assertEquals(device.fingerprint(), device.stored(3));
            Path kept = device.folder.resolve("replaced/incomplete-" + lost.id());
            assertEquals(Set.of(kept.getFileName().toString()), names(device.folder.resolve("replaced")));
            assertTrue(names(kept).containsAll(left), damage.getKey());
        }
    }

    @Test void aTemporaryLocalFailureKeepsTheSnapshotForAnotherTry() throws IOException {
        String snapshot = snapshotWaits();
        Path staged = device.pendingFolder().resolve("objects/" + sha("level 2"));
        Files.delete(staged);
        Files.createDirectories(staged.resolve("in the way"));
        var pending = device.pending();
        assertThrows(IOException.class, device::backup);
        assertEquals(List.of(pending), device.sessions.pending());
        assertEquals(1, device.setting().revision());
        WorldArchive.deleteTree(staged);
        device.backup();
        assertEquals(snapshot, device.stored(2));
    }

    @Test void deletingNasBackupsFirstGivesAWaitingSnapshotItsWholeWorld() throws IOException {
        String snapshot = snapshotWaits();
        var pending = device.pending();
        WorldArchive.deleteTree(device.world);
        device.backups.delete(device.preferences.toggle("World", "nas", owner, false));
        assertFalse(Files.exists(root.resolve("nas/WorldVault/" + pending.revision().worldId())));
        assertEquals(List.of(pending), device.sessions.pending());
        assertEquals(snapshot, new WorldArchive().fingerprint(device.sessions.world(pending)));
    }

    /** What 0.1.1 leaves behind: a whole world, and once it began uploading, the packed revision. */
    SessionRecord leftBy011(SessionRecord.State state, boolean packed) throws IOException {
        var record = new SessionRecord(UUID.randomUUID(), "nas", device.revision(device.setting().revision() + 1), device.setting().revision(), state);
        Path session = device.sessions.directory(record);
        record.save(session);
        for (var file : new WorldArchive().scan(device.world)) {
            Path target = session.resolve("world").resolve(file.path());
            if (file.directory()) Files.createDirectories(target);
            else { Files.createDirectories(target.getParent()); Files.copy(device.world.resolve(file.path()), target); }
        }
        if (packed) try (var out = Files.newOutputStream(session.resolve("revision.wva"))) { new WorldArchive().capture(session.resolve("world"), record.revision(), out); }
        assertTrue(Files.readString(session.resolve("session.properties")).contains("format=1"));
        return record;
    }

    @Test void aSessionLeftBy011PublishesOnceAndTheNextBackupIsIncremental() throws IOException {
        long revision = 0;
        for (var state : List.of(SessionRecord.State.READY, SessionRecord.State.PUBLISHING)) for (boolean packed : List.of(false, true)) {
            device.write("level.dat", "left " + state + packed);
            String older = device.fingerprint();
            leftBy011(state, packed);
            device.write("level.dat", "newer " + state + packed);
            store.failUpload = true;
            assertThrows(IOException.class, device::backup);
            store.failUpload = false;
            assertEquals(1, device.pending().format(), "a failed upload leaves it as it was");
            restart();
            device.backup();
            device.assertNothingStaged();
            assertFalse(device.incremental(revision + 1));
            assertEquals(older, device.stored(revision + 1));
            assertTrue(device.incremental(revision + 2));
            assertEquals(device.fingerprint(), device.stored(revision + 2));
            revision += 2;
            assertEquals(revision, device.setting().revision());
        }
    }

    @Test void aSessionFrom011WithoutItsWorldDoesNotBlockLaterBackups() throws IOException {
        var record = leftBy011(SessionRecord.State.READY, false);
        Files.delete(device.sessions.world(record).resolve("level.dat"));
        device.backup();
        assertEquals(device.fingerprint(), device.stored(1));
        assertTrue(Files.isRegularFile(device.folder.resolve("replaced/incomplete-" + record.id() + "/world/region/r.0.0.mca")));
    }

    /** Whichever request fails, a later backup succeeds, and a snapshot that finished staging is never skipped. */
    @ParameterizedTest @EnumSource(MemoryStore.Fault.class)
    void anyFailedRequestLosesNoFinishedSnapshot(MemoryStore.Fault fault) throws IOException {
        var counting = new MemoryStore();
        var first = new Device(root.resolve("first"), counting);
        play(first, 1);
        first.enable();
        first.backup();
        play(first, 2);
        var saved = new MemoryStore();
        saved.files.putAll(counting.files);
        saved.folders.addAll(counting.folders);
        copy(first.folder, root.resolve("saved"));
        counting.requests = 0;
        first.backup();
        int total = counting.requests;
        assertTrue(total > 40, "expected a request for every step");
        long waited = IntStream.rangeClosed(1, total).parallel()
                .filter(request -> assertDoesNotThrow(() -> snapshotWaitedAfter(fault, request, saved), fault + " at request " + request)).count();
        assertTrue(waited > total / 3, "expected many failures after staging, not " + waited);
    }

    static void copy(Path source, Path target) throws IOException {
        try (var paths = Files.walk(source)) { for (Path path : paths.toList()) Files.copy(path, target.resolve(source.relativize(path))); }
    }

    /** Continues from the saved first backup. True if the failure left a finished snapshot waiting. */
    private boolean snapshotWaitedAfter(MemoryStore.Fault fault, int request, MemoryStore saved) throws IOException {
        var nas = new MemoryStore();
        nas.files.putAll(saved.files);
        nas.folders.addAll(saved.folders);
        Path folder = root.resolve("request-" + request);
        copy(root.resolve("saved"), folder);
        var before = new Device(folder, nas);
        String second = before.fingerprint();
        nas.fail(fault, request);
        boolean succeeded = false;
        try { before.backup(); succeeded = true; } catch (IOException expected) { }
        nas.recover();
        assertEquals(second, before.fingerprint());

        var after = new Device(folder, nas);
        boolean waits = !after.sessions.pending().isEmpty();
        if (succeeded) { assertFalse(waits); assertEquals(2, after.setting().revision()); }
        play(after, 3);
        String third = after.fingerprint();
        after.backup();
        after.assertNothingStaged();
        long latest = after.setting().revision();
        assertEquals(waits || succeeded ? 3 : 2, latest);
        assertEquals(latest, after.repository.latest(after.setting().worldId()));
        assertEquals(third, after.stored(latest));
        if (latest == 3) assertEquals(second, after.stored(2));
        assertFalse(Files.exists(folder.resolve("replaced")));
        assertEquals(third, after.fingerprint());
        return waits;
    }

    static void play(Device device, int session) throws IOException {
        device.write("level.dat", "level " + session);
        device.write("region/r.0.0.mca", "kept region");
        device.write("region/r.0.1.mca", "region " + session);
        device.write("data/new-" + session + ".dat", "added in " + session);
    }
}
