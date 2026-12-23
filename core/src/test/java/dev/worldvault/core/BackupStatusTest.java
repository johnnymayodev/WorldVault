package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.worldvault.core.BackupStatus.Kind.*;

class BackupStatusTest {
    @TempDir Path root;
    final UUID owner = UUID.randomUUID();
    BackupPreferences preferences;
    RevisionRepository repository;
    LocalStore store;
    Path world;
    BackupPreferences.Setting setting;

    @BeforeEach void setup() throws Exception {
        store = new LocalStore(root.resolve("nas"));
        Files.createDirectories(root.resolve("nas/WorldVault"));
        repository = new RevisionRepository(store, new WorldArchive());
        preferences = new BackupPreferences(root.resolve("prefs"));
        setting = preferences.toggle("World", "endpoint", owner, true);
        world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "progress");
    }

    void publish() throws Exception {
        new BackupCoordinator(preferences, repository, new SessionManager(root.resolve("sessions"), "endpoint", repository, new WorldArchive()), "endpoint", owner, root.resolve("replaced"))
                .backup("World", world, "World", "1.20.1", 3465);
        setting = preferences.find("World", "endpoint", owner).orElseThrow();
    }

    BackupStatus.Kind evaluate() {
        return BackupStatus.evaluate(setting, List.of(), repository, () -> new WorldArchive().fingerprint(world), false).kind();
    }

    @Test void absentFolderIsReadOnlyAndAccessFailuresRemainUnknown() throws Exception {
        Path remote = root.resolve("nas/WorldVault/" + setting.worldId());
        assertFalse(Files.exists(remote));
        assertEquals(NO_BACKUP, evaluate());
        assertFalse(Files.exists(remote));
        store.failList = true;
        assertEquals(UNKNOWN, evaluate());
        assertFalse(Files.exists(remote));
        store.failList = false;
        publish();
        store.failList = true;
        assertEquals(UNKNOWN, evaluate());
    }

    @Test void comparesOnlyCompletedUploadFingerprint() throws Exception {
        assertEquals(NO_BACKUP, evaluate());
        publish();
        assertEquals(UP_TO_DATE, evaluate());
        Files.writeString(world.resolve("level.dat"), "new progress");
        assertEquals(OUTDATED, evaluate());
        assertEquals(WORLD_OPEN, BackupStatus.evaluate(setting, List.of(), repository, () -> { fail("Open worlds must not be hashed"); return null; }, true).kind());
    }

    @Test void unknownFingerprintsAndReadFailuresNeverReportUpToDate() throws Exception {
        publish();
        assertEquals(UNKNOWN, BackupStatus.evaluate(setting, List.of(), repository, () -> null, false).kind());
        assertEquals(UNKNOWN, BackupStatus.evaluate(setting, List.of(), repository, () -> { throw new IOException("read failed"); }, false).kind());
        setting = preferences.published(setting, setting.revision(), null);
        assertEquals(UNKNOWN, BackupStatus.evaluate(setting, List.of(), repository, () -> { fail("Unknown baseline must not hash"); return null; }, false).kind());
    }

    @Test void remoteRevisionIsCheckedBeforeHashing() throws Exception {
        var original = setting;
        publish();
        assertEquals(BOTH_CHANGED, BackupStatus.evaluate(original, List.of(), repository, () -> { fail("Unknown baseline must not hash"); return null; }, false).kind());
        preferences.toggle("World", "endpoint", owner, false);
        repository.deleteBackups(setting.worldId());
        assertEquals(MISSING_HISTORY, evaluate());
        Files.writeString(root.resolve("nas/WorldVault/" + setting.worldId()), "invalid store");
        assertEquals(UNKNOWN, evaluate());
    }

    @Test void newerNasDistinguishesCleanDirtyUnknownAndOpenWorlds() throws Exception {
        publish();
        var confirmed = setting;
        publish();
        assertEquals(CLOUD_NEWER, BackupStatus.evaluate(confirmed, List.of(), repository, () -> new WorldArchive().fingerprint(world), false).kind());
        Files.writeString(world.resolve("level.dat"), "offline changes");
        assertEquals(BOTH_CHANGED, BackupStatus.evaluate(confirmed, List.of(), repository, () -> new WorldArchive().fingerprint(world), false).kind());
        assertEquals(BOTH_CHANGED, BackupStatus.evaluate(confirmed, List.of(), repository, () -> null, false).kind());
        var unknown = new BackupPreferences.Setting(confirmed.directory(), confirmed.endpoint(), confirmed.owner(), confirmed.worldId(), true, confirmed.revision());
        assertEquals(BOTH_CHANGED, BackupStatus.evaluate(unknown, List.of(), repository, () -> { fail("Unknown baseline must not hash"); return null; }, false).kind());
        assertEquals(CLOUD_NEWER, BackupStatus.evaluate(confirmed, List.of(), repository, () -> { fail("Open worlds must not hash"); return null; }, true).kind());
    }

    @Test void confirmedPublishingLeftoverDoesNotHideANewerCloudRevision() throws Exception {
        publish();
        var confirmed = setting;
        publish();
        var leftover = new SessionRecord(UUID.randomUUID(), "endpoint",
                new Revision(confirmed.worldId(), confirmed.revision(), "World", "1.20.1", 3465, owner), 0,
                SessionRecord.State.PUBLISHING);
        assertEquals(CLOUD_NEWER, BackupStatus.evaluate(confirmed, List.of(leftover), repository,
                () -> new WorldArchive().fingerprint(world), false).kind());
    }

    @Test void pendingSessionsAreIsolatedAndRecoveryTakesPriority() throws Exception {
        for (var state : SessionRecord.State.values()) {
            Revision revision = new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner);
            var pending = new SessionRecord(UUID.randomUUID(), "endpoint", revision, 0, state);
            var expected = switch (state) {
                case PREPARING -> NO_BACKUP;
                case READY, PUBLISHING -> PENDING_UPLOAD;
                case PLAYING, CONFLICT -> RECOVERY_NEEDED;
            };
            assertEquals(expected,
                    BackupStatus.evaluate(setting, List.of(pending), repository, () -> null, false).kind());
            assertEquals(NO_BACKUP, BackupStatus.evaluate(setting, List.of(new SessionRecord(pending.id(), "other", revision, 0, state)), repository, () -> null, false).kind());
            var otherOwner = new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, UUID.randomUUID());
            assertEquals(NO_BACKUP, BackupStatus.evaluate(setting, List.of(new SessionRecord(pending.id(), "endpoint", otherOwner, 0, state)), repository, () -> null, false).kind());
            var otherWorld = new Revision(UUID.randomUUID(), 1, "World", "1.20.1", 3465, owner);
            assertEquals(NO_BACKUP, BackupStatus.evaluate(setting, List.of(new SessionRecord(pending.id(), "endpoint", otherWorld, 0, state)), repository, () -> null, false).kind());
        }
        var revision = new Revision(setting.worldId(), 1, "World", "1.20.1", 3465, owner);
        assertEquals(RECOVERY_NEEDED, BackupStatus.evaluate(setting, List.of(
                new SessionRecord(UUID.randomUUID(), "endpoint", revision, 0, SessionRecord.State.READY),
                new SessionRecord(UUID.randomUUID(), "endpoint", revision, 0, SessionRecord.State.CONFLICT)), repository, () -> null, false).kind());
    }
}
