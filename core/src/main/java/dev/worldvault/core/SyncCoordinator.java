package dev.worldvault.core;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

public final class SyncCoordinator {
    public enum Kind { PLAY, OFFLINE, BUSY, CLOUD_FAILED, IN_USE, DIVERGED, MISSING_HISTORY }
    public enum Action { CHECK, TAKE_OVER, KEEP_BOTH, USE_CLOUD, NEW_HISTORY }
    public record Result(Kind kind, CheckoutMarker marker, String detail) {
        public static Result of(Kind kind) { return new Result(kind, null, ""); }
        private static Result cloudFailed(IOException e) {
            return new Result(Kind.CLOUD_FAILED, null, e.getMessage() == null ? "" : e.getMessage());
        }
    }
    /** The cloud copy could not be fetched. Nothing local has been moved yet. */
    private static final class CloudReadException extends IOException {
        CloudReadException(IOException cause) { super(cause.getMessage(), cause); }
    }
    private static final Duration REFRESH_INTERVAL = Duration.ofMinutes(2);
    @FunctionalInterface public interface Move { void move(Path source, Path target) throws IOException; }
    @FunctionalInterface public interface LocalCheck { void check(String directory) throws IOException; }
    private final BackupPreferences preferences;
    private final RevisionRepository repository;
    private final SessionManager sessions;
    private final WorldArchive archive;
    private final String endpoint;
    private final UUID owner;
    private final String version;
    private final int dataVersion;
    private final DeviceIdentity device;
    private final Clock clock;
    private final Path cache;
    private final Path replaced;
    private final Move move;
    private final LocalCheck localCheck;
    private final Predicate<String> guarded;
    private final BiConsumer<Path, List<WorldManifest.Entry>> downloaded;

    public SyncCoordinator(BackupPreferences preferences, RevisionRepository repository, SessionManager sessions, WorldArchive archive,
                           String endpoint, UUID owner, String version, int dataVersion, DeviceIdentity device, Clock clock,
                           Path cache, Path replaced, LocalCheck localCheck) {
        this(preferences, repository, sessions, archive, endpoint, owner, version, dataVersion, device, clock, cache, replaced,
                localCheck, directory -> false, (world, files) -> { });
    }

    /** {@code downloaded} is told what each installed cloud copy contains, while its world is still closed. */
    public SyncCoordinator(BackupPreferences preferences, RevisionRepository repository, SessionManager sessions, WorldArchive archive,
                           String endpoint, UUID owner, String version, int dataVersion, DeviceIdentity device, Clock clock,
                           Path cache, Path replaced, LocalCheck localCheck, Predicate<String> guarded,
                           BiConsumer<Path, List<WorldManifest.Entry>> downloaded) {
        this(preferences, repository, sessions, archive, endpoint, owner, version, dataVersion, device, clock, cache, replaced,
                localCheck, (source, target) -> Files.move(source, target), guarded, downloaded);
    }

    SyncCoordinator(BackupPreferences preferences, RevisionRepository repository, SessionManager sessions, WorldArchive archive,
                    String endpoint, UUID owner, String version, int dataVersion, DeviceIdentity device, Clock clock,
                    Path cache, Path replaced, LocalCheck localCheck, Move move) {
        this(preferences, repository, sessions, archive, endpoint, owner, version, dataVersion, device, clock, cache, replaced,
                localCheck, move, directory -> false, (world, files) -> { });
    }

    SyncCoordinator(BackupPreferences preferences, RevisionRepository repository, SessionManager sessions, WorldArchive archive,
                    String endpoint, UUID owner, String version, int dataVersion, DeviceIdentity device, Clock clock,
                    Path cache, Path replaced, LocalCheck localCheck, Move move, Predicate<String> guarded,
                    BiConsumer<Path, List<WorldManifest.Entry>> downloaded) {
        this.preferences = preferences; this.repository = repository; this.sessions = sessions; this.archive = archive;
        this.endpoint = endpoint; this.owner = owner; this.version = version; this.dataVersion = dataVersion;
        this.device = device; this.clock = clock; this.cache = cache; this.replaced = replaced; this.localCheck = localCheck; this.move = move;
        this.guarded = guarded;
        this.downloaded = downloaded;
    }

    public Result prepareOpen(String directory, Path world) throws IOException { return prepareOpen(directory, world, Action.CHECK); }

    public Result prepareOpen(String directory, Path world, Action action) throws IOException {
        return prepare(directory, world, action, true);
    }

    public Result syncOnly(String directory, Path world, Action action) throws IOException {
        if (action != Action.CHECK && action != Action.KEEP_BOTH && action != Action.USE_CLOUD)
            throw new IllegalArgumentException("Sync does not take over checkouts or start new histories");
        return prepare(directory, world, action, false);
    }

    private Result prepare(String directory, Path world, Action action, boolean opening) throws IOException {
        var setting = preferences.find(directory, endpoint, owner).orElse(null);
        if (setting == null || !setting.enabled()) return Result.of(Kind.PLAY);
        if (action == Action.NEW_HISTORY) {
            // Nothing will look after the old history any more, so its snapshots must not depend on it.
            for (var pending : sessions.pending()) {
                if (pending.revision().worldId().equals(setting.worldId())) sessions.completeWorld(pending, filesIn(world));
            }
            setting = preferences.restart(setting);
            try (var lease = repository.lock(setting.worldId())) { checkout(setting, lease); }
            catch (IOException e) { return Result.of(Kind.OFFLINE); }
            return Result.of(Kind.PLAY);
        }
        if (!opening) localCheck.check(directory);
        VaultStore.Lease lease;
        try { lease = repository.lock(setting.worldId()); }
        catch (VaultStore.BusyException e) { return Result.of(Kind.BUSY); }
        catch (IOException e) { return Result.of(Kind.OFFLINE); }
        try (lease) {
            CheckoutMarker marker;
            long latest;
            try { marker = repository.readCheckout(setting.worldId(), lease); }
            catch (IOException e) { return Result.of(Kind.OFFLINE); }
            if (marker != null && !device.id().equals(marker.device()) && (opening ? action != Action.TAKE_OVER : !marker.stale(clock))) {
                return new Result(Kind.IN_USE, marker, "");
            }
            if (action == Action.TAKE_OVER) {
                try { checkout(setting, lease); }
                catch (IOException e) { return Result.cloudFailed(e); }
            }
            boolean guardedWorld = guarded.test(directory);
            boolean conflict = false;
            List<SessionRecord> superseded = new ArrayList<>();
            for (var pending : sessions.pending()) {
                if (!pending.revision().worldId().equals(setting.worldId())) continue;
                if (pending.state() == SessionRecord.State.CONFLICT) { conflict = true; superseded.add(pending); continue; }
                if (guardedWorld) { superseded.add(pending); continue; }
                if (pending.state() == SessionRecord.State.PUBLISHING && pending.revision().number() <= setting.revision()) {
                    sessions.retire(pending, replaced.resolve("published-" + pending.id()));
                    continue;
                }
                if (pending.state() != SessionRecord.State.READY && pending.state() != SessionRecord.State.PUBLISHING) { superseded.add(pending); continue; }
                var previous = setting;
                try (var recovered = sessions.recover(pending, version, dataVersion, owner, world, lease)) {
                    recovered.publish(() -> preferences.published(previous, pending.revision().number(), recovered.fingerprint()));
                    setting = preferences.find(directory, endpoint, owner).orElseThrow();
                } catch (RevisionRepository.ConflictException e) {
                    conflict = true;
                    superseded.add(pending.withState(SessionRecord.State.CONFLICT));
                } catch (SessionManager.IncompleteException e) {
                    superseded.add(pending);
                } catch (IOException e) { return Result.of(Kind.OFFLINE); }
            }
            try { latest = repository.latest(setting.worldId()); }
            catch (IOException e) { return Result.of(Kind.OFFLINE); }
            if (latest < setting.revision()) return Result.of(Kind.MISSING_HISTORY);
            boolean resolve = action == Action.KEEP_BOTH || action == Action.USE_CLOUD;
            if (conflict || latest > setting.revision()) {
                if (latest == 0) return Result.of(Kind.MISSING_HISTORY);
                if (!resolve && (conflict || setting.fingerprint() == null || !setting.fingerprint().equals(archive.fingerprint(world)))) {
                    return Result.of(Kind.DIVERGED);
                }
                if (action == Action.KEEP_BOTH) copyLocal(world);
                try { downloadSwap(setting, world, latest, lease, superseded); }
                catch (CloudReadException e) { return Result.cloudFailed(e); }
                setting = preferences.find(directory, endpoint, owner).orElseThrow();
            }
            if (opening) {
                try { checkout(setting, lease); }
                catch (IOException e) { return Result.cloudFailed(e); }
            }
            return Result.of(Kind.PLAY);
        }
    }

    private void checkout(BackupPreferences.Setting setting, VaultStore.Lease lease) throws IOException {
        CheckoutMarker previous = repository.readCheckout(setting.worldId(), lease);
        Instant since = previous != null && device.id().equals(previous.device()) ? previous.since() : clock.instant();
        repository.writeCheckout(setting.worldId(), new CheckoutMarker(device.id(), device.name(), since, clock.instant(), setting.revision()), lease);
    }

    public void heartbeat(BackupPreferences.Setting setting, boolean release) throws IOException {
        try (var lease = repository.lock(setting.worldId())) {
            var marker = repository.readCheckout(setting.worldId(), lease);
            if (marker != null && !device.id().equals(marker.device())) throw new IOException("Another device took over this cloud world");
            if (release) repository.clearCheckout(setting.worldId(), lease);
            else checkout(setting, lease);
        }
    }

    /** Refreshes this device's marker under an already held lease. Failures never interrupt the publication. */
    public LeaseHeartbeat keepAlive(BackupPreferences.Setting setting) {
        Instant[] refreshed = {clock.instant()};
        return lease -> {
            if (clock.instant().isBefore(refreshed[0].plus(REFRESH_INTERVAL))) return;
            refreshed[0] = clock.instant();
            try {
                var marker = repository.readCheckout(setting.worldId(), lease);
                if (marker == null || device.id().equals(marker.device())) checkout(setting, lease);
            } catch (IOException ignored) { }
        };
    }

    private static List<WorldArchive.LocalCopy> filesIn(Path world) { return List.of(file -> world.resolve(file.path())); }

    private Path staging() throws IOException { return createStaging(cache, UUID.randomUUID()); }

    static Path createStaging(Path cache, UUID id) throws IOException {
        Files.createDirectories(cache);
        Path staging = cache.resolve("download-" + id);
        Files.createDirectory(staging);
        return staging;
    }

    private void downloadSwap(BackupPreferences.Setting setting, Path world, long latest, VaultStore.Lease lease,
                              List<SessionRecord> superseded) throws IOException {
        Path staging = staging();
        Path extractedWorld = staging.resolve("world");
        List<WorldArchive.LocalCopy> local = filesIn(world);
        try {
            Revision expected;
            try { expected = repository.inspect(setting.worldId(), latest); }
            catch (IOException e) { throw new CloudReadException(e); }
            SessionManager.compatible(expected, version, dataVersion, owner);
            WorldArchive.Extracted extracted;
            try {
                extracted = repository.downloadWorld(setting.worldId(), latest, extractedWorld, local, lease);
                if (!expected.equals(extracted.revision())) throw new IOException("World metadata changed during download");
            } catch (IOException e) { throw new CloudReadException(e); }
            for (var conflict : superseded) sessions.completeWorld(conflict, local);
            localCheck.check(setting.directory());
            Files.createDirectories(replaced);
            Path original = replaced.resolve(setting.directory() + "-" + clock.millis() + "-" + UUID.randomUUID());
            move.move(world, original);
            boolean installed = false;
            List<SessionRecord> preserved = new ArrayList<>();
            try {
                move.move(extractedWorld, world);
                installed = true;
                for (var conflict : superseded) {
                    move.move(sessions.directory(conflict), replaced.resolve("conflict-" + conflict.id()));
                    preserved.add(conflict);
                }
                preferences.downloaded(setting, latest, extracted.fingerprint());
            } catch (IOException e) {
                Collections.reverse(preserved);
                for (var conflict : preserved) {
                    try { move.move(replaced.resolve("conflict-" + conflict.id()), sessions.directory(conflict)); }
                    catch (IOException rollback) { e.addSuppressed(rollback); }
                }
                try {
                    if (installed) move.move(world, extractedWorld);
                    move.move(original, world);
                } catch (IOException rollback) { e.addSuppressed(rollback); }
                throw e;
            }
            downloaded.accept(world, extracted.entries());
        } finally {
            try { WorldArchive.deleteTree(staging); } catch (IOException ignored) { }
        }
    }

    private void copyLocal(Path world) throws IOException {
        localCheck.check(world.getFileName().toString());
        Path target = unique(world.getParent(), world.getFileName() + " (" + device.name() + ")");
        Path staged = staging();
        Path stagedWorld = staged.resolve("world");
        try {
            Revision metadata = new Revision(UUID.randomUUID(), 1, target.getFileName().toString(), version, dataVersion, owner);
            archive.assemble(new WorldManifest(metadata, archive.scan(world)), filesIn(world), null, stagedWorld);
            move.move(stagedWorld, target);
            preferences.toggle(target.getFileName().toString(), endpoint, owner, false);
        } finally {
            try { WorldArchive.deleteTree(staged); } catch (IOException ignored) { }
        }
    }

    public Path download(UUID id, Path saves) throws IOException {
        var setting = preferences.list(endpoint, owner).stream().filter(s -> s.worldId().equals(id)).findFirst().orElse(null);
        if (setting != null && Files.exists(saves.resolve(setting.directory()), LinkOption.NOFOLLOW_LINKS)) throw new IOException("World is already linked");
        try (var lease = repository.lock(id)) {
            long latest = repository.latest(id);
            Revision expected = repository.inspect(id, latest);
            SessionManager.compatible(expected, version, dataVersion, owner);
            Path staging = staging();
            Path extractedWorld = staging.resolve("world");
            try {
                var extracted = repository.downloadWorld(id, latest, extractedWorld, lease);
                if (!expected.equals(extracted.revision())) throw new IOException("World metadata changed during download");
                List<SessionRecord> snapshots = sessions.pending().stream().filter(pending -> pending.revision().worldId().equals(id)).toList();
                for (var pending : snapshots) sessions.completeWorld(pending, List.of());
                Path original = setting == null ? null : saves.resolve(setting.directory());
                Path target = original != null && !Files.exists(original, LinkOption.NOFOLLOW_LINKS) ? original : unique(saves, expected.name());
                List<SessionRecord> preserved = new ArrayList<>();
                boolean installed = false;
                try {
                    move.move(extractedWorld, target);
                    installed = true;
                    for (var pending : snapshots) {
                        Files.createDirectories(replaced);
                        move.move(sessions.directory(pending), replaced.resolve("restored-" + pending.id()));
                        preserved.add(pending);
                    }
                    if (setting == null) preferences.link(target.getFileName().toString(), endpoint, owner, id, latest, extracted.fingerprint());
                    else preferences.relink(setting, target.getFileName().toString(), latest, extracted.fingerprint());
                } catch (IOException e) {
                    Collections.reverse(preserved);
                    for (var pending : preserved) {
                        try { move.move(replaced.resolve("restored-" + pending.id()), sessions.directory(pending)); }
                        catch (IOException rollback) { e.addSuppressed(rollback); }
                    }
                    if (installed) {
                        try { move.move(target, extractedWorld); }
                        catch (IOException rollback) { e.addSuppressed(rollback); }
                    }
                    throw e;
                }
                downloaded.accept(target, extracted.entries());
                return target;
            } finally {
                try { WorldArchive.deleteTree(staging); } catch (IOException ignored) { }
            }
        }
    }

    private Path unique(Path saves, String name) throws IOException {
        String safe = sanitize(name);
        Set<String> onDisk = new HashSet<>();
        try (var paths = Files.list(saves)) {
            for (Path existing : paths.toList()) onDisk.add(existing.getFileName().toString().toLowerCase(Locale.ROOT));
        }
        Path path = saves.resolve(safe);
        for (int suffix = 2; onDisk.contains(path.getFileName().toString().toLowerCase(Locale.ROOT))
                || preferences.hasDirectoryIgnoreCase(path.getFileName().toString()); suffix++)
            path = saves.resolve(safe + " (" + suffix + ")");
        return path;
    }

    static String sanitize(String name) {
        String safe = name.replaceAll("[\\\\/:*?\\\"<>|\\p{Cntrl}]", "_").strip();
        safe = safe.replaceAll("[. ]+$", "");
        if (safe.isBlank() || safe.equals(".") || safe.equals("..")) safe = "Cloud World";
        if (safe.length() > 100) {
            safe = safe.substring(0, 100).replaceAll("[. ]+$", "");
            if (safe.isBlank()) safe = "Cloud World";
        }
        int dot = safe.indexOf('.');
        String base = dot < 0 ? safe : safe.substring(0, dot);
        if (base.matches("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) safe = base + "_" + safe.substring(base.length());
        return safe;
    }
}
