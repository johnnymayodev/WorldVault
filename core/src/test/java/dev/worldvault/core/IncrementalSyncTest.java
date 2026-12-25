package dev.worldvault.core;

import org.junit.jupiter.api.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.worldvault.core.SyncCoordinator.Kind.*;
import static dev.worldvault.core.SyncCoordinator.Action.*;

/** Repeats every sync test with format 2 revisions on the NAS, and adds the cases only that format has. */
class IncrementalSyncTest extends SyncCoordinatorTest {
    @Override void publish(Path source, Revision revision) throws Exception {
        Path staged = Files.createTempDirectory(root, "staged-");
        var manifest = stage(source, revision, staged, archive.scan(source));
        try (var lease = repository.lock(revision.worldId())) {
            repository.publish(staged.resolve("manifest"), staged.resolve("objects"), revision.number() - 1, lease, LeaseHeartbeat.NONE, missing -> { });
            repository.prune(revision.worldId(), lease);
        }
        assertEquals(manifest.revision(), repository.inspect(revision.worldId(), revision.number()));
    }

    /** Writes a manifest for the whole world and only the given files' contents. */
    WorldManifest stage(Path source, Revision revision, Path staged, List<WorldManifest.Entry> files) throws IOException {
        var manifest = new WorldManifest(revision, archive.scan(source));
        Path contents = Files.createDirectories(staged.resolve("objects"));
        for (var file : files) if (!file.directory()) Files.copy(source.resolve(file.path()), contents.resolve(file.sha256()), StandardCopyOption.REPLACE_EXISTING);
        try (var out = Files.newOutputStream(staged.resolve("manifest"))) { manifest.write(out); }
        return manifest;
    }

    Path world(String name, Map<String, String> files) throws IOException {
        Path folder = Files.createDirectories(root.resolve(name));
        for (var file : files.entrySet()) {
            Files.createDirectories(folder.resolve(file.getKey()).getParent());
            Files.writeString(folder.resolve(file.getKey()), file.getValue());
        }
        return folder;
    }

    Revision revision(long number) { return new Revision(setting().worldId(), number, "World", "1.20.1", 3465, owner); }
    static String sha(String content) { return HexFormat.of().formatHex(WorldArchive.sha256().digest(content.getBytes())); }
    Path content(String content) { return root.resolve("nas/WorldVault/" + setting().worldId() + "/objects/" + sha(content)); }

    /** The contents downloaded from the NAS since the last call. */
    List<String> downloaded() {
        var contents = store.reads.stream().filter(path -> path.contains("/objects/")).map(path -> path.substring(path.lastIndexOf('/') + 1)).toList();
        store.reads.clear();
        return contents;
    }

    /** Both devices are at revision 1, then another device changes one file of the same size, adds one, and deletes one. */
    String cloudAhead() throws Exception {
        enable();
        world("saves/World", Map.of("region/r.0.0.mca", "kept region", "region/r.0.1.mca", "old region", "region/empty.mca", "", "data/old.dat", "old"));
        publish(world, revision(1));
        preferences.published(setting(), 1, archive.fingerprint(world));
        Path cloud = world("cloud", Map.of("level.dat", "local", "region/r.0.0.mca", "kept region", "region/r.0.1.mca", "new region",
                "region/empty.mca", "", "data/new.dat", "new"));
        publish(cloud, revision(2));
        store.reads.clear();
        return archive.fingerprint(cloud);
    }

    Path original() throws IOException {
        try (var paths = Files.list(root.resolve("replaced"))) {
            return paths.filter(path -> path.getFileName().toString().startsWith("World-")).findFirst().orElseThrow();
        }
    }

    @Test void openingANewerCopyDownloadsOnlyWhatChanged() throws Exception {
        String cloud = cloudAhead(), local = archive.fingerprint(world);
        assertEquals(PLAY, sync().prepareOpen("World", world).kind());
        assertEquals(List.of(sha("new"), sha("new region")), downloaded());
        assertEquals(cloud, archive.fingerprint(world));
        assertEquals(cloud, setting().fingerprint());
        assertEquals(2, setting().revision());
        assertEquals(local, archive.fingerprint(original()), "the original moves aside unchanged");
        assertNoStaging();
    }

    @Test void useCloudReusesFilesThatStillMatch() throws Exception {
        String cloud = cloudAhead();
        Files.writeString(world.resolve("level.dat"), "offline progress");
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
        assertEquals(List.of(), downloaded());
        assertEquals(PLAY, sync().prepareOpen("World", world, USE_CLOUD).kind());
        assertEquals(List.of(sha("new"), sha("local"), sha("new region")), downloaded());
        assertEquals(cloud, archive.fingerprint(world));
        assertEquals("offline progress", Files.readString(original().resolve("level.dat")));
    }

    @Test void aLocalFileThatChangesAfterTheCheckComesFromTheNas() throws Exception {
        String cloud = cloudAhead();
        var sync = changesAfterScan("local".length() + "kept region".length() + "old region".length() + "old".length(), "region/r.0.0.mca", "KEPT region");
        assertEquals(PLAY, sync.prepareOpen("World", world).kind());
        assertEquals(List.of(sha("new"), sha("kept region"), sha("new region")), downloaded());
        assertEquals(cloud, archive.fingerprint(world));
        assertEquals("KEPT region", Files.readString(original().resolve("region/r.0.0.mca")));
    }

    @Test void cloudWorldsDownloadTakesEverythingFromTheNas() throws Exception {
        String cloud = cloudAhead();
        WorldArchive.deleteTree(world);
        assertEquals(world, sync().download(setting().worldId(), world.getParent()));
        assertEquals(List.of(sha("new"), sha("local"), sha("kept region"), sha("new region")), downloaded());
        assertEquals(cloud, archive.fingerprint(world));
        assertEquals(cloud, setting().fingerprint());
    }

    @Test void aMissingOrDamagedNasFileMovesNothingAndOffersTheLocalCopy() throws Exception {
        String cloud = cloudAhead(), local = archive.fingerprint(world);
        var before = setting();
        Path stored = content("new region");
        for (String damage : List.of("NEW region", "new", "new region and more", "")) {
            if (damage.isEmpty()) Files.delete(stored); else Files.writeString(stored, damage);
            for (var action : List.of(CHECK, USE_CLOUD)) {
                var result = sync().prepareOpen("World", world, action);
                assertEquals(CLOUD_FAILED, result.kind());
                assertTrue(result.detail().contains("region/r.0.1.mca"), result.detail());
                assertEquals(local, archive.fingerprint(world));
                assertEquals(before, setting());
                assertFalse(Files.exists(root.resolve("replaced")));
                assertNoStaging();
            }
        }
        Files.writeString(stored, "new region");
        Files.writeString(content("kept region"), "damaged");
        assertEquals(PLAY, sync().prepareOpen("World", world).kind(), "a damaged file that is intact here is not needed");
        assertEquals(cloud, archive.fingerprint(world));
    }

    /** A pending snapshot holding only its changed files: one also on the NAS, one also in the local world, and one of its own. */
    SessionRecord partialSnapshot(SessionRecord.State state) throws IOException {
        Path source = world("snapshot", Map.of("level.dat", "snapshot", "region/r.0.0.mca", "kept region", "region/r.0.1.mca", "old region",
                "region/empty.mca", "", "data/only-here.dat", "local only"));
        Files.writeString(world.resolve("region/r.0.1.mca"), "old region");
        Files.createDirectories(world.resolve("data"));
        Files.writeString(world.resolve("data/only-here.dat"), "local only");
        var record = new SessionRecord(UUID.randomUUID(), "nas", revision(2), 1, state);
        record.save(sessions.directory(record));
        stage(source, record.revision(), sessions.directory(record), archive.scan(source).stream().filter(file -> file.path().equals("level.dat")).toList());
        return record;
    }

    String snapshotFingerprint() throws IOException { return archive.fingerprint(root.resolve("snapshot")); }

    @Test void useCloudPreservesASnapshotAsAWholeWorld() throws Exception { assertPreservedWhole(USE_CLOUD); }
    @Test void keepBothPreservesASnapshotAsAWholeWorld() throws Exception { assertPreservedWhole(KEEP_BOTH); }

    private void assertPreservedWhole(SyncCoordinator.Action action) throws Exception {
        String cloud = cloudAhead();
        var pending = partialSnapshot(SessionRecord.State.CONFLICT);
        assertEquals(DIVERGED, sync().prepareOpen("World", world).kind());
        assertFalse(Files.exists(sessions.world(pending)), "nothing is filled in before the user decides");
        store.reads.clear();
        assertEquals(PLAY, sync().prepareOpen("World", world, action).kind());
        assertEquals(List.of(sha("new"), sha("new region")), downloaded(), "the snapshot is filled in without the NAS when it can be");
        Path kept = root.resolve("replaced/conflict-" + pending.id());
        assertEquals(pending, SessionRecord.load(kept));
        assertEquals(snapshotFingerprint(), archive.fingerprint(kept.resolve("world")));
        assertEquals(cloud, archive.fingerprint(world));
        assertTrue(sessions.pending().isEmpty());
    }

    @Test void aSnapshotIsCompletedFromTheNasAfterTheLocalWorldWasDeleted() throws Exception {
        String cloud = cloudAhead();
        for (var state : List.of(SessionRecord.State.READY, SessionRecord.State.PUBLISHING, SessionRecord.State.CONFLICT)) partialSnapshot(state);
        Files.writeString(content("local only"), "local only");
        Files.createDirectories(sessions.directory(sessions.pending().get(0)).resolve("world.tmp/left-by-a-crash"));
        var pending = sessions.pending();
        WorldArchive.deleteTree(world);
        assertEquals(world, sync().download(setting().worldId(), world.getParent()));
        assertEquals(cloud, archive.fingerprint(world));
        assertEquals(3, pending.size());
        for (var record : pending) {
            Path kept = root.resolve("replaced/restored-" + record.id());
            assertEquals(record, SessionRecord.load(kept));
            assertEquals(snapshotFingerprint(), archive.fingerprint(kept.resolve("world")));
            assertFalse(Files.exists(kept.resolve("world.tmp")));
        }
        assertTrue(sessions.pending().isEmpty());
    }

    @Test void aSnapshotThatCannotBeCompletedIsKeptAsItIsAndBlocksNothing() throws Exception {
        String cloud = cloudAhead();
        var lost = partialSnapshot(SessionRecord.State.CONFLICT);
        var unreadable = partialSnapshot(SessionRecord.State.CONFLICT);
        Files.writeString(sessions.directory(unreadable).resolve("manifest"), "damaged");
        Files.delete(world.resolve("data/only-here.dat"));
        assertEquals(PLAY, sync().prepareOpen("World", world, USE_CLOUD).kind());
        assertEquals(cloud, archive.fingerprint(world));
        assertTrue(sessions.pending().isEmpty());
        for (var record : List.of(lost, unreadable)) {
            Path kept = root.resolve("replaced/conflict-" + record.id());
            assertEquals(record, SessionRecord.load(kept));
            assertEquals("snapshot", Files.readString(kept.resolve("objects/" + sha("snapshot"))));
            try (var files = Files.list(kept)) {
                assertEquals(Set.of("session.properties", "manifest", "objects"), new HashSet<>(files.map(path -> path.getFileName().toString()).toList()));
            }
        }
    }

    @Test void aRolledBackSnapshotStaysPendingAndCompletesTheNextTime() throws Exception {
        cloudAhead();
        var pending = partialSnapshot(SessionRecord.State.CONFLICT);
        String local = archive.fingerprint(world);
        var failing = sync((source, target) -> {
            if (target.getFileName().toString().startsWith("conflict-")) throw new IOException("Conflict move failed");
            Files.move(source, target);
        });
        assertThrows(IOException.class, () -> failing.prepareOpen("World", world, USE_CLOUD));
        assertEquals(local, archive.fingerprint(world));
        assertEquals(List.of(pending), sessions.pending());
        assertTrue(Files.isRegularFile(sessions.directory(pending).resolve("manifest")));
        assertTrue(Files.isRegularFile(sessions.directory(pending).resolve("objects/" + sha("snapshot"))));
        assertEquals(PLAY, sync().prepareOpen("World", world, USE_CLOUD).kind());
        assertEquals(snapshotFingerprint(), archive.fingerprint(root.resolve("replaced/conflict-" + pending.id() + "/world")));
    }
}
