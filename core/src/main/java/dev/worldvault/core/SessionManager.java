package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class SessionManager {
    private static final System.Logger LOGGER = System.getLogger("WorldVault.SessionManager");
    private static final String MANIFEST = "manifest";
    private static final String CONTENTS = "objects";
    private static final Set<Path> REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Path cache;
    private final String endpoint;
    private final RevisionRepository repository;
    private final WorldArchive archive;
    private final Scanner scanner;

    /** Lists a world for a new snapshot. */
    @FunctionalInterface public interface Scanner { List<WorldManifest.Entry> scan(WorldArchive archive, Path world) throws IOException; }

    public SessionManager(Path cache, String endpoint, RevisionRepository repository, WorldArchive archive) throws IOException {
        this(cache, endpoint, repository, archive, WorldArchive::scan);
    }

    public SessionManager(Path cache, String endpoint, RevisionRepository repository, WorldArchive archive, Scanner scanner) throws IOException {
        this.cache = cache.toAbsolutePath().normalize();
        this.endpoint = Objects.requireNonNull(endpoint);
        this.repository = repository;
        this.archive = archive;
        this.scanner = scanner;
        Files.createDirectories(this.cache);
    }

    /** Readable records for this endpoint. Unreadable ones are left on disk and listed by {@link #unreadable()}. */
    public List<SessionRecord> pending() throws IOException { return scan(new ArrayList<>()); }

    public List<Path> unreadable() throws IOException {
        List<Path> unreadable = new ArrayList<>();
        scan(unreadable);
        return List.copyOf(unreadable);
    }

    private List<SessionRecord> scan(List<Path> unreadable) throws IOException {
        List<SessionRecord> records = new ArrayList<>();
        try (var paths = Files.list(cache)) {
            for (Path directory : paths.filter(Files::isDirectory).toList()) {
                if (Files.exists(directory.resolve("session.properties"))) {
                    try {
                        SessionRecord record = SessionRecord.load(directory);
                        if (!directory.getFileName().toString().equals(record.id().toString())) throw new IOException("Session ID mismatch");
                        if (record.endpoint().equals(endpoint)) records.add(record);
                    } catch (IOException e) {
                        unreadable.add(directory);
                        if (REPORTED.add(directory)) LOGGER.log(System.Logger.Level.WARNING, "WorldVault skipped an unreadable session record in " + directory, e);
                    }
                }
            }
        }
        return List.copyOf(records);
    }

    public Active create(String name, String minecraftVersion, int dataVersion, UUID owner) throws IOException {
        return create(name, minecraftVersion, dataVersion, owner, 1);
    }

    private Active create(String name, String minecraftVersion, int dataVersion, UUID owner, int format) throws IOException {
        Revision revision = new Revision(UUID.randomUUID(), 1, name, minecraftVersion, dataVersion, owner);
        VaultStore.Lease lease = repository.lock(revision.worldId());
        SessionRecord record = new SessionRecord(UUID.randomUUID(), endpoint, revision, 0, SessionRecord.State.PREPARING, format);
        try {
            record.save(directory(record));
            return new Active(record, lease);
        } catch (IOException e) { lease.close(); throw e; }
    }

    public Active importWorld(Path source, String name, String minecraftVersion, int dataVersion, UUID owner) throws IOException {
        return snapshot(source, create(name, minecraftVersion, dataVersion, owner, 2), () -> { });
    }

    public Active backupWorld(Path source, Revision target) throws IOException { return backupWorld(source, target, () -> { }); }

    public Active backupWorld(Path source, Revision target, CaptureConfirmation captured) throws IOException {
        VaultStore.Lease lease = repository.lock(target.worldId());
        SessionRecord record = new SessionRecord(UUID.randomUUID(), endpoint, target, target.number() - 1, SessionRecord.State.PREPARING, 2);
        try {
            if (repository.latest(target.worldId()) != record.base()) throw new RevisionRepository.ConflictException();
            record.save(directory(record));
        } catch (IOException e) { lease.close(); throw e; }
        return snapshot(source, new Active(record, lease), captured);
    }

    /** Stages what the world contains and a copy of only the contents the NAS lacks, then releases the world. */
    private Active snapshot(Path source, Active active, CaptureConfirmation confirmation) throws IOException {
        Path manifest = manifest(active.record), contents = contents(active.record);
        try {
            active.localWorld = source;
            active.manifest = new WorldManifest(active.record.revision(), scanner.scan(archive, source));
            Files.createDirectory(contents);
            archive.collect(active.manifest, repository.missing(active.manifest), List.of(file -> source.resolve(file.path())), contents);
            try (OutputStream output = Files.newOutputStream(manifest)) { active.manifest.write(output); }
        } catch (IOException | RuntimeException e) {
            // A resumed world explains a torn capture better than the file error it caused.
            try { confirmation.confirm(); }
            catch (IOException reason) { reason.addSuppressed(e); throw discard(active, reason); }
            throw discard(active, e instanceof IOException io ? io : new IOException("World could not be captured: " + e.getMessage(), e));
        }
        try { confirmation.confirm(); }
        catch (IOException e) { throw discard(active, e); }
        try {
            // The world is already released, so waiting for the disk does not lengthen a pause.
            try (var files = Files.list(contents)) { for (Path file : files.toList()) flush(file); }
            flush(manifest);
            active.savedAndClosed();
            return active;
        } catch (IOException e) { active.close(); throw e; }
    }

    private static void flush(Path file) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    /** Removes a staging copy created by this capture; the source world is untouched. */
    private IOException discard(Active active, IOException failure) {
        try { active.close(); }
        catch (IOException e) { failure.addSuppressed(e); }
        try { WorldArchive.deleteTree(directory(active.record)); }
        catch (IOException e) { failure.addSuppressed(e); }
        return failure;
    }

    /** Files that neither the NAS nor the snapshot has are taken from the local world if it still holds them. */
    public Active recover(SessionRecord record, String minecraftVersion, int dataVersion, UUID owner, Path localWorld) throws IOException {
        VaultStore.Lease lease = repository.lock(record.revision().worldId());
        try { return recover(record, minecraftVersion, dataVersion, owner, localWorld, lease, true); }
        catch (IOException | RuntimeException e) { lease.close(); throw e; }
    }

    public Active recover(SessionRecord record, String minecraftVersion, int dataVersion, UUID owner, Path localWorld, VaultStore.Lease lease) throws IOException {
        return recover(record, minecraftVersion, dataVersion, owner, localWorld, lease, false);
    }

    private Active recover(SessionRecord record, String minecraftVersion, int dataVersion, UUID owner, Path localWorld, VaultStore.Lease lease,
                           boolean ownsLease) throws IOException {
        record = SessionRecord.load(directory(record));
        if (!record.endpoint().equals(endpoint)) throw new IOException("Connect to the original NAS endpoint");
        compatible(record.revision(), minecraftVersion, dataVersion, owner);
        Active active = new Active(record, lease, ownsLease);
        active.localWorld = localWorld;
        active.recovered = true;
        if (record.format() == 1) {
            if (!Files.isRegularFile(world(record).resolve("level.dat"))) throw incomplete(record, null);
            return active;
        }
        try (InputStream input = Files.newInputStream(manifest(record))) { active.manifest = WorldManifest.read(input); }
        catch (IOException e) { throw incomplete(record, e); }
        if (!active.manifest.revision().equals(record.revision())) throw incomplete(record, null);
        return active;
    }

    /** Part of the snapshot is gone everywhere, so it can never be published and must not hold up later backups. */
    public static final class IncompleteException extends IOException {
        private IncompleteException(String message, IOException cause) { super(message, cause); }
    }

    /** Records it as an interrupted capture, so a later backup with the same number cannot make it a conflict. */
    private IncompleteException incomplete(SessionRecord record, IOException cause) {
        IncompleteException failure = new IncompleteException("Pending backup " + record.id() + " is no longer complete", cause);
        try { record.withState(SessionRecord.State.PREPARING).save(directory(record)); }
        catch (IOException e) { failure.addSuppressed(e); }
        LOGGER.log(System.Logger.Level.WARNING, "WorldVault cannot publish a pending backup", failure);
        return failure;
    }

    /**
     * Gives a snapshot of changed files its whole world before it is preserved, so it no longer depends on the NAS.
     * If that fails, the snapshot stays as it was.
     */
    void completeWorld(SessionRecord record, List<WorldArchive.LocalCopy> local) {
        if (!Files.isRegularFile(manifest(record)) || Files.exists(world(record))) return;
        Path partial = directory(record).resolve("world.tmp");
        try {
            WorldManifest snapshot;
            try (InputStream input = Files.newInputStream(manifest(record))) { snapshot = WorldManifest.read(input); }
            List<WorldArchive.LocalCopy> sources = new ArrayList<>();
            sources.add(file -> contents(record).resolve(file.sha256()));
            sources.addAll(local);
            WorldArchive.deleteTree(partial);
            archive.assemble(snapshot, sources, file -> repository.content(record.revision().worldId(), file), partial);
            Files.move(partial, world(record));
        } catch (IOException | RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault kept only the changed files of the snapshot in " + directory(record), e);
        }
    }

    public Path world(SessionRecord record) { return directory(record).resolve("world"); }
    private Path manifest(SessionRecord record) { return directory(record).resolve(MANIFEST); }
    private Path contents(SessionRecord record) { return directory(record).resolve(CONTENTS); }
    Path directory(SessionRecord record) { return cache.resolve(record.id().toString()); }

    public void retire(SessionRecord record, Path target) {
        try {
            Files.createDirectories(target.getParent());
            Files.move(directory(record), target);
        } catch (IOException ignored) { }
    }

    public static void compatible(Revision revision, String version, int dataVersion, UUID owner) throws IOException {
        if (!revision.owner().equals(owner)) throw new IOException("Use the Minecraft account that owns this world");
        if (!revision.minecraftVersion().equals(version) || revision.dataVersion() != dataVersion) {
            throw new IOException("Use Minecraft " + revision.minecraftVersion() + " (save data " + revision.dataVersion() + ") and the originating modpack");
        }
    }

    @FunctionalInterface
    public interface CaptureConfirmation { void confirm() throws IOException; }

    @FunctionalInterface
    public interface PublicationConfirmation { void confirm() throws IOException; }

    public final class Active implements AutoCloseable {
        private SessionRecord record;
        private final VaultStore.Lease lease;
        private final boolean ownsLease;
        private boolean closed;
        private String fingerprint;
        private Path localWorld;
        private WorldManifest manifest;
        private boolean recovered;
        public String fingerprint() { return fingerprint; }

        private Active(SessionRecord record, VaultStore.Lease lease) { this(record, lease, true); }
        private Active(SessionRecord record, VaultStore.Lease lease, boolean ownsLease) {
            this.record = record;
            this.lease = lease;
            this.ownsLease = ownsLease;
        }
        public SessionRecord record() { return record; }
        public Path world() { return SessionManager.this.world(record); }
        public void checkLock() throws IOException { ensureOpen(); lease.check(); }

        public void discardEmptyCreation() throws IOException {
            ensureOpen();
            if (record.state() != SessionRecord.State.PREPARING || Files.exists(world().resolve("level.dat"))) {
                throw new IOException("This session contains recoverable world data");
            }
            close();
            WorldArchive.deleteTree(directory(record));
        }

        public void playing() throws IOException {
            ensureOpen();
            lease.check();
            record = record.withState(SessionRecord.State.PLAYING);
            record.save(directory(record));
        }

        public void savedAndClosed(String name, int dataVersion) throws IOException {
            ensureOpen();
            Revision previous = record.revision();
            if (dataVersion != previous.dataVersion()) throw new IOException("Save data version changed unexpectedly");
            Revision revision = new Revision(previous.worldId(), previous.number(), name, previous.minecraftVersion(), dataVersion, previous.owner());
            record = new SessionRecord(record.id(), endpoint, revision, record.base(), record.state(), record.format());
            savedAndClosed();
        }

        public void savedAndClosed() throws IOException {
            ensureOpen();
            if (manifest == null && !Files.isRegularFile(world().resolve("level.dat"))) throw new IOException("World has not been saved");
            record = record.withState(SessionRecord.State.READY);
            record.save(directory(record));
        }

        public void publish() throws IOException { publish(() -> { }); }

        public void publish(PublicationConfirmation confirmation) throws IOException { publish(confirmation, LeaseHeartbeat.NONE); }

        public void publish(PublicationConfirmation confirmation, LeaseHeartbeat heartbeat) throws IOException {
            ensureOpen();
            if (record.state() != SessionRecord.State.READY && record.state() != SessionRecord.State.PUBLISHING) {
                throw new IOException("Reopen and cleanly save the recovered world before publishing");
            }
            lease.check();
            heartbeat.beat(lease);
            Path captured = directory(record).resolve("revision.wva");
            if (manifest != null) fingerprint = manifest.fingerprint();
            else if (record.state() != SessionRecord.State.PUBLISHING || !Files.isRegularFile(captured)) {
                try (OutputStream output = Files.newOutputStream(captured)) { fingerprint = archive.capture(world(), record.revision(), output); }
                flush(captured);
            }
            record = record.withState(SessionRecord.State.PUBLISHING);
            record.save(directory(record));
            try {
                if (manifest == null) repository.publish(captured, record.revision(), record.base(), lease, heartbeat);
                else repository.publish(manifest(record), contents(record), record.base(), lease, heartbeat, this::require);
            } catch (RevisionRepository.ConflictException e) {
                record = record.withState(SessionRecord.State.CONFLICT);
                record.save(directory(record));
                // Later backups from the other device may remove the files this snapshot shares with the NAS.
                completeWorld(record, localCopies());
                throw e;
            }
            if (fingerprint == null) fingerprint = archive.fingerprint(world());
            confirmation.confirm();
            try { repository.prune(record.revision().worldId(), lease); }
            catch (IOException ignored) { }
            close();
            Path directory = directory(record);
            boolean recordRemoved = true;
            try { Files.deleteIfExists(directory.resolve("session.properties")); }
            catch (IOException e) { recordRemoved = false; }
            if (recordRemoved) {
                try { WorldArchive.deleteTree(directory); }
                catch (IOException ignored) { }
            }
        }

        private List<WorldArchive.LocalCopy> localCopies() {
            List<WorldArchive.LocalCopy> copies = new ArrayList<>();
            copies.add(file -> world().resolve(file.path()));
            if (localWorld != null) copies.add(file -> localWorld.resolve(file.path()));
            return copies;
        }

        /** Staging just checked every content. After a restart, one may be damaged, or gone from the NAS that had it. */
        private void require(Set<String> missing) throws IOException {
            if (!recovered) return;
            Files.createDirectories(contents(record));
            try { archive.collect(manifest, missing, localCopies(), contents(record)); }
            catch (WorldArchive.GoneException e) { throw incomplete(record, e); }
        }

        public Active fork(String name) throws IOException {
            ensureOpen();
            if (record.state() == SessionRecord.State.PLAYING || record.state() == SessionRecord.State.PREPARING) {
                throw new IOException("Reopen and save this world before copying it");
            }
            Active copy = create(name, record.revision().minecraftVersion(), record.revision().dataVersion(), record.revision().owner());
            Path temporary = directory(copy.record).resolve("copy.wva");
            try {
                try (OutputStream out = Files.newOutputStream(temporary)) { archive.capture(world(), copy.record.revision(), out); }
                try (InputStream in = Files.newInputStream(temporary)) { archive.extract(in, copy.world()); }
                Files.delete(temporary);
                copy.savedAndClosed();
                return copy;
            } catch (IOException e) { copy.close(); throw e; }
        }

        private void ensureOpen() throws IOException { if (closed) throw new IOException("Session is closed"); }
        @Override public void close() throws IOException {
            if (!closed) { closed = true; if (ownsLease) lease.close(); }
        }
    }
}
