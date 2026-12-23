package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

public final class RevisionRepository {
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
            if (name.matches("[0-9]{20}\\.wva")) {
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
        lease.check();
        boolean extracted = false;
        try (InputStream input = store.read(path(id, number))) {
            WorldArchive.Extracted result = archive.extract(input, destination);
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

    public void publish(Path captured, Revision revision, long base, VaultStore.Lease lease) throws IOException {
        publish(captured, revision, base, lease, LeaseHeartbeat.NONE);
    }

    public void publish(Path captured, Revision revision, long base, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        lease.check();
        long latest = latest(revision.worldId());
        String target = path(revision.worldId(), revision.number());
        if (latest == revision.number() && equal(captured, target, lease, heartbeat)) { lease.check(); return; }
        if (latest != base || revision.number() != base + 1) throw new ConflictException();
        String temporary = directory(revision.worldId()) + "/upload-" + UUID.randomUUID() + ".tmp";
        VaultStore.Upload upload = store.upload(temporary);
        try {
            try (upload; InputStream input = Files.newInputStream(captured)) {
                OutputStream output = upload.stream();
                byte[] buffer = new byte[65536];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    total += count;
                    progress.update("upload", total);
                    heartbeat.beat(lease);
                }
                upload.flush();
                if (upload.size() != Files.size(captured)) throw new IOException("Remote upload length mismatch");
            }
            lease.check();
            if (latest(revision.worldId()) != base) throw new ConflictException();
            if (!equal(captured, temporary, lease, heartbeat)) throw new IOException("Remote upload checksum mismatch");
            lease.check();
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw e;
        }
        try { store.rename(temporary, target); }
        catch (IOException uncertain) {
            lease.check();
            try { if (!equal(captured, target, lease, heartbeat)) throw uncertain; }
            catch (IOException check) { uncertain.addSuppressed(check == uncertain ? new IOException("Rename unconfirmed") : check); throw uncertain; }
        }
        lease.check();
        if (!equal(captured, target, lease, heartbeat)) throw new IOException("Published revision checksum mismatch");
    }

    public void prune(UUID id, VaultStore.Lease lease) throws IOException {
        List<Long> revisions = numbers(id);
        for (long number : revisions.stream().skip(2).toList()) {
            lease.check();
            store.delete(path(id, number));
        }
    }

    public void deleteBackups(UUID id) throws IOException {
        try (VaultStore.Lease lease = lock(id)) {
            for (String name : store.list(directory(id))) {
                if (!name.matches("[0-9]{20}\\.wva|upload-[0-9a-f-]{36}\\.tmp|checkout\\.properties|checkout-[0-9a-f-]{36}\\.tmp")) continue;
                lease.check();
                store.delete(directory(id) + "/" + name);
            }
            lease.check();
            if (!numbers(id).isEmpty()) throw new IOException("NAS backup deletion was not confirmed");
        }
        store.delete(directory(id) + "/session.lock");
        store.deleteDirectory(directory(id));
    }

    private void deleteQuietly(String path) {
        try { store.delete(path); } catch (IOException ignored) { }
    }

    private boolean equal(Path local, String remote, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        try (InputStream a = Files.newInputStream(local); InputStream b = store.read(remote)) {
            return MessageDigest.isEqual(hash(a, lease, heartbeat), hash(b, lease, heartbeat));
        }
    }

    private static byte[] hash(InputStream source, VaultStore.Lease lease, LeaseHeartbeat heartbeat) throws IOException {
        MessageDigest hash = WorldArchive.sha256();
        byte[] bytes = new byte[65536];
        int count;
        while ((count = source.read(bytes)) != -1) { hash.update(bytes, 0, count); heartbeat.beat(lease); }
        return hash.digest();
    }

    private static void validate(Revision revision, UUID id, long number) throws IOException {
        if (!revision.worldId().equals(id) || revision.number() != number) throw new IOException("Revision identity mismatch");
    }

    private static String directory(UUID id) { return "WorldVault/" + id; }
    private static String path(UUID id, long number) { return directory(id) + "/" + String.format(Locale.ROOT, "%020d.wva", number); }

    public static final class ConflictException extends IOException {
        public ConflictException() { super("A newer NAS revision exists. Preserve this copy as a separate world."); }
    }
}
