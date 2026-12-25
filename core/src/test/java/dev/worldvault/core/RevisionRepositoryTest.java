package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RevisionRepositoryTest {
    @TempDir Path root;
    LocalStore store;
    RevisionRepository repository;
    WorldArchive archive = new WorldArchive();
    UUID owner = UUID.randomUUID();

    @BeforeEach void setup() throws IOException {
        store = new LocalStore(root.resolve("nas"));
        repository = new RevisionRepository(store, archive);
    }

    @Test void failedUploadRemovesItsTemporaryFile() throws IOException {
        UUID id = UUID.randomUUID();
        Revision revision = new Revision(id, 1, "World", "1.20.1", 3465, owner);
        Path captured = capture(revision);
        try (var lease = repository.lock(id)) {
            store.failUpload = true;
            assertThrows(IOException.class, () -> repository.publish(captured, revision, 0, lease));
        }
        assertNoTemporaryFiles(id, "upload-");
    }

    @Test void failedCheckoutWriteRemovesItsTemporaryFile() throws IOException {
        UUID id = UUID.randomUUID();
        try (var lease = repository.lock(id)) {
            store.failUpload = true;
            assertThrows(IOException.class, () -> repository.writeCheckout(id,
                    new CheckoutMarker(UUID.randomUUID(), "Device", Instant.now(), Instant.now(), 0), lease));
        }
        assertNoTemporaryFiles(id, "checkout-");
    }

    @Test void failedUploadCollisionPreservesTheExistingFile() throws IOException {
        UUID id = UUID.randomUUID();
        Revision revision = new Revision(id, 1, "World", "1.20.1", 3465, owner);
        Path captured = capture(revision);
        OwnershipStore colliding = new OwnershipStore(store, root.resolve("nas"));
        colliding.collideUpload = true;
        var repository = new RevisionRepository(colliding, archive);
        try (var lease = repository.lock(id)) {
            assertThrows(IOException.class, () -> repository.publish(captured, revision, 0, lease));
        }
        assertEquals(1, colliding.reserved.size());
        assertArrayEquals(new byte[]{9, 9}, Files.readAllBytes(root.resolve("nas").resolve(colliding.reserved.get(0))));
    }

    @Test void failedCheckoutCollisionPreservesTheExistingFile() throws IOException {
        UUID id = UUID.randomUUID();
        OwnershipStore colliding = new OwnershipStore(store, root.resolve("nas"));
        colliding.collideUpload = true;
        var repository = new RevisionRepository(colliding, archive);
        try (var lease = repository.lock(id)) {
            assertThrows(IOException.class, () -> repository.writeCheckout(id,
                    new CheckoutMarker(UUID.randomUUID(), "Device", Instant.now(), Instant.now(), 0), lease));
        }
        assertEquals(1, colliding.reserved.size());
        assertArrayEquals(new byte[]{9, 9}, Files.readAllBytes(root.resolve("nas").resolve(colliding.reserved.get(0))));
    }

    @Test void refusedDownloadPreservesTheExistingDestination() throws IOException {
        UUID id = UUID.randomUUID();
        Revision revision = new Revision(id, 1, "World", "1.20.1", 3465, owner);
        Path captured = capture(revision);
        try (var lease = repository.lock(id)) { repository.publish(captured, revision, 0, lease); }
        Path destination = Files.createDirectory(root.resolve("populated"));
        Files.writeString(destination.resolve("important"), "keep");
        try (var lease = repository.lock(id)) {
            assertThrows(IOException.class, () -> repository.downloadWorld(id, 1, destination, lease));
        }
        assertEquals("keep", Files.readString(destination.resolve("important")));
    }

    @Test void failedRemoteReadPreservesTheExistingDestination() throws IOException {
        UUID id = UUID.randomUUID();
        OwnershipStore failing = new OwnershipStore(store, root.resolve("nas"));
        failing.failRead = true;
        var repository = new RevisionRepository(failing, archive);
        Path destination = Files.createDirectory(root.resolve("read-populated"));
        Files.writeString(destination.resolve("important"), "keep");
        try (var lease = repository.lock(id)) {
            assertThrows(IOException.class, () -> repository.downloadWorld(id, 1, destination, lease));
        }
        assertEquals("keep", Files.readString(destination.resolve("important")));
    }

    @Test void successfulPublishLeavesOnlyTheFinalArchive() throws IOException {
        UUID id = UUID.randomUUID();
        Revision revision = new Revision(id, 1, "World", "1.20.1", 3465, owner);
        Path captured = capture(revision);
        try (var lease = repository.lock(id)) { repository.publish(captured, revision, 0, lease); }
        assertNoTemporaryFiles(id, "upload-");
        assertTrue(store.list("WorldVault/" + id).contains("00000000000000000001.wva"));
    }

    @Test void checkoutRenameIsRetriedAndLeftoversAreSwept() throws IOException {
        UUID id = UUID.randomUUID();
        var first = new CheckoutMarker(UUID.randomUUID(), "Device", Instant.EPOCH, Instant.EPOCH, 0);
        var second = new CheckoutMarker(first.device(), "Device", Instant.EPOCH, Instant.EPOCH.plusSeconds(60), 0);
        try (var lease = repository.lock(id)) {
            Files.writeString(root.resolve("nas/WorldVault/" + id + "/checkout-" + UUID.randomUUID() + ".tmp"), "stray");
            repository.writeCheckout(id, first, lease);
            store.failRenames = 1;
            repository.writeCheckout(id, second, lease);
            assertEquals(second, repository.readCheckout(id, lease));
            store.uncertainRename = true;
            repository.writeCheckout(id, first, lease);
            assertEquals(first, repository.readCheckout(id, lease));
            store.failRenames = 2;
            assertThrows(IOException.class, () -> repository.writeCheckout(id, second, lease));
        }
        assertNoTemporaryFiles(id, "checkout-");
    }

    private Path capture(Revision revision) throws IOException {
        Path world = Files.createDirectories(root.resolve("world-" + revision.number()));
        Files.writeString(world.resolve("level.dat"), "content " + revision.number());
        Path captured = root.resolve("captured-" + revision.number() + ".wva");
        try (OutputStream output = Files.newOutputStream(captured)) { archive.capture(world, revision, output); }
        return captured;
    }

    private void assertNoTemporaryFiles(UUID id, String prefix) throws IOException {
        assertTrue(store.list("WorldVault/" + id).stream().noneMatch(name -> name.startsWith(prefix)));
    }

    private static final class OwnershipStore implements VaultStore {
        private final VaultStore delegate;
        private final Path nas;
        final List<String> reserved = new ArrayList<>();
        boolean collideUpload;
        boolean failRead;

        OwnershipStore(VaultStore delegate, Path nas) { this.delegate = delegate; this.nas = nas; }

        public List<String> list(String directory) throws IOException { return delegate.list(directory); }
        public Map<String, Long> sizes(String directory) throws IOException { return delegate.sizes(directory); }
        public void mkdirs(String directory) throws IOException { delegate.mkdirs(directory); }
        public InputStream read(String path) throws IOException {
            if (failRead) throw new IOException("Read failed");
            return delegate.read(path);
        }
        public Upload upload(String path) throws IOException {
            if (!collideUpload) return delegate.upload(path);
            Path target = nas.resolve(path);
            Files.createDirectories(target.getParent());
            Files.write(target, new byte[]{9, 9});
            reserved.add(path);
            throw new IOException("File already exists");
        }
        public void rename(String source, String target) throws IOException { delegate.rename(source, target); }
        public void delete(String path) throws IOException { delegate.delete(path); }
        public void deleteDirectory(String directory) throws IOException { delegate.deleteDirectory(directory); }
        public Lease acquire(String path) throws IOException { return delegate.acquire(path); }
        public void close() throws IOException { delegate.close(); }
    }
}
