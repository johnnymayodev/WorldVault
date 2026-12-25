package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.worldvault.core.SyncCoordinator.Kind.*;
import static dev.worldvault.core.SyncCoordinator.Action.*;

class SyncCoordinatorTest {
    @TempDir Path root;
    LocalStore store;
    RevisionRepository repository;
    BackupPreferences preferences;
    SessionManager sessions;
    WorldArchive archive = new WorldArchive();
    UUID owner = UUID.randomUUID();
    DeviceIdentity device = new DeviceIdentity(UUID.randomUUID(), "Test device");
    Clock clock = Clock.fixed(Instant.parse("2026-12-02T12:00:00Z"), ZoneOffset.UTC);
    Path world;
    RegionIndex regions;

    @BeforeEach void setup() throws Exception {
        store = new LocalStore(root.resolve("nas"));
        repository = new RevisionRepository(store, archive);
        preferences = new BackupPreferences(root.resolve("preferences"));
        sessions = new SessionManager(root.resolve("sessions"), "nas", repository, archive);
        world = Files.createDirectories(root.resolve("saves/World"));
        regions = new RegionIndex(root.resolve("index"));
        Files.writeString(world.resolve("level.dat"), "local");
    }

    SyncCoordinator sync() { return sync((a, b) -> Files.move(a, b)); }
    SyncCoordinator sync(SyncCoordinator.Move move) { return sync(move, directory -> false); }
    SyncCoordinator sync(java.util.function.Predicate<String> guarded) { return sync((a, b) -> Files.move(a, b), guarded); }
    SyncCoordinator sync(SyncCoordinator.Move move, java.util.function.Predicate<String> guarded) {
        return new SyncCoordinator(preferences, repository, sessions, archive, "nas", owner, "1.20.1", 3465,
                device, clock, root.resolve("sessions"), root.resolve("replaced"), dir -> { }, move, guarded, regions::downloaded);
    }
    /** Changes a local file once the whole world has been hashed, so the scan is already out of date. */
    SyncCoordinator changesAfterScan(long worldBytes, String file, String content) {
        var plain = archive;
        archive = new WorldArchive((phase, bytes) -> {
            if (!phase.equals("hash") || bytes != worldBytes) return;
            try { Files.writeString(world.resolve(file), content); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        });
        try { return sync(); } finally { archive = plain; }
    }
    BackupPreferences.Setting setting() { return preferences.find("World", "nas", owner).orElseThrow(); }
    void enable() throws Exception { preferences.toggle("World", "nas", owner, true); }
    void publish(long number, String contents) throws Exception {
        Path source = Files.createDirectories(root.resolve("remote-" + number));
        Files.writeString(source.resolve("level.dat"), contents);
        publish(source, new Revision(setting().worldId(), number, "World", "1.20.1", 3465, owner));
    }
    /** Stores a revision the way a device with 0.1.1 would. IncrementalSyncTest repeats every test with format 2. */
    void publish(Path source, Revision revision) throws Exception {
        Path captured = root.resolve("captured-" + UUID.randomUUID() + ".wva");
        try (var out = Files.newOutputStream(captured)) { archive.capture(source, revision, out); }
        try (var lease = repository.lock(revision.worldId())) {
            repository.publish(captured, revision, revision.number() - 1, lease);
            repository.prune(revision.worldId(), lease);
        }
    }
    static Map<String, String> files(Path folder) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (var paths = Files.walk(folder)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                files.put(folder.relativize(path).toString().replace('\\', '/'), HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return files;
    }
    void cleanAtOne() throws Exception {
        enable(); publish(1, "local"); preferences.published(setting(), 1, archive.fingerprint(world));
    }

    @Test void disabledNeverTouchesNas() throws Exception {
        store.loseLease = true;
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
    }
    @Test void unavailableNasWarnsAndPreservesWorld() throws Exception {
        enable(); store.loseLease = true;
        assertEquals(OFFLINE, sync().prepareOpen("World", world).kind());
        assertEquals("local", Files.readString(world.resolve("level.dat")));
    }
    @Test void sameRevisionWritesCheckout() throws Exception {
        cleanAtOne();
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        try (var lease = repository.lock(setting().worldId())) { assertEquals(device.id(), repository.readCheckout(setting().worldId(), lease).device()); }
    }
    @Test void heartbeatRefreshAndReleaseRespectCheckoutOwnership() throws Exception {
        cleanAtOne(); sync().prepareOpen("World", world);
        sync().heartbeat(setting(), false);
        try (var lease = repository.lock(setting().worldId())) {
            assertEquals(clock.instant(), repository.readCheckout(setting().worldId(), lease).heartbeat());
        }
        sync().heartbeat(setting(), true);
        try (var lease = repository.lock(setting().worldId())) {
            assertNull(repository.readCheckout(setting().worldId(), lease));
            repository.writeCheckout(setting().worldId(), new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant(), clock.instant(), 1), lease);
        }
        assertThrows(IOException.class, () -> sync().heartbeat(setting(), false));
        assertThrows(IOException.class, () -> sync().heartbeat(setting(), true));
    }

    @Test void anotherDeviceRequiresTakeoverEvenWhenStale() throws Exception {
        cleanAtOne();
        try (var lease = repository.lock(setting().worldId())) {
            repository.writeCheckout(setting().worldId(), new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant().minusSeconds(900), clock.instant().minusSeconds(900), 1), lease);
        }
        var result = sync().prepareOpen("World", world);
        assertEquals(IN_USE, result.kind()); assertTrue(result.marker().stale(clock));
        assertEquals(PLAY, sync().prepareOpen("World", world, TAKE_OVER).kind());
    }
    @Test void cleanLocalAutomaticallyDownloadsCloud() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals("cloud", Files.readString(world.resolve("level.dat")));
        assertEquals(2, setting().revision()); assertEquals(archive.fingerprint(world), setting().fingerprint());
        try (var paths = Files.walk(root.resolve("replaced"))) { assertTrue(paths.anyMatch(p -> p.getFileName().toString().equals("level.dat"))); }
    }
    @Test void aDownloadedWorldNeedsNoFullHashInItsFirstSession() throws Exception {
        cleanAtOne();
        Path cloud = Files.createDirectories(root.resolve("cloud/region")).getParent();
        Files.writeString(cloud.resolve("level.dat"), "cloud");
        Files.writeString(cloud.resolve("region/r.0.0.mca"), "region 1");
        publish(cloud, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner));
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        UUID cloudOnly = UUID.randomUUID();
        publish(cloud, new Revision(cloudOnly, 1, "Other", "1.20.1", 3465, owner));
        Path other = sync().download(cloudOnly, world.getParent());
        for (Path downloaded : List.of(world, other)) {
            String content = archive.fingerprint(downloaded);
            regions = new RegionIndex(root.resolve("index"));
            regions.begin(downloaded);
            RegionIndexTest.writeUnseen(downloaded, "region/r.0.0.mca", "region 2");
            assertEquals(content, WorldManifest.fingerprint(regions.scanPaused(archive, downloaded)));
        }
    }
    @Test void syncOnlyDownloadsWithoutClaimingCheckoutAndOpenStillClaimsIt() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        assertEquals(PLAY, sync().syncOnly("World", world, CHECK).kind());
        assertEquals("cloud", Files.readString(world.resolve("level.dat")));
        try (var lease = repository.lock(setting().worldId())) { assertNull(repository.readCheckout(setting().worldId(), lease)); }
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        try (var lease = repository.lock(setting().worldId())) { assertEquals(device.id(), repository.readCheckout(setting().worldId(), lease).device()); }
    }

    @Test void syncOnlyBlocksActiveForeignCheckoutBeforeRetryingPending() throws Exception {
        cleanAtOne();
        try (var staged = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var marker = new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant(), clock.instant(), 1);
        try (var lease = repository.lock(setting().worldId())) { repository.writeCheckout(setting().worldId(), marker, lease); }
        assertEquals(IN_USE, sync().syncOnly("World", world, CHECK).kind());
        assertEquals(1, repository.latest(setting().worldId()));
        assertEquals(pending, sessions.pending());
        try (var lease = repository.lock(setting().worldId())) { assertEquals(marker, repository.readCheckout(setting().worldId(), lease)); }
    }

    @Test void openBlocksForeignCheckoutBeforeRetryingPending() throws Exception {
        cleanAtOne();
        try (var staged = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var confirmed = setting();
        var marker = new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant(), clock.instant(), 1);
        try (var lease = repository.lock(setting().worldId())) { repository.writeCheckout(setting().worldId(), marker, lease); }
        assertEquals(IN_USE, sync().prepareOpen("World", world).kind());
        assertEquals(1, repository.latest(setting().worldId()));
        assertEquals(pending, sessions.pending());
        assertEquals(confirmed, setting());
        try (var lease = repository.lock(setting().worldId())) { assertEquals(marker, repository.readCheckout(setting().worldId(), lease)); }
    }

    @Test void openTreatsStaleForeignCheckoutAsInUse() throws Exception {
        cleanAtOne();
        try (var staged = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var marker = new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant().minusSeconds(900), clock.instant().minusSeconds(900), 1);
        try (var lease = repository.lock(setting().worldId())) { repository.writeCheckout(setting().worldId(), marker, lease); }
        assertEquals(IN_USE, sync().prepareOpen("World", world).kind());
        assertEquals(pending, sessions.pending());
        try (var lease = repository.lock(setting().worldId())) { assertEquals(marker, repository.readCheckout(setting().worldId(), lease)); }
    }

    @Test void takeOverPublishesPendingWithOwnCheckout() throws Exception {
        cleanAtOne();
        try (var staged = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var marker = new CheckoutMarker(UUID.randomUUID(), "Other", clock.instant(), clock.instant(), 1);
        try (var lease = repository.lock(setting().worldId())) { repository.writeCheckout(setting().worldId(), marker, lease); }
        assertEquals(PLAY, sync().prepareOpen("World", world, TAKE_OVER).kind());
        assertEquals(2, repository.latest(setting().worldId()));
        assertEquals(2, setting().revision());
        assertTrue(sessions.pending().isEmpty());
        try (var lease = repository.lock(setting().worldId())) {
            var own = repository.readCheckout(setting().worldId(), lease);
            assertEquals(device.id(), own.device());
            assertEquals(2, own.base());
        }
    }

    @Test void syncOnlyLeavesOwnAndStaleForeignCheckoutsUnchanged() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        for (UUID id : List.of(device.id(), UUID.randomUUID())) {
            var marker = new CheckoutMarker(id, "Existing", clock.instant().minusSeconds(900), clock.instant().minusSeconds(900), 1);
            try (var lease = repository.lock(setting().worldId())) { repository.writeCheckout(setting().worldId(), marker, lease); }
            assertEquals(PLAY, sync().syncOnly("World", world, CHECK).kind());
            try (var lease = repository.lock(setting().worldId())) { assertEquals(marker, repository.readCheckout(setting().worldId(), lease)); }
        }
    }

    @Test void syncOnlyConflictCheckPreservesFilesAndPendingUntilExplicitResolution() throws Exception {
        cleanAtOne();
        try (var staged = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        publish(2, "cloud");
        Files.writeString(world.resolve("level.dat"), "offline");
        assertEquals(DIVERGED, sync().syncOnly("World", world, CHECK).kind());
        assertEquals("offline", Files.readString(world.resolve("level.dat")));
        assertEquals(1, sessions.pending().size());
        assertEquals(PLAY, sync().syncOnly("World", world, KEEP_BOTH).kind());
        assertEquals("offline", Files.readString(world.resolveSibling("World (Test device)").resolve("level.dat")));
        try (var lease = repository.lock(setting().worldId())) { assertNull(repository.readCheckout(setting().worldId(), lease)); }
    }

    @Test void dirtyOrUnknownLocalPromptsAndUseCloudPreservesOriginal() throws Exception {
        cleanAtOne(); publish(2, "cloud"); Files.writeString(world.resolve("level.dat"), "offline progress");
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
        assertEquals("offline progress", Files.readString(world.resolve("level.dat")));
        assertEquals(PLAY, sync().prepareOpen("World", world, USE_CLOUD).kind());
        try (var paths = Files.walk(root.resolve("replaced"))) {
            var original = paths.filter(p -> p.getFileName().toString().equals("level.dat")).findFirst().orElseThrow();
            assertEquals("offline progress", Files.readString(original));
        }
    }
    @Test void unknownFingerprintIsDirty() throws Exception {
        enable(); publish(1, "cloud");
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
    }
    @Test void keepBothCreatesDisabledCopy() throws Exception {
        cleanAtOne(); publish(2, "cloud"); Files.writeString(world.resolve("level.dat"), "offline progress");
        assertEquals(PLAY, sync().prepareOpen("World", world, KEEP_BOTH).kind());
        assertEquals("offline progress", Files.readString(world.resolveSibling("World (Test device)").resolve("level.dat")));
        assertFalse(preferences.find("World (Test device)", "nas", owner).orElseThrow().enabled());
    }
    @Test void failedKeepBothMoveRemovesStagingAndPreservesSource() throws Exception {
        cleanAtOne(); publish(2, "cloud"); Files.writeString(world.resolve("level.dat"), "offline progress");
        var sync = sync((a, b) -> {
            if (a.getParent().getFileName().toString().startsWith("download-")) throw new IOException("Keep both move failed");
            Files.move(a, b);
        });
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world, KEEP_BOTH));
        assertEquals("offline progress", Files.readString(world.resolve("level.dat")));
        assertFalse(Files.exists(world.resolveSibling("World (Test device)")));
        assertNoStaging();
    }
    @Test void missingHistoryRotatesUuidAndPreservesOldDataAndPending() throws Exception {
        cleanAtOne(); var old = setting();
        try (var active = sessions.backupWorld(world, new Revision(old.worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        pending.withState(SessionRecord.State.CONFLICT).save(sessions.directory(pending));
        preferences.published(setting(), 3, archive.fingerprint(world));
        assertEquals(MISSING_HISTORY, sync().prepareOpen("World", world).kind());
        assertEquals(PLAY, sync().prepareOpen("World", world, NEW_HISTORY).kind());
        assertNotEquals(old.worldId(), setting().worldId()); assertEquals(0, setting().revision()); assertNull(setting().fingerprint());
        assertEquals(1, repository.latest(old.worldId()));
        assertEquals(1, sessions.pending().size());
        assertEquals("local", Files.readString(sessions.world(pending).resolve("level.dat")), "the snapshot no longer needs the old history");
    }
    @Test void confirmedPublishingLeftoverIsRetiredInsteadOfBlockingOpen() throws Exception {
        cleanAtOne();
        var leftover = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting().worldId(), 1, "World", "1.20.1", 3465, owner), 0, SessionRecord.State.PUBLISHING);
        leftover.save(sessions.directory(leftover));
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(leftover, SessionRecord.load(root.resolve("replaced/published-" + leftover.id())));
        assertTrue(sessions.pending().isEmpty());
    }

    @Test void failedRetirementOfConfirmedLeftoverDoesNotBlockOpen() throws Exception {
        cleanAtOne();
        var leftover = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting().worldId(), 1, "World", "1.20.1", 3465, owner), 0, SessionRecord.State.PUBLISHING);
        leftover.save(sessions.directory(leftover));
        Files.createDirectories(root.resolve("replaced/published-" + leftover.id() + "/blocked"));
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(List.of(leftover), sessions.pending());
        assertTrue(Files.isRegularFile(sessions.directory(leftover).resolve("session.properties")));
    }

    @Test void guardedWorldSkipsPendingPublicationOnOpen() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var confirmed = setting();
        assertEquals(PLAY, sync("World"::equals).prepareOpen("World", world).kind());
        assertEquals(1, repository.latest(setting().worldId()));
        assertEquals(confirmed, setting());
        assertEquals(pending, sessions.pending());
        assertEquals(SessionRecord.State.READY, sessions.pending().get(0).state());
        assertEquals("local", Files.readString(world.resolve("level.dat")));
    }

    @Test void guardedWorldSkipsPendingPublicationInManagementSync() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var confirmed = setting();
        assertEquals(PLAY, sync("World"::equals).syncOnly("World", world, CHECK).kind());
        assertEquals(1, repository.latest(setting().worldId()));
        assertEquals(confirmed, setting());
        assertEquals(pending, sessions.pending());
        try (var lease = repository.lock(setting().worldId())) { assertNull(repository.readCheckout(setting().worldId(), lease)); }
    }

    @Test void guardedWorldStillDownloadsNewerCloudRevision() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        publish(2, "cloud");
        assertEquals(PLAY, sync("World"::equals).prepareOpen("World", world).kind());
        assertEquals("cloud", Files.readString(world.resolve("level.dat")));
        assertEquals(2, setting().revision());
        assertTrue(sessions.pending().isEmpty());
        assertEquals(pending, SessionRecord.load(root.resolve("replaced/conflict-" + pending.id())));
    }

    @Test void readyPendingIsRetriedBeforeComparing() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(2, setting().revision()); assertTrue(sessions.pending().isEmpty());
    }
    @Test void aPendingSessionFrom011IsPublishedOnOpen() throws Exception {
        cleanAtOne();
        var record = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner), 1, SessionRecord.State.READY);
        record.save(sessions.directory(record));
        Files.writeString(Files.createDirectories(sessions.world(record)).resolve("level.dat"), "older progress");
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(2, setting().revision());
        assertTrue(sessions.pending().isEmpty());
        try (var lease = repository.lock(setting().worldId())) { repository.download(setting().worldId(), 2, root.resolve("published"), lease); }
        assertEquals("older progress", Files.readString(root.resolve("published/level.dat")));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
    }
    @Test void aSnapshotThatLostAFileBlocksNeitherOpeningNorANewerCopy() throws Exception {
        cleanAtOne();
        Files.writeString(world.resolve("level.dat"), "snapshot");
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        try (var staged = Files.list(sessions.directory(pending).resolve("objects"))) { for (Path file : staged.toList()) Files.delete(file); }
        Files.writeString(world.resolve("level.dat"), "played offline");
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals("played offline", Files.readString(world.resolve("level.dat")));
        assertEquals(1, repository.latest(setting().worldId()));
        assertEquals(List.of(pending.withState(SessionRecord.State.PREPARING)), sessions.pending());
        publish(2, "cloud");
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
        assertEquals(PLAY, sync().prepareOpen("World", world, USE_CLOUD).kind());
        assertTrue(Files.isRegularFile(root.resolve("replaced/conflict-" + pending.id() + "/manifest")));
        assertTrue(sessions.pending().isEmpty());
    }
    @Test void conflictPendingPromptsAndIsPreservedUntilResolution() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        publish(2, "cloud");
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
        assertEquals(SessionRecord.State.CONFLICT, sessions.pending().get(0).state());
        assertEquals(PLAY, sync().prepareOpen("World", world, KEEP_BOTH).kind());
        assertTrue(sessions.pending().isEmpty());
        assertTrue(Files.isRegularFile(root.resolve("replaced/conflict-" + pending.id() + "/world/level.dat")));
    }
    @Test void damagedExtractionNeverMovesOriginal() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        Path remote = root.resolve("nas/WorldVault/" + setting().worldId() + "/00000000000000000002.wva");
        byte[] bytes = Files.readAllBytes(remote); bytes[bytes.length - 8] ^= 1; Files.write(remote, bytes);
        var result = sync().prepareOpen("World", world);
        assertEquals(CLOUD_FAILED, result.kind());
        assertFalse(result.detail().isEmpty());
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertEquals(1, setting().revision());
        assertNoStaging();
    }
    @Test void failedSecondMoveRollsBackOriginal() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        var sync = sync((a, b) -> { if (a.getParent().getFileName().toString().startsWith("download-")) throw new IOException("Injected second move failure"); Files.move(a, b); });
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world));
        assertEquals("local", Files.readString(world.resolve("level.dat"))); assertEquals(1, setting().revision());
    }
    @Test void failedLocalCheckAfterExtractionRemovesDownloadedStaging() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        var sync = new SyncCoordinator(preferences, repository, sessions, archive, "nas", owner, "1.20.1", 3465,
                device, clock, root.resolve("sessions"), root.resolve("replaced"),
                dir -> { throw new IOException("Local world is open"); }, (a, b) -> Files.move(a, b));
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertNoStaging();
    }
    @Test void failedInstallRemovesDownloadedStagingAfterRollback() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        var sync = sync((a, b) -> {
            if (a.getParent().getFileName().toString().startsWith("download-")) throw new IOException("Injected install failure");
            Files.move(a, b);
        });
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world));
        assertFalse(Files.exists(root.resolve("index")));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertNoStaging();
    }
    @Test void preExistingStagingNameIsNotDeleted() throws IOException {
        Path cache = Files.createDirectories(root.resolve("staging-collision"));
        Path existing = Files.createDirectory(cache.resolve("download-00000000-0000-0000-0000-000000000001"));
        Files.writeString(existing.resolve("keep"), "original");
        assertThrows(IOException.class, () -> SyncCoordinator.createStaging(cache, UUID.fromString("00000000-0000-0000-0000-000000000001")));
        assertEquals("original", Files.readString(existing.resolve("keep")));
    }
    void assertNoStaging() throws IOException {
        try (var paths = Files.list(root.resolve("sessions"))) {
            assertTrue(paths.noneMatch(path -> path.getFileName().toString().startsWith("download-")));
        }
    }
    @Test void preferenceFailureAfterSwapRollsBackOriginalAndKeepsOldBaseline() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var conflict = sessions.pending().get(0).withState(SessionRecord.State.CONFLICT);
        conflict.save(sessions.directory(conflict));
        publish(2, "cloud");
        Files.createDirectory(root.resolve("preferences.tmp"));
        assertThrows(IOException.class, () -> sync().prepareOpen("World", world, USE_CLOUD));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertEquals(1, setting().revision());
        assertEquals(List.of(conflict), sessions.pending());
    }

    @Test void failedConflictMoveRollsBackSwapUnderUseCloud() throws Exception {
        assertFailedConflictMoveRollsBack(USE_CLOUD);
    }

    @Test void failedConflictMoveRollsBackSwapUnderKeepBoth() throws Exception {
        assertFailedConflictMoveRollsBack(KEEP_BOTH);
    }

    @Test void useCloudMovesSnapshotThatConflictsDuringResolution() throws Exception {
        assertNewlyConflictedSnapshotMovesDuring(USE_CLOUD);
    }

    @Test void keepBothMovesSnapshotThatConflictsDuringResolution() throws Exception {
        assertNewlyConflictedSnapshotMovesDuring(KEEP_BOTH);
    }

    private void assertNewlyConflictedSnapshotMovesDuring(SyncCoordinator.Action action) throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        publish(2, "cloud");
        assertEquals(SessionRecord.State.READY, pending.state());
        assertEquals(PLAY, sync().prepareOpen("World", world, action).kind());
        assertEquals(2, setting().revision());
        assertTrue(sessions.pending().isEmpty());
        assertTrue(Files.isRegularFile(root.resolve("replaced/conflict-" + pending.id() + "/world/level.dat")));
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
    }

    @Test void failedConflictMoveDuringExplicitResolutionRestoresNewlyConflictedSnapshot() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        publish(2, "cloud");
        var confirmed = setting();
        var sync = sync((source, target) -> {
            if (target.getFileName().toString().startsWith("conflict-")) throw new IOException("Conflict move failed");
            Files.move(source, target);
        });
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world, USE_CLOUD));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertEquals(confirmed, setting());
        assertEquals(1, sessions.pending().size());
        assertEquals(pending.id(), sessions.pending().get(0).id());
        assertEquals(SessionRecord.State.CONFLICT, sessions.pending().get(0).state());
        assertFalse(Files.exists(root.resolve("replaced/conflict-" + pending.id())));
    }

    private void assertFailedConflictMoveRollsBack(SyncCoordinator.Action action) throws Exception {
        cleanAtOne();
        for (int i = 0; i < 2; i++) {
            try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        }
        List<SessionRecord> conflicts = new ArrayList<>();
        for (var record : sessions.pending()) {
            var conflict = record.withState(SessionRecord.State.CONFLICT);
            conflict.save(sessions.directory(conflict));
            conflicts.add(conflict);
        }
        publish(2, "cloud");
        Files.writeString(world.resolve("level.dat"), "offline");
        var confirmed = setting();
        int[] moved = {0};
        var sync = sync((source, target) -> {
            if (target.getFileName().toString().startsWith("conflict-") && ++moved[0] == 2) throw new IOException("Second conflict move failed");
            Files.move(source, target);
        });
        assertThrows(IOException.class, () -> sync.prepareOpen("World", world, action));
        assertEquals("offline", Files.readString(world.resolve("level.dat")));
        assertEquals(confirmed, setting());
        assertEquals(new HashSet<>(conflicts), new HashSet<>(sessions.pending()));
        for (var conflict : conflicts) assertFalse(Files.exists(root.resolve("replaced/conflict-" + conflict.id())));
    }

    @Test void downloadSkipsCaseVariantOfRetainedName() throws Exception {
        cleanAtOne();
        var retained = setting();
        WorldArchive.deleteTree(world);
        UUID otherId = UUID.randomUUID();
        Path source = Files.createDirectory(root.resolve("lower-source"));
        Files.writeString(source.resolve("level.dat"), "lower");
        publish(source, new Revision(otherId, 1, "world", "1.20.1", 3465, owner));
        Path copy = sync().download(otherId, world.getParent());
        assertEquals(world.resolveSibling("world (2)"), copy);
        assertTrue(preferences.find("world (2)", "nas", owner).orElseThrow().enabled());
        assertEquals(retained, preferences.find("World", "nas", owner).orElseThrow());
    }

    @Test void downloadSkipsCaseVariantOfOnDiskDirectory() throws Exception {
        Path saves = world.getParent();
        Files.createDirectories(saves.resolve("Existing"));
        UUID otherId = UUID.randomUUID();
        Path source = Files.createDirectory(root.resolve("disk-source"));
        Files.writeString(source.resolve("level.dat"), "disk");
        publish(source, new Revision(otherId, 1, "existing", "1.20.1", 3465, owner));
        Path copy = sync().download(otherId, saves);
        assertEquals(saves.resolve("existing (2)"), copy);
    }

    @Test void sanitizerTrimsAfterTruncation() {
        String longName = "A".repeat(99) + ".suffix";
        assertEquals("A".repeat(99), SyncCoordinator.sanitize(longName));
        String reservedAfterTruncation = "CON." + "A".repeat(120);
        String sanitized = SyncCoordinator.sanitize(reservedAfterTruncation);
        assertTrue(sanitized.startsWith("CON_."));
        assertFalse(sanitized.endsWith("."));
    }

    @Test void retainedDirectoryNameForcesUniqueDownload() throws Exception {
        cleanAtOne();
        var retained = setting();
        WorldArchive.deleteTree(world);
        UUID otherId = UUID.randomUUID();
        Path source = Files.createDirectory(root.resolve("other-world"));
        Files.writeString(source.resolve("level.dat"), "other");
        publish(source, new Revision(otherId, 1, "World", "1.20.1", 3465, owner));
        Path copy = sync().download(otherId, world.getParent());
        assertEquals(world.resolveSibling("World (2)"), copy);
        assertTrue(preferences.find("World (2)", "nas", owner).orElseThrow().enabled());
        assertEquals(retained, preferences.find("World", "nas", owner).orElseThrow());
    }

    @Test void keepBothSkipsRetainedCopyName() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        var old = preferences.toggle("World (Test device)", "nas", owner, false);
        Files.writeString(world.resolve("level.dat"), "offline progress");
        assertEquals(PLAY, sync().prepareOpen("World", world, KEEP_BOTH).kind());
        Path copy = world.resolveSibling("World (Test device) (2)");
        assertEquals("offline progress", Files.readString(copy.resolve("level.dat")));
        assertEquals(old, preferences.find("World (Test device)", "nas", owner).orElseThrow());
        var created = preferences.find("World (Test device) (2)", "nas", owner).orElseThrow();
        assertFalse(created.enabled());
        assertNotEquals(old.worldId(), created.worldId());
    }

    @Test void sanitizerProducesWindowsSafeNames() {
        assertEquals("CON_", SyncCoordinator.sanitize("CON"));
        assertEquals("con_.txt", SyncCoordinator.sanitize("con.txt"));
        assertEquals("Lpt1_", SyncCoordinator.sanitize("Lpt1"));
        assertEquals("World", SyncCoordinator.sanitize("World."));
        assertEquals("World", SyncCoordinator.sanitize("World. . "));
        assertEquals("Normal World", SyncCoordinator.sanitize("Normal World"));
    }

    @Test void wrongVersionAndOwnerCannotReplaceLocal() throws Exception {
        enable();
        publish(world, new Revision(setting().worldId(), 1, "World", "1.21", 4000, UUID.randomUUID()));
        assertThrows(IOException.class, () -> sync().prepareOpen("World", world, USE_CLOUD));
        assertEquals("local", Files.readString(world.resolve("level.dat")));
    }
    @Test void keepBothCopiesEverythingAndNoticesAChangeWhileCopying() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        Files.writeString(world.resolve("level.dat"), "offline");
        Files.createDirectories(world.resolve("data/empty"));
        Files.writeString(world.resolve("data/zero.dat"), "");
        Files.writeString(world.resolve("data/raids.dat"), "raids");
        Files.writeString(world.resolve("session.lock"), "lock");
        String offline = archive.fingerprint(world);
        var sync = changesAfterScan("offline".length() + "raids".length(), "data/raids.dat", "RAIDS");
        Path copy = world.resolveSibling("World (Test device)");
        String message = assertThrows(IOException.class, () -> sync.prepareOpen("World", world, KEEP_BOTH)).getMessage();
        assertEquals("World changed while it was being copied: data/raids.dat", message);
        assertFalse(Files.exists(copy));
        assertNoStaging();
        assertEquals("offline", Files.readString(world.resolve("level.dat")));

        Files.writeString(world.resolve("data/raids.dat"), "raids");
        assertEquals(PLAY, sync().prepareOpen("World", world, KEEP_BOTH).kind());
        assertEquals(offline, archive.fingerprint(copy));
        assertFalse(Files.exists(copy.resolve("session.lock")));
        assertEquals("cloud", Files.readString(world.resolve("level.dat")));
        assertNoStaging();
    }
    @Test void newDeviceDownloadsEnabledMappingAndRejectsDuplicate() throws Exception {
        cleanAtOne();
        var otherPreferences = new BackupPreferences(root.resolve("other-preferences"));
        var other = new SyncCoordinator(otherPreferences, repository, sessions, archive, "nas", owner, "1.20.1", 3465,
                device, clock, root.resolve("sessions"), root.resolve("replaced"), dir -> { });
        Path copy = other.download(setting().worldId(), world.getParent());
        assertEquals("local", Files.readString(copy.resolve("level.dat")));
        assertTrue(otherPreferences.find(copy.getFileName().toString(), "nas", owner).orElseThrow().enabled());
        assertThrows(IOException.class, () -> other.download(setting().worldId(), world.getParent()));
    }
    @Test void deletedLocalDownloadRelinksOriginalDirectoryAndPreservesEveryPendingState() throws Exception {
        cleanAtOne();
        var old = preferences.toggle("World", "nas", owner, false);
        List<SessionRecord> pending = new ArrayList<>();
        for (var state : SessionRecord.State.values()) {
            var record = new SessionRecord(UUID.randomUUID(), "nas", new Revision(old.worldId(), 2, "World", "1.20.1", 3465, owner), 1, state);
            record.save(sessions.directory(record));
            Files.createDirectories(sessions.world(record));
            Files.writeString(sessions.world(record).resolve("level.dat"), state.name());
            pending.add(record);
        }
        var unrelated = new SessionRecord(UUID.randomUUID(), "other-nas", pending.get(0).revision(), 1, SessionRecord.State.READY);
        unrelated.save(sessions.directory(unrelated));
        var otherWorld = new SessionRecord(UUID.randomUUID(), "nas", new Revision(UUID.randomUUID(), 1, "Other", "1.20.1", 3465, owner), 0, SessionRecord.State.READY);
        otherWorld.save(sessions.directory(otherWorld));
        WorldArchive.deleteTree(world);
        assertEquals(world, sync().download(old.worldId(), world.getParent()));
        assertEquals(old.worldId(), setting().worldId());
        assertTrue(setting().enabled());
        assertEquals(1, setting().revision());
        assertEquals(archive.fingerprint(world), setting().fingerprint());
        assertEquals(1, preferences.list("nas", owner).size());
        assertEquals(List.of(otherWorld), sessions.pending());
        for (var record : pending) {
            Path kept = root.resolve("replaced/restored-" + record.id());
            assertEquals(record, SessionRecord.load(kept));
            assertEquals(record.state().name(), Files.readString(kept.resolve("world/level.dat")));
        }
        assertEquals(unrelated, SessionRecord.load(sessions.directory(unrelated)));
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(1, repository.latest(old.worldId()));
    }

    @Test void directoryTakenDuringDownloadUsesUniqueNameAndMovesExistingRecord() throws Exception {
        cleanAtOne();
        var old = setting();
        WorldArchive.deleteTree(world);
        var downloading = new WorldArchive((phase, bytes) -> {
            if (!phase.equals("extract")) return;
            try { Files.createDirectories(world); Files.writeString(world.resolve("level.dat"), "another world"); }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        var remote = new RevisionRepository(store, downloading);
        var sync = new SyncCoordinator(preferences, remote, sessions, downloading, "nas", owner, "1.20.1", 3465,
                device, clock, root.resolve("sessions"), root.resolve("replaced"), dir -> { });
        Path copy = sync.download(old.worldId(), world.getParent());
        assertEquals(world.resolveSibling("World (2)"), copy);
        assertEquals("another world", Files.readString(world.resolve("level.dat")));
        assertEquals("local", Files.readString(copy.resolve("level.dat")));
        assertTrue(preferences.find("World", "nas", owner).isEmpty());
        var linked = preferences.find("World (2)", "nas", owner).orElseThrow();
        assertEquals(old.worldId(), linked.worldId());
        assertTrue(linked.enabled());
        assertEquals(1, preferences.list("nas", owner).size());
    }

    @Test void failedRestoreRollsBackSessionMovesAndPreferenceChanges() throws Exception {
        cleanAtOne();
        var old = setting();
        try (var active = sessions.backupWorld(world, new Revision(old.worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending().get(0);
        WorldArchive.deleteTree(world);
        Files.createDirectory(root.resolve("preferences.tmp"));
        assertThrows(IOException.class, () -> sync().download(old.worldId(), world.getParent()));
        assertEquals(old, setting());
        assertFalse(Files.exists(world));
        assertEquals(List.of(pending), sessions.pending());
        assertEquals("local", Files.readString(sessions.world(pending).resolve("level.dat")));
        assertFalse(Files.exists(root.resolve("replaced/restored-" + pending.id())));
        assertNoStaging();
    }

    @Test void failedSessionMoveRollsBackEarlierMovesAndInstallation() throws Exception {
        cleanAtOne();
        var old = setting();
        for (int i = 0; i < 2; i++) {
            try (var active = sessions.backupWorld(world, new Revision(old.worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        }
        var pending = sessions.pending();
        WorldArchive.deleteTree(world);
        int[] moved = {0};
        var sync = sync((source, target) -> {
            if (target.getFileName().toString().startsWith("restored-") && ++moved[0] == 2) throw new IOException("Session move failed");
            Files.move(source, target);
        });
        assertThrows(IOException.class, () -> sync.download(old.worldId(), world.getParent()));
        assertEquals(old, setting());
        assertFalse(Files.exists(world));
        assertEquals(new HashSet<>(pending), new HashSet<>(sessions.pending()));
        for (var record : pending) assertEquals("local", Files.readString(sessions.world(record).resolve("level.dat")));
    }

    @Test void failedDownloadLeavesPendingAndMappingUntouched() throws Exception {
        cleanAtOne();
        var old = setting();
        try (var active = sessions.backupWorld(world, new Revision(old.worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        var before = files(sessions.directory(pending.get(0)));
        WorldArchive.deleteTree(world);
        store.loseLease = true;
        assertThrows(IOException.class, () -> sync().download(old.worldId(), world.getParent()));
        assertEquals(old, setting());
        assertEquals(pending, sessions.pending());
        assertEquals(before, files(sessions.directory(pending.get(0))));
    }

    @Test void worldLockedByAnotherTransferIsBusyRatherThanOffline() throws Exception {
        cleanAtOne();
        try (var lease = repository.lock(setting().worldId())) {
            assertEquals(BUSY, sync().prepareOpen("World", world).kind());
            assertEquals(BUSY, sync().syncOnly("World", world, CHECK).kind());
        }
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
    }

    @Test void failedCheckoutWriteStillOffersTheLocalCopy() throws Exception {
        cleanAtOne();
        store.failUpload = true;
        assertEquals(CLOUD_FAILED, sync().prepareOpen("World", world).kind());
        assertEquals(CLOUD_FAILED, sync().prepareOpen("World", world, TAKE_OVER).kind());
        assertEquals("local", Files.readString(world.resolve("level.dat")));
    }

    @Test void failedCloudReadStillOffersTheLocalCopy() throws Exception {
        cleanAtOne(); publish(2, "cloud");
        store.failRead = true;
        assertEquals(CLOUD_FAILED, sync().prepareOpen("World", world).kind());
        assertEquals("local", Files.readString(world.resolve("level.dat")));
        assertEquals(1, setting().revision());
        assertNoStaging();
    }

    @Test void useCloudOnGuardedWorldRetiresObsoleteSnapshotSoLaterProgressUploads() throws Exception {
        cleanAtOne();
        try (var active = sessions.backupWorld(world, new Revision(setting().worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        publish(2, "cloud"); publish(3, "newer cloud");
        Files.writeString(world.resolve("level.dat"), "offline");
        assertEquals(PLAY, sync("World"::equals).prepareOpen("World", world, USE_CLOUD).kind());
        assertTrue(sessions.pending().isEmpty());
        Files.writeString(world.resolve("level.dat"), "played after download");
        new BackupCoordinator(preferences, repository, sessions, "nas", owner, root.resolve("replaced"))
                .backup("World", world, "World", "1.20.1", 3465);
        assertEquals(4, repository.latest(setting().worldId()));
    }

    @Test void keepAliveRefreshesOnlyOwnMarkerAfterTheInterval() throws Exception {
        cleanAtOne(); sync().prepareOpen("World", world);
        Instant start = clock.instant();
        Instant[] now = {start};
        clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return now[0]; }
        };
        var heartbeat = sync().keepAlive(setting());
        try (var lease = repository.lock(setting().worldId())) {
            now[0] = start.plusSeconds(60);
            heartbeat.beat(lease);
            assertEquals(start, repository.readCheckout(setting().worldId(), lease).heartbeat());
            now[0] = start.plusSeconds(900);
            heartbeat.beat(lease);
            assertEquals(now[0], repository.readCheckout(setting().worldId(), lease).heartbeat());
            var foreign = new CheckoutMarker(UUID.randomUUID(), "Other", start, start, 1);
            repository.writeCheckout(setting().worldId(), foreign, lease);
            now[0] = start.plusSeconds(1800);
            heartbeat.beat(lease);
            assertEquals(foreign, repository.readCheckout(setting().worldId(), lease));
        }
    }
}
