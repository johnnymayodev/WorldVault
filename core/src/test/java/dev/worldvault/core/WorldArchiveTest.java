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
