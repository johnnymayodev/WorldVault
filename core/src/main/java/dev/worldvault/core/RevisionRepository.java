package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

public final class RevisionRepository {
    private static final String OBJECTS = "objects";
    private static final String REVISION = "[0-9]{20}\\.wva";
    private static final String TEMPORARY = "upload-[0-9a-f-]{36}\\.tmp";
    private static final String DAMAGED = ".damaged";
    private static final String CONTENT = "[0-9a-f]{64}";
    private static final String STORED = CONTENT + "(\\.damaged)?|" + TEMPORARY;
    private final VaultStore store;
    private final WorldArchive archive;
    private final TransferProgress progress;

    public RevisionRepository(VaultStore store, WorldArchive archive) {
        this(store, archive, TransferProgress.NONE);
    }

    public RevisionRepository(VaultStore store, WorldArchive archive, TransferProgress progress) {
        this.store = store;
        this.archive = archive;
        this.progress = Objects.requireNonNull(progress);
    }

    public VaultStore.Lease lock(UUID worldId) throws IOException {
        store.mkdirs(directory(worldId));
        return store.acquire(directory(worldId) + "/session.lock");
    }

    public CheckoutMarker readCheckout(UUID id, VaultStore.Lease lease) throws IOException {
        lease.check();
        if (!store.list(directory(id)).contains("checkout.properties")) return null;
        try (InputStream in = store.read(directory(id) + "/checkout.properties")) {
            Properties p = new Properties();
            p.load(in);
            CheckoutMarker marker = new CheckoutMarker(UUID.fromString(p.getProperty("device")), p.getProperty("name", "Unknown device"),
                    java.time.Instant.parse(p.getProperty("since")), java.time.Instant.parse(p.getProperty("heartbeat")), Long.parseLong(p.getProperty("base")));
            if (marker.base() < 0) return CheckoutMarker.unknown();
            lease.check();
            return marker;
        } catch (IOException | IllegalArgumentException | NullPointerException e) { lease.check(); return CheckoutMarker.unknown(); }
    }

    public void writeCheckout(UUID id, CheckoutMarker marker, VaultStore.Lease lease) throws IOException {
        lease.check();
        Properties p = new Properties();
        p.setProperty("device", marker.device().toString());
        p.setProperty("name", marker.name());
        p.setProperty("since", marker.since().toString());
        p.setProperty("heartbeat", marker.heartbeat().toString());
        p.setProperty("base", Long.toString(marker.base()));
        String temporary = directory(id) + "/checkout-" + UUID.randomUUID() + ".tmp";
        VaultStore.Upload upload = store.upload(temporary);
        try {
            try (upload) { p.store(upload.stream(), null); upload.flush(); }
            lease.check();
            // The exclusive lease means no other writer owns a checkout temporary file.
            for (String name : store.list(directory(id))) {
                String path = directory(id) + "/" + name;
                if (name.equals("checkout.properties")) store.delete(path);
                else if (name.matches("checkout-[0-9a-f-]{36}\\.tmp") && !path.equals(temporary)) deleteQuietly(path);
            }
            installCheckout(id, temporary, lease);
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw e;
        }
        lease.check();
    }

    /** The old marker is already gone, so a failed rename is checked and retried before giving up. */
    private void installCheckout(UUID id, String temporary, VaultStore.Lease lease) throws IOException {
        String target = directory(id) + "/checkout.properties";
        try { store.rename(temporary, target); }
        catch (IOException first) {
            try {
                lease.check();
                if (store.list(directory(id)).contains("checkout.properties")) return;
                store.rename(temporary, target);
            } catch (IOException second) { second.addSuppressed(first); throw second; }
        }
    }

    public void clearCheckout(UUID id, VaultStore.Lease lease) throws IOException {
        lease.check();
        if (store.list(directory(id)).contains("checkout.properties")) store.delete(directory(id) + "/checkout.properties");
    }

    public List<Revision> list() throws IOException {
        List<Revision> result = new ArrayList<>();
        for (WorldEntry entry : catalog()) {
            if (entry.revision() != null && !entry.damaged()) result.add(entry.revision());
        }
        return List.copyOf(result);
    }

    public List<WorldEntry> catalog() throws IOException {
        store.mkdirs("WorldVault");
        List<WorldEntry> result = new ArrayList<>();
        for (String name : store.list("WorldVault")) {
            UUID id;
            try { id = UUID.fromString(name); }
            catch (IllegalArgumentException e) { continue; }
            List<Long> revisions = numbers(id);
            if (revisions.isEmpty()) continue;
            long latest = revisions.get(0);
            try { result.add(new WorldEntry(id, latest, inspect(id, latest), false)); }
            catch (IOException damaged) {
                Revision previous = null;
                if (revisions.size() > 1) {
                    try { previous = inspect(id, revisions.get(1)); }
                    catch (IOException ignored) { }
                }
                result.add(new WorldEntry(id, latest, previous, true));
            }
        }
        return List.copyOf(result);
    }

    public record WorldEntry(UUID worldId, long latest, Revision revision, boolean damaged) { }

    public List<Long> numbers(UUID id) throws IOException {
        List<Long> result = new ArrayList<>();
        for (String name : store.list(directory(id))) {
            if (name.matches(REVISION)) {
                try {
                    long number = Long.parseLong(name.substring(0, 20));
                    if (number > 0) result.add(number);
                } catch (NumberFormatException ignored) { }
            }
        }
        result.sort(Comparator.reverseOrder());
        return result;
    }

    public long latestReadOnly(UUID id) throws IOException {
        if (!store.list("WorldVault").contains(id.toString())) return 0;
        return latest(id);
    }

    public long latest(UUID id) throws IOException {
        List<Long> numbers = numbers(id);
        return numbers.isEmpty() ? 0 : numbers.get(0);
    }

    public Revision inspect(UUID id, long number) throws IOException {
        try (InputStream input = store.read(path(id, number))) {
            Revision revision = archive.inspect(input);
            validate(revision, id, number);
            return revision;
        }
    }

    public Revision download(UUID id, long number, Path destination, VaultStore.Lease lease) throws IOException {
        return downloadWorld(id, number, destination, lease).revision();
    }

    public WorldArchive.Extracted downloadWorld(UUID id, long number, Path destination, VaultStore.Lease lease) throws IOException {
        return downloadWorld(id, number, destination, List.of(), lease);
    }

    /** Downloads only the files that no local copy matches. Format 1 revisions always download whole. */
    WorldArchive.Extracted downloadWorld(UUID id, long number, Path destination, List<WorldArchive.LocalCopy> local,
                                         VaultStore.Lease lease) throws IOException {
        lease.check();
        boolean extracted = false;
        try {
            WorldManifest manifest = manifest(id, number).orElse(null);
            WorldArchive.Extracted result;
            if (manifest != null) result = archive.assemble(manifest, local, file -> content(id, file), destination);
            else try (InputStream input = store.read(path(id, number))) { result = archive.extract(input, destination); }
            extracted = true;
            validate(result.revision(), id, number);
            lease.check();
            return result;
        } catch (IOException e) {
            if (extracted) {
                try { WorldArchive.deleteTree(destination); }
                catch (IOException cleanup) { e.addSuppressed(cleanup); }
            }
            throw e;
        }
    }

    /** Empty for a format 1 revision, which holds its own file contents. */
    private Optional<WorldManifest> manifest(UUID id, long number) throws IOException {
        try (InputStream input = store.read(path(id, number))) {
            Optional<WorldManifest> manifest = WorldManifest.readIfManifest(input);
            if (manifest.isPresent()) validate(manifest.get().revision(), id, number);
            return manifest;
        }
    }

    /** Opens the stored copy of a file. The caller must check what it reads. */
    InputStream content(UUID id, WorldManifest.Entry file) throws IOException {
        try { return store.read(objects(id) + "/" + file.sha256()); }
        catch (IOException e) { throw new IOException("Could not read " + file.path() + " from the NAS backup. " + e.getMessage(), e); }
    }

    public void publish(Path captured, Revision revision, long base, VaultStore.Lease lease) throws IOException {
        publish(captured, revision, base, lease, LeaseHeartbeat.NONE);
    }

    public void publish(Path captured, Revision revision, long base, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        lease.check();
        byte[] expected = hash(Files.newInputStream(captured), lease, heartbeat);
        if (published(revision, expected, base, lease, heartbeat)) return;
        commit(captured, revision, expected, base, 0, lease, heartbeat);
    }

    /** Told which contents the NAS lacks before any is uploaded, so it can make sure they are all available. */
    @FunctionalInterface interface ContentCheck { void require(Set<String> missing) throws IOException; }

    /**
     * Publishes a manifest after storing the contents the NAS lacks, read from a folder of files named by hash.
     * Renaming the manifest is the only commit point: an earlier failure leaves the previous revision intact, and
     * the next attempt reuses every content that finished.
     */
    void publish(Path manifest, Path contents, long base, VaultStore.Lease lease, LeaseHeartbeat heartbeat, ContentCheck check) throws IOException {
        lease.check();
        WorldManifest world;
        try (InputStream input = Files.newInputStream(manifest)) { world = WorldManifest.read(input); }
        byte[] expected = hash(Files.newInputStream(manifest), lease, heartbeat);
        if (published(world.revision(), expected, base, lease, heartbeat)) return;
        long sent = storeMissing(world, contents, lease, heartbeat, check);
        commit(manifest, world.revision(), expected, base, sent, lease, heartbeat);
    }

    /** True if an earlier attempt already published these bytes. */
    private boolean published(Revision revision, byte[] expected, long base, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        long latest = latest(revision.worldId());
        if (latest == revision.number() && matches(path(revision.worldId(), latest), expected, lease, heartbeat)) { lease.check(); return true; }
        if (latest != base || revision.number() != base + 1) throw new ConflictException();
        return false;
    }

    private void commit(Path captured, Revision revision, byte[] expected, long base, long sent,
                        VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        String target = path(revision.worldId(), revision.number());
        String temporary = directory(revision.worldId()) + "/upload-" + UUID.randomUUID() + ".tmp";
        VaultStore.Upload upload = store.upload(temporary);
        try {
            send(captured, upload, sent, lease, heartbeat);
            lease.check();
            if (latest(revision.worldId()) != base) throw new ConflictException();
            if (!matches(temporary, expected, lease, heartbeat)) throw new IOException("Remote upload checksum mismatch");
            lease.check();
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw e;
        }
        install(temporary, target, expected, lease, heartbeat);
        lease.check();
        if (!matches(target, expected, lease, heartbeat)) throw new IOException("Published revision checksum mismatch");
    }

    /** Uploads every content the NAS lacks and returns the bytes sent. */
    private long storeMissing(WorldManifest manifest, Path contents, VaultStore.Lease lease, LeaseHeartbeat heartbeat,
                              ContentCheck check) throws IOException {
        UUID id = manifest.revision().worldId();
        Map<String, Long> stored = stored(id);
        Map<String, Long> missing = missing(manifest, stored);
        if (missing.isEmpty()) return 0;
        check.require(missing.keySet());
        for (var content : missing.entrySet()) {
            Path local = contents.resolve(content.getKey());
            if (!Files.isRegularFile(local) || Files.size(local) != content.getValue()) throw new IOException("Local backup copy is incomplete");
        }
        if (stored.isEmpty()) store.mkdirs(objects(id));
        long sent = 0;
        for (String hash : missing.keySet()) sent = storeContent(id, hash, contents.resolve(hash), stored, sent, lease, heartbeat);
        if (!missing(manifest, stored(id)).isEmpty()) throw new IOException("NAS did not keep every uploaded file");
        return sent;
    }

    /** A content gets its final name only after it was flushed, read back, and matched. */
    private long storeContent(UUID id, String hash, Path local, Map<String, Long> stored, long sent,
                              VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        byte[] expected = HexFormat.of().parseHex(hash);
        String target = objects(id) + "/" + hash;
        String temporary = objects(id) + "/upload-" + UUID.randomUUID() + ".tmp";
        VaultStore.Upload upload = store.upload(temporary);
        try {
            sent = send(local, upload, sent, lease, heartbeat);
            if (!matches(temporary, expected, lease, heartbeat)) throw new IOException("Remote upload checksum mismatch");
            lease.check();
            // The wrong size is why this is being replaced. Move it aside only now that its replacement is ready.
            if (stored.containsKey(hash)) setAside(id, hash, stored);
            install(temporary, target, expected, lease, heartbeat);
            return sent;
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw e;
        }
    }

    /** Call directly after a lease check. */
    private void setAside(UUID id, String hash, Map<String, Long> stored) throws IOException {
        String target = objects(id) + "/" + hash;
        if (stored.containsKey(hash + DAMAGED)) store.delete(target + DAMAGED);
        store.rename(target, target + DAMAGED);
    }

    /** Contents that count as stored, with their sizes, sorted by hash. */
    NavigableMap<String, Long> contents(UUID id) throws IOException {
        NavigableMap<String, Long> contents = new TreeMap<>(stored(id));
        contents.keySet().removeIf(name -> !name.matches(CONTENT));
        return contents;
    }

    /**
     * Reads a stored content again. It is damaged if two attempts in a row do not give what its name says, or fail
     * while the NAS still answers.
     */
    boolean intact(UUID id, String hash, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        byte[] expected = HexFormat.of().parseHex(hash);
        for (int attempt = 0; attempt < 2; attempt++) {
            try { if (matches(objects(id) + "/" + hash, expected, lease, heartbeat)) return true; }
            catch (IOException e) { lease.check(); }
        }
        return false;
    }

    /**
     * Replaces a damaged content from the local world. It is moved aside first, so if this fails, the next backup that
     * has the content stores it again.
     *
     * @return false if the local world does not have it
     */
    boolean repair(UUID id, String hash, Path world, VaultStore.Lease lease) throws IOException {
        Map<String, Long> stored = stored(id);
        lease.check();
        setAside(id, hash, stored);
        WorldManifest latest = manifest(id, latest(id)).orElse(null);
        if (latest == null) return false;
        for (var file : latest.entries()) {
            Path local = world.resolve(file.path());
            if (!hash.equals(file.sha256()) || !WorldArchive.holds(local, file)) continue;
            storeContent(id, hash, local, Map.of(), 0, lease, LeaseHeartbeat.NONE);
            return true;
        }
        return false;
    }

    private long send(Path local, VaultStore.Upload upload, long sent, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        try (upload; InputStream input = Files.newInputStream(local)) {
            OutputStream output = upload.stream();
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                sent += count;
                progress.update("upload", sent);
                heartbeat.beat(lease);
            }
            upload.flush();
            if (upload.size() != Files.size(local)) throw new IOException("Remote upload length mismatch");
        }
        return sent;
    }

    /** A rename that reports failure may still have happened, so the target's content decides. */
    private void install(String temporary, String target, byte[] expected, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        try { store.rename(temporary, target); }
        catch (IOException uncertain) {
            lease.check();
            try { if (matches(target, expected, lease, heartbeat)) return; }
            catch (IOException check) { uncertain.addSuppressed(check); throw uncertain; }
            uncertain.addSuppressed(new IOException("Rename unconfirmed"));
            throw uncertain;
        }
    }

    /** The contents a new revision would have to upload. True only while the caller holds the lease. */
    Set<String> missing(WorldManifest manifest) throws IOException {
        return missing(manifest, stored(manifest.revision().worldId())).keySet();
    }

    /** Stored contents and their sizes, by name. Empty before a world's first incremental backup. */
    private Map<String, Long> stored(UUID id) throws IOException {
        return store.list(directory(id)).contains(OBJECTS) ? store.sizes(objects(id)) : Map.of();
    }

    /** A content counts as stored only if its size matches too. */
    private static Map<String, Long> missing(WorldManifest manifest, Map<String, Long> stored) {
        Map<String, Long> missing = manifest.contents();
        missing.entrySet().removeIf(content -> content.getValue().equals(stored.get(content.getKey())));
        return missing;
    }

    public void prune(UUID id, VaultStore.Lease lease) throws IOException {
        List<Long> revisions = numbers(id);
        for (long number : revisions.stream().skip(2).toList()) {
            lease.check();
            store.delete(path(id, number));
        }
        pruneContents(id, lease);
    }

    /** Deletes nothing unless every remaining revision could be read, because any of them may need a stored content. */
    private void pruneContents(UUID id, VaultStore.Lease lease) throws IOException {
        Map<String, Long> stored = stored(id);
        if (stored.isEmpty()) return;
        Map<String, Long> referenced = new HashMap<>();
        for (long number : numbers(id)) manifest(id, number).ifPresent(manifest -> referenced.putAll(manifest.contents()));
        // The exclusive lease means no other writer owns a temporary file.
        for (String name : stored.keySet()) {
            if (!name.matches(STORED) || referenced.containsKey(name)) continue;
            if (name.endsWith(DAMAGED)) {
                String hash = name.substring(0, name.length() - DAMAGED.length());
                // Keep a damaged file until a good copy of a content that is still needed replaces it.
                if (referenced.containsKey(hash) && !referenced.get(hash).equals(stored.get(hash))) continue;
            }
            lease.check();
            store.delete(objects(id) + "/" + name);
        }
    }

    /** Revisions go first, so an interrupted deletion never leaves one without its contents. */
    public void deleteBackups(UUID id) throws IOException {
        try (VaultStore.Lease lease = lock(id)) {
            deleteAll(directory(id), REVISION, lease);
            lease.check();
            if (!numbers(id).isEmpty()) throw new IOException("NAS backup deletion was not confirmed");
            if (store.list(directory(id)).contains(OBJECTS)) {
                deleteAll(objects(id), STORED, lease);
                lease.check();
                store.deleteDirectory(objects(id));
            }
            deleteAll(directory(id), TEMPORARY + "|checkout\\.properties|checkout-[0-9a-f-]{36}\\.tmp", lease);
        }
        store.delete(directory(id) + "/session.lock");
        store.deleteDirectory(directory(id));
    }

    private void deleteAll(String directory, String names, VaultStore.Lease lease) throws IOException {
        for (String name : store.list(directory).stream().filter(name -> name.matches(names)).sorted().toList()) {
            lease.check();
            store.delete(directory + "/" + name);
        }
    }

    private void deleteQuietly(String path) {
        try { store.delete(path); } catch (IOException ignored) { }
    }

    private boolean matches(String remote, byte[] expected, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        return MessageDigest.isEqual(expected, hash(store.read(remote), lease, heartbeat));
    }

    /** Closes the source. */
    private static byte[] hash(InputStream source, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        MessageDigest hash = WorldArchive.sha256();
        byte[] bytes = new byte[65536];
        int count;
        try (source) { while ((count = source.read(bytes)) != -1) { hash.update(bytes, 0, count); heartbeat.beat(lease); } }
        return hash.digest();
    }

    private static void validate(Revision revision, UUID id, long number) throws IOException {
        if (!revision.worldId().equals(id) || revision.number() != number) throw new IOException("Revision identity mismatch");
    }

    private static String directory(UUID id) { return "WorldVault/" + id; }
    private static String objects(UUID id) { return directory(id) + "/" + OBJECTS; }
    private static String path(UUID id, long number) { return directory(id) + "/" + String.format(Locale.ROOT, "%020d.wva", number); }

    public static final class ConflictException extends IOException {
        public ConflictException() { super("A newer NAS revision exists. Preserve this copy as a separate world."); }
    }
}
