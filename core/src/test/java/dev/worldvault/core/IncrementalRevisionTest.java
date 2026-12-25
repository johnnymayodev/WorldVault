package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import dev.worldvault.core.MemoryStore.Fault;
import static org.junit.jupiter.api.Assertions.*;

/** Publishing, cleaning up, and deleting format 2 revisions on the NAS. */
class IncrementalRevisionTest {
    static final UUID ID = UUID.randomUUID();
    static final UUID OWNER = UUID.randomUUID();
    static final String FOLDER = "WorldVault/" + ID;
    static final String OBJECTS = FOLDER + "/objects/";
    static final String KEPT = "k".repeat(150_000);
    @TempDir Path root;
    final WorldArchive archive = new WorldArchive();

    record Staged(Path manifest, Path contents, WorldManifest world) {
        long number() { return world.revision().number(); }
        long manifestSize() throws IOException { return Files.size(manifest); }
    }

    static Revision revision(long number) { return new Revision(ID, number, "World", "1.20.1", 3465, OWNER); }

    /** A staged world. The contents folder holds only what is not in one of the earlier revisions. */
    Staged stage(long number, Map<String, String> files, Staged... earlier) throws IOException {
        Path folder = Files.createTempDirectory(root, "revision-" + number + "-");
        Path source = Files.createDirectory(folder.resolve("world"));
        for (var file : files.entrySet()) {
            Path target = source.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
        }
        var world = new WorldManifest(revision(number), archive.scan(source));
        Path contents = Files.createDirectory(folder.resolve("contents"));
        for (var entry : world.entries()) {
            if (entry.directory() || entry.size() == 0) continue;
            if (Arrays.stream(earlier).anyMatch(e -> e.world.contents().containsKey(entry.sha256()))) continue;
            Files.copy(source.resolve(entry.path()), contents.resolve(entry.sha256()), StandardCopyOption.REPLACE_EXISTING);
        }
        Path manifest = folder.resolve("manifest");
        try (var out = Files.newOutputStream(manifest)) { world.write(out); }
        return new Staged(manifest, contents, world);
    }

    Staged first() throws IOException {
        return stage(1, Map.of("level.dat", "level 1", "region/r.0.0.mca", KEPT, "region/r.0.1.mca", "old region", "region/empty.mca", ""));
    }

    /** Changes two files, keeps one, and adds the same new content twice. */
    Staged second(Staged first) throws IOException {
        return stage(2, Map.of("level.dat", "level 2", "region/r.0.0.mca", KEPT, "region/r.0.1.mca", "new region",
                "region/empty.mca", "", "data/a.dat", "same", "data/b.dat", "same"), first);
    }

    static void publish(VaultStore nas, Staged staged) throws IOException {
        var repository = new RevisionRepository(nas, new WorldArchive());
        try (var lease = repository.lock(ID)) {
            repository.publish(staged.manifest, staged.contents, staged.number() - 1, lease, LeaseHeartbeat.NONE, missing -> { });
        }
    }

    static void prune(VaultStore nas) throws IOException {
        var repository = new RevisionRepository(nas, new WorldArchive());
        try (var lease = repository.lock(ID)) { repository.prune(ID, lease); }
    }

    static String path(long number) { return FOLDER + String.format("/%020d.wva", number); }
    static List<Long> revisions(MemoryStore nas) {
        return nas.files.keySet().stream().filter(name -> name.endsWith(".wva")).map(name -> Long.parseLong(name.substring(name.length() - 24, name.length() - 4))).toList();
    }

    static String sha(byte[] data) { return HexFormat.of().formatHex(WorldArchive.sha256().digest(data)); }

    /** The revision is readable and every content it names is stored intact. */
    static void assertComplete(MemoryStore nas, long number) throws IOException {
        var world = WorldManifest.read(new ByteArrayInputStream(nas.files.get(path(number))));
        assertEquals(number, world.revision().number());
        for (String hash : world.contents().keySet()) {
            assertTrue(nas.files.containsKey(OBJECTS + hash), "revision " + number + " lost a content");
            assertEquals(hash, sha(nas.files.get(OBJECTS + hash)));
        }
    }

    static Set<String> objects(MemoryStore nas) {
        Set<String> names = new TreeSet<>();
        for (String name : nas.files.keySet()) if (name.startsWith(OBJECTS)) names.add(name.substring(OBJECTS.length()));
        return names;
    }

    static Set<String> contents(Staged... revisions) {
        Set<String> names = new TreeSet<>();
        for (Staged revision : revisions) names.addAll(revision.world.contents().keySet());
        return names;
    }

    @Test void sendsOnlyWhatChanged() throws IOException {
        var nas = new MemoryStore();
        Staged first = first(), second = second(first);
        publish(nas, first);
        assertEquals("level 1".length() + KEPT.length() + "old region".length() + first.manifestSize(), nas.sent);
        nas.sent = 0;
        publish(nas, second);
        assertEquals("level 2".length() + "new region".length() + "same".length() + second.manifestSize(), nas.sent);
        assertComplete(nas, 1);
        assertComplete(nas, 2);
        assertEquals(contents(first, second), objects(nas));
        nas.sent = 0;
        publish(nas, second);
        assertEquals(0, nas.sent, "an already published revision is not sent again");
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void anyFailedRequestKeepsThePreviousRevisionAndTheRetryReusesFinishedFiles(Fault fault) throws IOException {
        Staged first = first(), second = second(first);
        var counting = new MemoryStore();
        publish(counting, first);
        counting.requests = 0;
        publish(counting, second);
        int total = counting.requests;
        assertTrue(total > 40, "expected a request for every step");
        int failures = 0;
        int lostRenames = 0;
        for (int request = 1; request <= total; request++) {
            var nas = new MemoryStore();
            publish(nas, first);
            nas.fail(fault, request);
            boolean reported = false;
            try { publish(nas, second); }
            catch (IOException e) { reported = true; failures++; }
            assertFalse(nas.renamedUnchecked, "renamed without checking the lease, fault at request " + request);
            boolean lostRename = nas.renameReplyLost;
            nas.recover();

            boolean committed = revisions(nas).contains(2L);
            assertTrue(reported || committed, "success reported without a revision at request " + request);
            if (lostRename) { assertFalse(reported, "a rename that worked was reported as a failure"); lostRenames++; }
            assertComplete(nas, 1);
            if (committed) assertComplete(nas, 2);
            for (String name : objects(nas)) if (name.length() == 64) assertEquals(name, sha(nas.files.get(OBJECTS + name)), "unverified content got its final name");

            long expected = committed ? 0 : second.manifestSize();
            if (!committed) for (var content : second.world.contents().entrySet()) if (!objects(nas).contains(content.getKey())) expected += content.getValue();
            nas.sent = 0;
            publish(nas, second);
            assertEquals(expected, nas.sent, "retry after request " + request);
            assertComplete(nas, 1);
            assertComplete(nas, 2);
            prune(nas);
            assertEquals(contents(first, second), objects(nas));
        }
        // A lost reply to a cleanup or to a check that is repeated is not a failure.
        assertTrue(failures > total / 4, "faults were not injected");
        assertEquals(fault == Fault.REPLY_LOST ? contents(second).size() : 0, lostRenames, "one rename per new content and one for the manifest");
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void aDownloadIsCompleteOrLeavesNothing(Fault fault) throws IOException {
        Staged first = first(), second = second(first);
        Path local = first.manifest.resolveSibling("world");
        Path target = root.resolve("download");
        int ignored = 0;
        for (int request = 1; ; request++) {
            var nas = new MemoryStore();
            publish(nas, first);
            publish(nas, second);
            var repository = new RevisionRepository(nas, archive);
            nas.fail(fault, request);
            boolean failed = false;
            try (var lease = repository.lock(ID)) {
                var result = repository.downloadWorld(ID, 2, target, List.of(file -> local.resolve(file.path())), lease);
                assertEquals(new WorldArchive.Extracted(revision(2), second.world.fingerprint(), second.world.entries()), result);
            } catch (IOException e) { failed = true; }
            boolean finished = nas.requests < request;
            if (failed) assertFalse(Files.exists(target), "left a partial world after request " + request);
            else { assertEquals(second.world.fingerprint(), archive.fingerprint(target)); WorldArchive.deleteTree(target); }
            if (finished) {
                assertFalse(failed);
                assertTrue(request > 15);
                // Java ignores one failed read: the one looking for more data after a complete, checksummed manifest.
                assertTrue(ignored <= (fault == Fault.REFUSED || fault == Fault.REPLY_LOST ? 1 : 0), ignored + " failures were ignored");
                return;
            }
            if (!failed) ignored++;
        }
    }

    @Test void aRevisionStoredUnderAnotherNumberIsNotDownloaded() throws IOException {
        var nas = new MemoryStore();
        var repository = new RevisionRepository(nas, archive);
        Staged first = first();
        publishFull(repository, first.manifest.resolveSibling("world"), 1);
        nas.files.put(path(2), nas.files.get(path(1)));
        publish(nas, stage(3, Map.of("level.dat", "level 3")));
        nas.files.put(path(4), nas.files.get(path(3)));
        Path target = root.resolve("download");
        try (var lease = repository.lock(ID)) {
            for (long wrong : List.of(2L, 4L)) {
                assertThrows(IOException.class, () -> repository.downloadWorld(ID, wrong, target, lease));
                assertFalse(Files.exists(target));
            }
        }
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void anyFailedRequestWhilePruningKeepsTheLatestTwo(Fault fault) throws IOException {
        Staged first = first(), second = second(first);
        Staged third = stage(3, Map.of("level.dat", "level 3", "region/r.0.0.mca", KEPT), first, second);
        var before = new MemoryStore();
        for (Staged revision : List.of(first, second, third)) publish(before, revision);
        before.files.put(OBJECTS + "upload-" + UUID.randomUUID() + ".tmp", new byte[] {1});
        for (int request = 1; ; request++) {
            var nas = new MemoryStore();
            nas.files.putAll(before.files);
            nas.folders.addAll(before.folders);
            nas.fail(fault, request);
            try { prune(nas); } catch (IOException ignored) { }
            boolean finished = nas.requests < request;
            nas.recover();
            assertComplete(nas, 2);
            assertComplete(nas, 3);
            prune(nas);
            assertEquals(List.of(2L, 3L), revisions(nas));
            assertEquals(contents(second, third), objects(nas));
            if (finished) { assertTrue(request > 10); return; }
        }
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void anInterruptedDeleteNeverBreaksARemainingRevisionAndCanBeRetried(Fault fault) throws IOException {
        Staged first = first(), second = second(first);
        var before = new MemoryStore();
        publish(before, first);
        publish(before, second);
        before.files.put(OBJECTS + "upload-" + UUID.randomUUID() + ".tmp", new byte[] {1});
        before.files.put(OBJECTS + "0".repeat(64) + ".damaged", new byte[] {1});
        before.files.put(FOLDER + "/upload-" + UUID.randomUUID() + ".tmp", new byte[] {1});
        before.files.put(FOLDER + "/checkout.properties", new byte[] {1});
        for (int request = 1; ; request++) {
            var nas = new MemoryStore();
            nas.files.putAll(before.files);
            nas.folders.addAll(before.folders);
            nas.fail(fault, request);
            var repository = new RevisionRepository(nas, archive);
            try { repository.deleteBackups(ID); } catch (IOException ignored) { }
            boolean finished = nas.requests < request;
            nas.recover();
            for (long number : revisions(nas)) assertComplete(nas, number);
            repository.deleteBackups(ID);
            assertTrue(nas.files.isEmpty());
            assertEquals(Set.of("WorldVault"), nas.folders);
            if (finished) { assertTrue(request > 20); return; }
        }
    }

    @Test void unrecognizedFilesBlockFolderRemovalAndAreKept() throws IOException {
        var nas = new MemoryStore();
        publish(nas, first());
        nas.files.put(OBJECTS + "notes.txt", new byte[] {1});
        var repository = new RevisionRepository(nas, archive);
        assertThrows(IOException.class, () -> repository.deleteBackups(ID));
        assertEquals(Set.of("notes.txt"), objects(nas));
        nas.files.remove(OBJECTS + "notes.txt");
        repository.deleteBackups(ID);
        assertTrue(nas.files.isEmpty());
    }

    @Test void pruningDeletesNoContentWhileARetainedRevisionIsUnreadable() throws IOException {
        Staged first = first(), second = second(first);
        Staged third = stage(3, Map.of("level.dat", "level 3", "region/r.0.0.mca", KEPT), first, second);
        for (byte[] damage : List.of(new byte[0], new byte[] {1, 2, 3}, Arrays.copyOf(Files.readAllBytes(second.manifest), 60))) {
            var nas = new MemoryStore();
            for (Staged revision : List.of(first, second, third)) publish(nas, revision);
            nas.files.put(path(2), damage);
            Set<String> before = objects(nas);
            assertThrows(IOException.class, () -> prune(nas));
            assertEquals(before, objects(nas));
        }
        var nas = new MemoryStore();
        for (Staged revision : List.of(first, second, third)) publish(nas, revision);
        nas.files.put(path(2), nas.files.get(path(3)));
        Set<String> before = objects(nas);
        assertThrows(IOException.class, () -> prune(nas), "a manifest under the wrong number is not trusted");
        assertEquals(before, objects(nas));
    }

    @Test void formatOneRevisionsWorkBesideIncrementalOnes() throws IOException {
        var nas = new MemoryStore();
        Path world = Files.createDirectory(root.resolve("full"));
        Files.writeString(world.resolve("level.dat"), "full");
        var repository = new RevisionRepository(nas, archive);
        for (long number = 1; number <= 2; number++) publishFull(repository, world, number);
        Staged third = stage(3, Map.of("level.dat", "level 3"));
        publish(nas, third);
        prune(nas);
        assertEquals(List.of(2L, 3L), revisions(nas));
        assertEquals(contents(third), objects(nas));
        assertEquals(revision(3), repository.catalog().get(0).revision());
        // An older device takes over and pushes the incremental revision out.
        publishFull(repository, world, 4);
        prune(nas);
        assertEquals(contents(third), objects(nas));
        publishFull(repository, world, 5);
        prune(nas);
        assertEquals(List.of(4L, 5L), revisions(nas));
        assertEquals(Set.of(), objects(nas));
    }

    private void publishFull(RevisionRepository repository, Path world, long number) throws IOException {
        Path captured = root.resolve("full-" + number);
        try (var out = Files.newOutputStream(captured)) { archive.capture(world, revision(number), out); }
        try (var lease = repository.lock(ID)) { repository.publish(captured, revision(number), number - 1, lease); }
    }

    @Test void aWrongSizedContentIsReplaced() throws IOException {
        Staged first = first();
        String hash = sha(KEPT.getBytes());
        for (boolean alreadyDamaged : List.of(false, true)) {
            var nas = new MemoryStore();
            publish(nas, first);
            nas.files.put(OBJECTS + hash, new byte[] {1, 2, 3});
            if (alreadyDamaged) nas.files.put(OBJECTS + hash + ".damaged", new byte[] {9});
            prune(nas);
            assertEquals(alreadyDamaged, objects(nas).contains(hash + ".damaged"), "kept until a good copy exists");
            Staged second = stage(2, Map.of("level.dat", "level 1", "region/r.0.0.mca", KEPT));
            publish(nas, second);
            assertComplete(nas, 1);
            assertComplete(nas, 2);
            assertArrayEquals(new byte[] {1, 2, 3}, nas.files.get(OBJECTS + hash + ".damaged"));
            prune(nas);
            assertEquals(contents(first), objects(nas));
        }
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void replacingAWrongSizedContentSurvivesAnyFailedRequest(Fault fault) throws IOException {
        Staged first = first();
        Staged second = stage(2, Map.of("level.dat", "level 2", "region/r.0.0.mca", KEPT));
        String hash = sha(KEPT.getBytes());
        var before = new MemoryStore();
        publish(before, first);
        before.files.put(OBJECTS + hash, new byte[] {1, 2, 3});
        before.files.put(OBJECTS + hash + ".damaged", new byte[] {9});
        for (int request = 1; ; request++) {
            var nas = new MemoryStore();
            nas.files.putAll(before.files);
            nas.folders.addAll(before.folders);
            nas.fail(fault, request);
            try { publish(nas, second); } catch (IOException ignored) { }
            boolean finished = nas.requests < request;
            nas.recover();
            publish(nas, second);
            assertComplete(nas, 1);
            assertComplete(nas, 2);
            prune(nas);
            assertEquals(contents(first, second), objects(nas));
            if (finished) { assertTrue(request > 30); return; }
        }
    }

    @Test void aConflictUploadsNothing() throws IOException {
        var nas = new MemoryStore();
        Staged first = first(), second = second(first);
        publish(nas, first);
        publish(nas, second);
        nas.sent = 0;
        Staged other = stage(2, Map.of("level.dat", "another device"));
        assertThrows(RevisionRepository.ConflictException.class, () -> publish(nas, other));
        assertEquals(0, nas.sent);
        assertComplete(nas, 2);
    }

    @Test void aRevisionThatAppearsDuringTheUploadIsNotOverwritten() throws IOException {
        var nas = new MemoryStore();
        Staged first = first(), second = second(first);
        publish(nas, first);
        nas.sent = 0;
        var repository = new RevisionRepository(nas, archive);
        byte[] foreign = {1};
        try (var lease = repository.lock(ID)) {
            assertThrows(RevisionRepository.ConflictException.class, () -> repository.publish(second.manifest, second.contents, 1, lease,
                    held -> { if (nas.sent > 0) nas.files.putIfAbsent(path(2), foreign); }, missing -> { }));
        }
        assertSame(foreign, nas.files.get(path(2)));
    }

    @Test void aContentThatDisappearsStopsTheCommit() throws IOException {
        var nas = new MemoryStore();
        Staged first = first();
        String lost = sha("level 1".getBytes());
        var repository = new RevisionRepository(nas, archive);
        try (var lease = repository.lock(ID)) {
            assertThrows(IOException.class, () -> repository.publish(first.manifest, first.contents, 0, lease,
                    held -> nas.files.remove(OBJECTS + lost), missing -> { }));
        }
        assertEquals(List.of(), revisions(nas));
        publish(nas, first);
        assertComplete(nas, 1);
    }

    @Test void damagedTransfersAndLocalCopiesAreNeverStored() throws IOException {
        var nas = new MemoryStore();
        Staged first = first();
        nas.corruptUploads = true;
        assertThrows(IOException.class, () -> publish(nas, first));
        assertEquals(Set.of(), objects(nas));
        nas.corruptUploads = false;
        Path local = first.contents.resolve(sha("level 1".getBytes()));
        Files.writeString(local, "LEVEL 1");
        assertThrows(IOException.class, () -> publish(nas, first));
        assertFalse(objects(nas).contains(local.getFileName().toString()));
        nas.sent = 0;
        Files.writeString(local, "short");
        assertThrows(IOException.class, () -> publish(nas, first));
        Files.delete(local);
        assertThrows(IOException.class, () -> publish(nas, first));
        assertEquals(0, nas.sent, "an incomplete local copy is noticed before uploading");
        assertEquals(List.of(), revisions(nas));
    }

    @Test void progressOnlyGrowsAndTheHeartbeatCoversUploadsAndChecks() throws IOException {
        var nas = new MemoryStore();
        Staged first = first();
        List<Long> totals = new ArrayList<>();
        var repository = new RevisionRepository(nas, archive, (phase, bytes) -> { assertEquals("upload", phase); totals.add(bytes); });
        int[] beats = {0};
        try (var lease = repository.lock(ID)) { repository.publish(first.manifest, first.contents, 0, lease, held -> beats[0]++, missing -> { }); }
        assertEquals(totals.stream().sorted().toList(), totals);
        assertEquals(nas.sent, totals.get(totals.size() - 1));
        // Every content and the manifest is sent and read back at least once.
        assertTrue(beats[0] >= 2 * (contents(first).size() + 1));
    }
}
