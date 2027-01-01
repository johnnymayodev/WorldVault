package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SessionManagerTest {
    @TempDir Path root;
    LocalStore store;
    RevisionRepository repository;
    SessionManager manager;
    UUID owner = UUID.randomUUID();

    @BeforeEach void setup() throws IOException {
        store = new LocalStore(root.resolve("nas"));
        repository = new RevisionRepository(store, new WorldArchive());
        manager = manager("cache");
    }

    SessionManager manager(String directory) throws IOException {
        return new SessionManager(root.resolve(directory), "test-endpoint", repository, new WorldArchive());
    }

    /** A session as 0.1.1 left it, holding the whole world of a first revision. */
    SessionManager.Active legacy(SessionRecord.State state) throws IOException {
        var record = new SessionRecord(UUID.randomUUID(), "test-endpoint", new Revision(UUID.randomUUID(), 1, "World", "1.20.1", 3465, owner), 0, state);
        record.save(manager.directory(record));
        Files.createDirectories(manager.world(record));
        Files.writeString(manager.world(record).resolve("level.dat"), "saved level");
        return manager.recover(record, "1.20.1", 3465, owner, null);
    }

    Revision publishFirst() throws IOException {
        try (var active = legacy(SessionRecord.State.READY)) { active.publish(); }
        return repository.list().get(0);
    }

    Path download(Revision remote) throws IOException {
        Path downloaded = root.resolve("download-" + UUID.randomUUID());
        try (var lease = repository.lock(remote.worldId())) { repository.download(remote.worldId(), remote.number(), downloaded, lease); }
        return downloaded;
    }

    SessionManager.Active open(SessionManager target, Revision remote) throws IOException { return open(target, remote, "saved level"); }

    /** Downloads a revision, plays it until it has the given level, and stages the result. */
    SessionManager.Active open(SessionManager target, Revision remote, String level) throws IOException {
        Path downloaded = download(remote);
        Files.writeString(downloaded.resolve("level.dat"), level);
        return target.backupWorld(downloaded, remote.next());
    }

    @Test void anotherDeviceCanOpenPublishedWorld() throws IOException {
        Revision remote = publishFirst();
        try (var active = open(manager("other-device"), remote)) {
            assertEquals(1, active.record().base());
            active.publish();
        }
        assertEquals("saved level", Files.readString(download(remote.next()).resolve("level.dat")));
        assertTrue(manager.pending().isEmpty());
    }

    @Test void uploadFailurePreservesLastRevisionAndLocalProgress() throws IOException {
        Revision remote = publishFirst();
        try (var active = open(manager, remote, "new progress")) {
            store.failUpload = true;
            assertThrows(IOException.class, active::publish);
        }
        assertEquals(1, repository.latest(remote.worldId()));
        SessionManager restarted = manager("cache");
        assertEquals(1, restarted.pending().size());
        store.failUpload = false;
        try (var recovered = restarted.recover(restarted.pending().get(0), "1.20.1", 3465, owner, null)) {
            recovered.publish();
        }
        assertEquals("new progress", Files.readString(download(remote.next()).resolve("level.dat")));
        assertEquals(2, repository.latest(remote.worldId()));
        assertTrue(restarted.pending().isEmpty());
    }

    @Test void lockLossCannotBeReusedAfterConnectionReturns() throws IOException {
        try (var active = legacy(SessionRecord.State.READY)) {
            store.loseLease = true;
            assertThrows(IOException.class, active::publish);
            store.loseLease = false;
            assertThrows(IOException.class, active::publish);
            assertTrue(repository.list().isEmpty());
            assertTrue(Files.exists(active.world().resolve("level.dat")));
        }
    }

    @Test void aSessionThatCrashedIn011IsNotPublished() throws IOException {
        try (var crashed = legacy(SessionRecord.State.PLAYING)) { assertThrows(IOException.class, crashed::publish); }
        assertTrue(repository.list().isEmpty());
        assertEquals(1, manager.pending().size());
    }

    @Test void staleRevisionBecomesConflictAndKeepsAWholeWorld() throws IOException {
        Revision remote = publishFirst();
        try (var active = open(manager, remote, "this device")) { }
        SessionManager other = manager("other");
        try (var active = open(other, remote, "other device progress")) { active.publish(); }
        try (var recovered = manager.recover(manager.pending().get(0), "1.20.1", 3465, owner, null)) {
            assertThrows(RevisionRepository.ConflictException.class, recovered::publish);
            assertEquals(SessionRecord.State.CONFLICT, recovered.record().state());
            assertEquals("this device", Files.readString(recovered.world().resolve("level.dat")), "a conflict keeps a whole world");
        }
        assertEquals(2, repository.latest(remote.worldId()));
        assertEquals(1, manager.pending().size());
    }

    @Test void renameWithLostResponseIsRecognized() throws IOException {
        store.uncertainRename = true;
        publishFirst();
        assertEquals(1, repository.list().size());
        assertTrue(manager.pending().isEmpty());
    }

    @Test void wrongGameVersionOrAccountIsBlocked() throws IOException {
        Revision remote = publishFirst();
        assertThrows(IOException.class, () -> SessionManager.compatible(remote, "1.21.1", 3955, owner));
        assertThrows(IOException.class, () -> SessionManager.compatible(remote, "1.20.1", 3465, UUID.randomUUID()));
        SessionManager.compatible(remote, "1.20.1", 3465, owner);
    }

    @Test void pruningKeepsTwoCompleteRevisions() throws IOException {
        Revision remote = publishFirst();
        for (int i = 0; i < 3; i++) {
            try (var active = open(manager, remote)) { active.publish(); }
            remote = repository.list().get(0);
        }
        try (var lease = repository.lock(remote.worldId())) { repository.prune(remote.worldId(), lease); }
        assertEquals(List.of(4L, 3L), repository.numbers(remote.worldId()));
    }

    @Test void damagedLatestRevisionDoesNotHideOtherWorldsOrPreviousRevision() throws IOException {
        Revision first = publishFirst();
        try (var active = open(manager, first)) { active.publish(); }
        Path finalArchive = root.resolve("nas/WorldVault/" + first.worldId() + "/00000000000000000002.wva");
        Files.writeString(finalArchive, "damaged");
        publishFirst();
        var catalog = repository.catalog();
        assertEquals(2, catalog.size());
        var damaged = catalog.stream().filter(RevisionRepository.WorldEntry::damaged).findFirst().orElseThrow();
        assertEquals(2, damaged.latest());
        assertEquals(1, damaged.revision().number());
        try (var lease = repository.lock(first.worldId())) {
            repository.download(first.worldId(), 1, root.resolve("previous"), lease);
        }
        assertEquals("saved level", Files.readString(root.resolve("previous/level.dat")));
    }

    @Test void cleanupFailureStillReportsSuccessAndRemovesPendingRecord() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        var active = legacy(SessionRecord.State.READY);
        Path blocked = Files.createDirectories(active.world().resolve("blocked"));
        Files.writeString(blocked.resolve("file"), "x");
        var permissions = Files.getPosixFilePermissions(blocked);
        Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try { active.publish(); }
        finally { Files.setPosixFilePermissions(blocked, permissions); }
        assertEquals(1, repository.latest(active.record().revision().worldId()));
        assertTrue(manager.pending().isEmpty());
    }

    @Test void recordDeletionFailureLeavesStagedWorldIntact() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        var active = legacy(SessionRecord.State.READY);
        Path directory = manager.directory(active.record());
        var permissions = Files.getPosixFilePermissions(directory);
        try {
            active.publish(() -> Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x")));
        } finally {
            Files.setPosixFilePermissions(directory, permissions);
        }
        assertEquals(1, repository.latest(active.record().revision().worldId()));
        assertTrue(Files.isRegularFile(directory.resolve("session.properties")));
        assertTrue(Files.isRegularFile(directory.resolve("world/level.dat")));
    }

    @Test void recordsKeepTheirFormatAndUnknownFormatsAreLeftAlone() throws IOException {
        var revision = new Revision(UUID.randomUUID(), 1, "World", "1.20.1", 3465, owner);
        for (int format : List.of(1, 2)) {
            var record = new SessionRecord(UUID.randomUUID(), "test-endpoint", revision, 0, SessionRecord.State.READY, format);
            record.save(manager.directory(record));
            assertEquals(record, SessionRecord.load(manager.directory(record)));
            assertEquals(format, record.withState(SessionRecord.State.CONFLICT).format());
        }
        Path newer = manager.directory(manager.pending().get(0));
        String saved = Files.readString(newer.resolve("session.properties"));
        for (String format : List.of("format=3", "format=0", "format=", "other=2")) {
            Files.writeString(newer.resolve("session.properties"), saved.replaceAll("format=[12]", format));
            assertEquals(1, manager.pending().size());
            assertEquals(List.of(newer), manager.unreadable());
        }
    }
}
