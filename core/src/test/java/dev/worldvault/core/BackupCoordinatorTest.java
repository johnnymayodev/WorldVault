package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BackupCoordinatorTest {
    @TempDir Path root;
    final UUID owner = UUID.randomUUID();
    LocalStore store;
    RevisionRepository repository;
    BackupPreferences preferences;
    BackupCoordinator backups;
    SessionManager sessions;
    Path world;

    @BeforeEach void setup() throws Exception {
        store = new LocalStore(root.resolve("nas"));
        repository = new RevisionRepository(store, new WorldArchive());
        preferences = new BackupPreferences(root.resolve("preferences.properties"));
        sessions = new SessionManager(root.resolve("cache"), "nas", repository, new WorldArchive());
        backups = new BackupCoordinator(preferences, repository, sessions, "nas", owner, root.resolve("replaced"));
        world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "local progress");
    }

    void backup() throws Exception { backups.backup("World", world, "World", "1.20.1", 3465); }

    @Test void optInBacksUpSuccessiveRevisionsAndOffStopsUploads() throws Exception {
        backup();
        assertTrue(repository.list().isEmpty());
        var setting = preferences.toggle("World", "nas", owner, true);
        backup();
        Files.writeString(world.resolve("level.dat"), "next progress");
        backup();
        assertEquals(2, repository.latest(setting.worldId()));
        preferences.toggle("World", "nas", owner, false);
        backup();
        assertEquals(2, repository.latest(setting.worldId()));
        assertEquals("next progress", Files.readString(world.resolve("level.dat")));
    }

    @Test void sourceIsReleasedAfterStagingAndBeforeUpload() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        List<Long> revisionsAtRelease = new ArrayList<>();
        backups.backup("World", world, "World", "1.20.1", 3465, () -> {
            revisionsAtRelease.add(repository.latest(setting.worldId()));
            Files.writeString(world.resolve("level.dat"), "changed after release");
        });
        assertEquals(List.of(0L), revisionsAtRelease);
        Path restored = root.resolve("restored");
        try (var lease = repository.lock(setting.worldId())) { repository.download(setting.worldId(), 1, restored, lease); }
        assertEquals("local progress", Files.readString(restored.resolve("level.dat")));
    }

    @Test void rejectedCaptureIsDiscardedWithoutUpload() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        assertThrows(IOException.class, () -> backups.backup("World", world, "World", "1.20.1", 3465, () -> { throw new IOException("world changed"); }));
        assertEquals(0, repository.latest(setting.worldId()));
        assertTrue(sessions.pending().isEmpty());
        backup();
        assertEquals(1, repository.latest(setting.worldId()));
    }

    @Test void disabledBackupDeletionPreservesLocalWorldAndCanBeEnabledAgain() throws Exception {
        preferences.toggle("World", "nas", owner, true);
        backup();
        var disabled = preferences.toggle("World", "nas", owner, false);
        backups.delete(disabled);
        assertTrue(repository.list().isEmpty());
        assertFalse(Files.exists(root.resolve("nas/WorldVault/" + disabled.worldId())));
        assertEquals("local progress", Files.readString(world.resolve("level.dat")));
        var enabled = preferences.toggle("World", "nas", owner, true);
        backup();
        assertEquals(1, repository.latest(enabled.worldId()));
        assertNotEquals(disabled.worldId(), enabled.worldId());
    }

    @Test void enabledOrBusyBackupsCannotBeDeleted() throws Exception {
        var enabled = preferences.toggle("World", "nas", owner, true);
        backup();
        assertThrows(IOException.class, () -> backups.delete(enabled));
        var disabled = preferences.toggle("World", "nas", owner, false);
        try (var lock = repository.lock(disabled.worldId())) {
            assertThrows(IOException.class, () -> backups.delete(disabled));
        }
        assertEquals(1, repository.latest(disabled.worldId()));
        assertEquals(1, preferences.find("World", "nas", owner).orElseThrow().revision());
    }

    @Test void failedUploadSurvivesRestartAndRetriesBeforeNewProgress() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        store.failUpload = true;
        assertThrows(IOException.class, this::backup);
        assertEquals(1, sessions.pending().size());
        assertEquals("local progress", Files.readString(world.resolve("level.dat")));
        Files.writeString(world.resolve("level.dat"), "newer progress");
        store.failUpload = false;
        preferences = new BackupPreferences(root.resolve("preferences.properties"));
        sessions = new SessionManager(root.resolve("cache"), "nas", repository, new WorldArchive());
        backups = new BackupCoordinator(preferences, repository, sessions, "nas", owner, root.resolve("replaced"));
        backup();
        assertTrue(sessions.pending().isEmpty());
        assertEquals(2, repository.latest(setting.worldId()));
        assertEquals(2, preferences.find("World", "nas", owner).orElseThrow().revision());
    }
    @Test void publicationConfirmationFailureKeepsRecoverableCopyUntilPreferencesAreSaved() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        Revision revision = new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner);
        try (var staged = sessions.backupWorld(world, revision)) {
            assertThrows(IOException.class, () -> staged.publish(() -> { throw new IOException("Preference disk full"); }));
        }
        assertEquals(1, repository.latest(setting.worldId()));
        assertEquals(0, preferences.find("World", "nas", owner).orElseThrow().revision());
        assertEquals(1, sessions.pending().size());
        backup();
        assertEquals(2, preferences.find("World", "nas", owner).orElseThrow().revision());
        assertTrue(sessions.pending().isEmpty());
    }

    @Test void uncertainRenameDoesNotLoseHistoryOrCreateDuplicateBackup() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        store.uncertainRename = true;
        backup();
        assertEquals(1, repository.latest(setting.worldId()));
        assertEquals(1, preferences.find("World", "nas", owner).orElseThrow().revision());
        assertTrue(sessions.pending().isEmpty());
    }

    @Test void failedDeletionKeepsHistoryForRetry() throws Exception {
        preferences.toggle("World", "nas", owner, true);
        backup();
        var disabled = preferences.toggle("World", "nas", owner, false);
        store.failDelete = true;
        assertThrows(IOException.class, () -> backups.delete(disabled));
        assertEquals(1, preferences.find("World", "nas", owner).orElseThrow().revision());
        assertEquals("local progress", Files.readString(world.resolve("level.dat")));
        store.failDelete = false;
        backups.delete(disabled);
        assertTrue(repository.list().isEmpty());
        assertFalse(Files.exists(root.resolve("nas/WorldVault/" + disabled.worldId())));
    }

    @Test void confirmedPublishingLeftoverMovesToReplacedAndNextBackupPublishes() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        backup();
        var leftover = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner), 0, SessionRecord.State.PUBLISHING);
        leftover.save(sessions.directory(leftover));
        backup();
        assertTrue(sessions.pending().isEmpty());
        assertEquals(2, repository.latest(setting.worldId()));
        assertEquals(leftover, SessionRecord.load(root.resolve("replaced/published-" + leftover.id())));
    }

    @Test void interruptedCaptureIsRetiredOnlyAfterTheNextSuccessfulBackup() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        var interrupted = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner), 0, SessionRecord.State.PREPARING);
        interrupted.save(sessions.directory(interrupted));
        Files.writeString(sessions.directory(interrupted).resolve("import.wva"), "partial");
        Files.writeString(world.resolve("level.dat"), "next clean save");
        store.failUpload = true;
        assertThrows(IOException.class, this::backup);
        assertTrue(sessions.pending().contains(interrupted));
        store.failUpload = false;
        backup();
        assertEquals(2, repository.latest(setting.worldId()));
        assertTrue(sessions.pending().isEmpty());
        assertEquals("partial", Files.readString(root.resolve("replaced/incomplete-" + interrupted.id() + "/import.wva")));
        assertEquals("next clean save", Files.readString(world.resolve("level.dat")));
    }

    @Test void cloudOnlyDeletionRotatesHistoryAndPreservesPendingWithoutRepublishing() throws Exception {
        var enabled = preferences.toggle("World", "nas", owner, true);
        backup();
        try (var active = sessions.backupWorld(world, new Revision(enabled.worldId(), 2, "World", "1.20.1", 3465, owner))) { }
        var pending = sessions.pending();
        WorldArchive.deleteTree(world);
        var disabled = preferences.toggle("World", "nas", owner, false);
        store.failDelete = true;
        assertThrows(IOException.class, () -> backups.delete(disabled));
        assertEquals(disabled, preferences.find("World", "nas", owner).orElseThrow());
        assertEquals(pending, sessions.pending());
        store.failDelete = false;
        backups.delete(disabled);
        var reset = preferences.find("World", "nas", owner).orElseThrow();
        assertNotEquals(disabled.worldId(), reset.worldId());
        assertFalse(reset.enabled());
        assertEquals(0, reset.revision());
        assertTrue(preferences.hasDirectory("World"));
        assertEquals(pending, sessions.pending());
        assertEquals("local progress", Files.readString(sessions.world(pending.get(0)).resolve("level.dat")));
        assertTrue(repository.list().isEmpty());
        Files.createDirectories(world);
        Files.writeString(world.resolve("level.dat"), "new history");
        preferences.toggle("World", "nas", owner, true);
        backup();
        assertEquals(1, repository.latest(reset.worldId()));
        assertFalse(Files.exists(root.resolve("nas/WorldVault/" + disabled.worldId())));
        assertEquals(pending, sessions.pending());
    }

    @Test void failedCaptureLeavesNoStagingAndReportsAResumedWorldFirst() throws Exception {
        preferences.toggle("World", "nas", owner, true);
        Files.delete(world.resolve("level.dat"));
        var failure = assertThrows(IOException.class, this::backup);
        assertTrue(failure.getMessage().contains("level.dat"));
        var resumed = new IOException("world resumed");
        assertSame(resumed, assertThrows(IOException.class,
                () -> backups.backup("World", world, "World", "1.20.1", 3465, () -> { throw resumed; })));
        assertEquals(1, resumed.getSuppressed().length);
        try (var left = Files.list(root.resolve("cache"))) { assertEquals(0, left.count()); }
        Files.writeString(world.resolve("level.dat"), "back");
        backup();
    }

    @Test void unreadableSessionDoesNotBlockOtherBackups() throws Exception {
        var setting = preferences.toggle("World", "nas", owner, true);
        Path truncated = Files.createDirectories(root.resolve("cache/" + UUID.randomUUID()));
        Files.writeString(truncated.resolve("session.properties"), "format=1\n");
        Path malformed = Files.createDirectories(root.resolve("cache/" + UUID.randomUUID()));
        Files.writeString(malformed.resolve("session.properties"), "name=\\user\n");
        var copied = new SessionRecord(UUID.randomUUID(), "nas", new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner), 0, SessionRecord.State.READY);
        Path copy = root.resolve("cache/safety copy");
        copied.save(copy);
        backup();
        assertEquals(1, repository.latest(setting.worldId()));
        assertTrue(sessions.pending().isEmpty());
        assertEquals(Set.of(truncated, malformed, copy), Set.copyOf(sessions.unreadable()));
        assertTrue(Files.exists(truncated.resolve("session.properties")));
    }

    @Test void publicationBeatsWhileTheLeaseIsHeld() throws Exception {
        preferences.toggle("World", "nas", owner, true);
        int[] beats = {0};
        backups.backup("World", world, "World", "1.20.1", 3465, () -> { }, lease -> {
            assertDoesNotThrow(lease::check);
            beats[0]++;
        });
        assertTrue(beats[0] > 2);
    }
}
