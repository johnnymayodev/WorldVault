package dev.worldvault.fabric;

import dev.worldvault.core.*;
import dev.worldvault.smb.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.toast.SystemToast;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

public final class WorldVaultClient implements ClientModInitializer {
    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();
    private static WorldVaultClient instance;
    private volatile SaveGuard saveGuard;
    private final RegionIndex regions = new RegionIndex(FabricLoader.getInstance().getGameDir().resolve("worldvault/index"));
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread thread = new Thread(r, "WorldVault transfers"); thread.setDaemon(true); return thread;
    });
    private volatile SmbEndpoint endpoint;
    private char[] password;
    private volatile Callable<VaultStore> opener;
    private BackupPreferences preferences;
    private String preferenceError;
    private final Map<MinecraftServer, SaveState> saving = new ConcurrentHashMap<>();
    private MinecraftServer disconnectedServer;
    private volatile TaskScreen transferScreen;
    private final Map<UUID, BackupStatus.Result> checkedStatuses = new ConcurrentHashMap<>();
    private final Set<UUID> syncingWorlds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, BackupStatus.Result> manualBackups = new ConcurrentHashMap<>();
    private final Map<UUID, Long> backupGenerations = new ConcurrentHashMap<>();
    private final AtomicBoolean pauseSnapshotQueued = new AtomicBoolean();
    private volatile boolean selectWorldRefresh;
    private volatile boolean stopping;
    private final Set<Path> reportedSessions = ConcurrentHashMap.newKeySet();

    private static final class SaveState {
        final Path world;
        final SaveGuard guard;
        final AtomicLong activity = new AtomicLong();
        volatile boolean closed;
        volatile boolean cleanFinish;
        volatile long nextHeartbeat = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        final AtomicBoolean heartbeatQueued = new AtomicBoolean();
        boolean heartbeatFailureLogged;
        boolean pauseFailureReported;
        SaveState(Path world, SaveGuard guard) { this.world = world; this.guard = guard; }
        boolean failed() { return guard.guarded(world.getFileName().toString()); }
    }

    private static final class WorldResumed extends IOException {
        WorldResumed() { super("The world resumed before its snapshot finished"); }
    }

    private static final class WorldSaveFailed extends IOException {
        WorldSaveFailed() { super("World save failed; local copies have been preserved"); }
    }

    public static WorldVaultClient instance() { return instance; }
    public SmbEndpoint endpoint() { return endpoint; }
    public boolean connected() { return opener != null; }
    public static UUID owner() {
        UUID id = MinecraftClient.getInstance().getSession().getUuidOrNull();
        if (id == null) throw new IllegalStateException("Sign into your Minecraft account first");
        return id;
    }
    private Path configuration() { return FabricLoader.getInstance().getConfigDir().resolve("worldvault.properties"); }
    private Path cache() { return FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"); }
    private Path savedPassword() { return FabricLoader.getInstance().getGameDir().resolve("worldvault/connection.secret"); }

    @Override public void onInitializeClient() {
        instance = this;
        if (Files.exists(configuration())) {
            try { endpoint = SmbEndpoint.load(configuration()); } catch (IOException ignored) { }
        }
        if (endpoint != null) {
            char[] saved = SavedPassword.load(savedPassword(), endpoint.identity());
            if (saved != null) use(endpoint, saved);
        }
        try { preferences = new BackupPreferences(FabricLoader.getInstance().getConfigDir().resolve("worldvault-backups.properties")); }
        catch (IOException e) { preferenceError = e.getMessage(); }
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Path world = server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
            Path saves = MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().toAbsolutePath().normalize();
            if (server instanceof IntegratedServer && saves.equals(world.getParent())) saving.put(server, new SaveState(world, saveGuard()));
        });
        ServerTickEvents.START_SERVER_TICK.register(this::worldActive);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::worldActive);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            queueHeartbeats();
            if (disconnectedServer != null) {
                MinecraftServer stopped = disconnectedServer;
                disconnectedServer = null;
                finishDisconnectedSession(stopped);
            }
            if (transferScreen != null && client.world == null && client.currentScreen != transferScreen) client.setScreen(transferScreen);
        });
    }

    /** Finishes the last session's upload and running transfers before the process exits. Other queued work is skipped. */
    public void finishTransfers(Runnable renderFrame) {
        stopping = true;
        try {
            MinecraftServer stopped = disconnectedServer;
            disconnectedServer = null;
            if (stopped != null) {
                // A window closed while joining never asked the server to stop.
                worker.execute(() -> { if (stopped.getThread().isAlive() && stopped.isRunning()) stopped.stop(false); });
                finishDisconnectedSession(stopped);
            }
            worker.shutdown();
            if (worker.awaitTermination(250, TimeUnit.MILLISECONDS)) return;
            QuitScreen screen = new QuitScreen();
            transferScreen = screen;
            MinecraftClient.getInstance().setScreen(screen);
            while (!worker.isTerminated() && !screen.abandoned()) renderFrame.run();
            if (!worker.isTerminated()) LOGGER.warn("WorldVault quit before its transfers finished; staged copies stay pending");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOGGER.error("WorldVault could not finish its transfers before quitting", e);
        } finally {
            synchronized (this) { if (password != null) Arrays.fill(password, '\0'); }
        }
    }

    public <T> void task(Screen parent, String label, Callable<T> action, Consumer<T> success) {
        MinecraftClient client = MinecraftClient.getInstance();
        TaskScreen progress = new TaskScreen(label);
        transferScreen = progress;
        client.setScreen(progress);
        worker.execute(() -> {
            if (stopping) return;
            try {
                T value = action.call();
                client.execute(() -> { transferScreen = null; success.accept(value); });
            } catch (Exception e) {
                String message = e.getMessage() == null ? "Operation failed. Local world data has been preserved." : e.getMessage();
                client.execute(() -> {
                    transferScreen = null;
                    client.setScreen(new MessageScreen(parent, "worldvault.error", Text.literal(message), null));
                });
            }
        });
    }

    public void connect(Screen setup, SmbEndpoint endpoint, char[] suppliedPassword, Runnable afterConnect) {
        char[] candidate;
        if (suppliedPassword.length == 0 && password != null && this.endpoint != null
                && this.endpoint.identity().equals(endpoint.identity())) candidate = password.clone();
        else candidate = suppliedPassword.clone();
        Arrays.fill(suppliedPassword, '\0');
        task(setup, "worldvault.connecting", () -> {
            try {
                try (SmbVaultStore store = SmbVaultStore.connect(endpoint, candidate.clone())) {
                    store.testConnection();
                }
                endpoint.save(configuration());
                SavedPassword.save(savedPassword(), endpoint.identity(), candidate);
                use(endpoint, candidate.clone());
                return true;
            } finally { Arrays.fill(candidate, '\0'); }
        }, ok -> afterConnect.run());
    }

    private synchronized void use(SmbEndpoint endpoint, char[] password) {
        if (this.password != null) Arrays.fill(this.password, '\0');
        this.password = password;
        this.endpoint = endpoint;
        this.opener = () -> {
            char[] copy;
            synchronized (this) { copy = this.password.clone(); }
            return SmbVaultStore.connect(endpoint, copy);
        };
    }

    public void forget(Screen parent) {
        task(parent, "worldvault.forgetting", () -> {
            synchronized (this) {
                Files.deleteIfExists(configuration());
                SavedPassword.delete(savedPassword());
                if (password != null) Arrays.fill(password, '\0');
                password = null;
                opener = null;
                endpoint = null;
            }
            return true;
        }, ok -> MinecraftClient.getInstance().setScreen(parent));
    }

    public BackupPreferences preferences() throws IOException {
        if (preferences == null) throw new IOException(preferenceError == null ? "Backup preferences are unavailable" : preferenceError);
        return preferences;
    }

    public record WorldSetting(String directory, String name, BackupPreferences.Setting backup) { }

    public List<WorldSetting> worlds() throws Exception {
        var storage = MinecraftClient.getInstance().getLevelStorage();
        var summaries = storage.loadSummaries(storage.getLevelList()).get();
        String endpointId = endpoint == null ? "" : endpoint.identity();
        UUID account = owner();
        BackupPreferences prefs = preferences();
        Map<String, WorldSetting> worlds = new LinkedHashMap<>();
        for (var summary : summaries) {
            var backup = prefs.find(summary.getName(), endpointId, account).orElse(null);
            worlds.put(summary.getName(), new WorldSetting(summary.getName(), summary.getDisplayName(), backup));
        }
        for (var backup : prefs.list(endpointId, account)) {
            if ((backup.enabled() || backup.revision() > 0) && Files.exists(storage.getSavesDirectory().resolve(backup.directory()), LinkOption.NOFOLLOW_LINKS))
                worlds.putIfAbsent(backup.directory(), new WorldSetting(backup.directory(), backup.directory(), backup));
        }
        return worlds.values().stream().sorted(Comparator.comparing(WorldSetting::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public record CloudWorld(RevisionRepository.WorldEntry entry, BackupPreferences.Setting backup) { }
    public record Management(List<WorldSetting> local, List<CloudWorld> cloud, String status) { }

    public Management management() throws Exception {
        List<WorldSetting> local = worlds();
        if (!connected()) return new Management(local, List.of(), "worldvault.cloud_connect");
        try (VaultStore store = openStore()) {
            var mapped = preferences().list(endpoint.identity(), owner());
            var repository = new RevisionRepository(store, new WorldArchive());
            List<CloudWorld> cloud = new ArrayList<>();
            for (var entry : repository.catalog()) {
                var backup = mapped.stream().filter(s -> s.worldId().equals(entry.worldId())).findFirst().orElse(null);
                if (backup != null && Files.exists(MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().resolve(backup.directory()), LinkOption.NOFOLLOW_LINKS)) continue;
                if (entry.revision() != null) {
                    try { SessionManager.compatible(entry.revision(), net.minecraft.SharedConstants.getGameVersion().getName(),
                            net.minecraft.SharedConstants.getGameVersion().getSaveVersion().getId(), owner()); }
                    catch (IOException incompatible) { continue; }
                }
                cloud.add(new CloudWorld(entry, backup));
            }
            return new Management(local, List.copyOf(cloud), cloud.isEmpty() ? "worldvault.no_cloud_worlds" : "");
        } catch (Exception e) { return new Management(local, List.of(), "worldvault.cloud_unavailable"); }
    }

    public long backupGeneration(UUID worldId) { return backupGenerations.getOrDefault(worldId, 0L); }

    private void backupCompleted(BackupPreferences.Setting setting) {
        if (setting != null) backupGenerations.merge(setting.worldId(), 1L, Long::sum);
    }

    private boolean matches(BackupPreferences.Setting expected) {
        return endpoint != null && endpoint.identity().equals(expected.endpoint()) && expected.owner().equals(MinecraftClient.getInstance().getSession().getUuidOrNull())
                && preferences != null && preferences.find(expected.directory(), expected.endpoint(), expected.owner())
                .map(current -> current.enabled() && current.worldId().equals(expected.worldId())).orElse(false);
    }

    private Map.Entry<MinecraftServer, SaveState> openWorld(String directory) {
        return saving.entrySet().stream().filter(entry -> entry.getValue().world.getFileName().toString().equals(directory)).findFirst().orElse(null);
    }

    private boolean safePaused(MinecraftServer server, SaveState state) {
        if (!(server instanceof IntegratedServer integrated) || integrated.isRemote() || !MinecraftClient.getInstance().isPaused()
                || MinecraftClient.getInstance().currentScreen == null || !MinecraftClient.getInstance().currentScreen.shouldPause()
                || state.closed || state.failed() || !server.getThread().isAlive()) return false;
        for (var world : server.getWorlds()) if (world.savingDisabled) return false;
        return true;
    }

    public BackupStatus.Kind checkedStatus(WorldSetting world) {
        var result = world.backup() == null ? null : checkedStatuses.get(world.backup().worldId());
        return result == null ? BackupStatus.Kind.UNKNOWN : result.kind();
    }

    public boolean syncSuggested(WorldSetting world) {
        var kind = checkedStatus(world);
        return kind == BackupStatus.Kind.CLOUD_NEWER || kind == BackupStatus.Kind.BOTH_CHANGED;
    }

    private boolean manualBusy(WorldSetting world) {
        if (world.backup() == null) return false;
        var current = manualBackups.get(world.backup().worldId());
        return syncingWorlds.contains(world.backup().worldId()) || current != null && (current.kind() == BackupStatus.Kind.QUEUED
                || current.kind() == BackupStatus.Kind.BACKING_UP || current.kind() == BackupStatus.Kind.SYNCING);
    }

    public boolean canSync(WorldSetting world) {
        return world.backup() != null && matches(world.backup()) && connected() && syncSuggested(world)
                && openWorld(world.directory()) == null && !manualBusy(world);
    }

    public Text manualHint(WorldSetting world) {
        if (syncSuggested(world)) return Text.translatable(openWorld(world.directory()) == null
                ? "worldvault.sync_hint" : "worldvault.sync_open_hint");
        var kind = checkedStatus(world);
        if (kind == BackupStatus.Kind.MISSING_HISTORY || kind == BackupStatus.Kind.RECOVERY_NEEDED)
            return Text.translatable("worldvault.status." + kind.name().toLowerCase(Locale.ROOT) + "_hint");
        return Text.translatable("worldvault.backup_now_hint");
    }

    public boolean canBackupNow(WorldSetting world) {
        if (world.backup() == null || !matches(world.backup()) || !connected()) return false;
        var kind = checkedStatus(world);
        if (syncSuggested(world) || kind == BackupStatus.Kind.MISSING_HISTORY || kind == BackupStatus.Kind.RECOVERY_NEEDED || manualBusy(world)) return false;
        var open = openWorld(world.directory());
        return open == null || (!pauseSnapshotQueued.get() && safePaused(open.getKey(), open.getValue()));
    }

    public BackupStatus.Result manualStatus(WorldSetting world) {
        return world.backup() != null && matches(world.backup()) ? manualBackups.get(world.backup().worldId()) : null;
    }

    public void checkStatuses(List<WorldSetting> worlds, Consumer<Map<UUID, BackupStatus.Result>> callback) {
        Map<UUID, Long> versions = new HashMap<>();
        for (var world : worlds) versions.put(world.backup().worldId(), backupGeneration(world.backup().worldId()));
        worker.execute(() -> {
            if (stopping) return;
            Map<UUID, BackupStatus.Result> results = new HashMap<>();
            try (VaultStore store = openStore()) {
                WorldArchive archive = new WorldArchive();
                RevisionRepository repository = new RevisionRepository(store, archive);
                SessionManager sessions = new SessionManager(cache(), endpoint.identity(), repository, archive);
                List<SessionRecord> pending = sessions.pending();
                reportUnreadable(sessions.unreadable());
                for (var world : worlds) {
                    if (stopping) return;
                    if (!matches(world.backup())) continue;
                    var setting = preferences().find(world.directory(), world.backup().endpoint(), world.backup().owner()).orElseThrow();
                    var open = openWorld(world.directory());
                    BackupStatus.Result result;
                    if (open != null) result = BackupStatus.evaluate(setting, pending, repository, () -> null, true);
                    else {
                        try (var local = WorldLocks.open(world.directory())) {
                            result = BackupStatus.evaluate(setting, pending, repository, () -> archive.fingerprint(local.world()), false);
                        } catch (Exception e) { result = new BackupStatus.Result(BackupStatus.Kind.UNKNOWN, e.getMessage() == null ? "" : e.getMessage()); }
                    }
                    results.put(setting.worldId(), result);
                }
            } catch (Exception e) {
                for (var world : worlds) results.put(world.backup().worldId(), new BackupStatus.Result(BackupStatus.Kind.UNKNOWN, e.getMessage() == null ? "" : e.getMessage()));
            }
            MinecraftClient.getInstance().execute(() -> {
                for (var world : worlds) {
                    UUID id = world.backup().worldId();
                    if (matches(world.backup()) && versions.get(id) == backupGeneration(id) && results.containsKey(id))
                        checkedStatuses.put(id, results.get(id));
                }
                callback.accept(results);
            });
        });
    }

    private void reportUnreadable(List<Path> sessions) {
        MinecraftClient client = MinecraftClient.getInstance();
        for (Path session : sessions) {
            if (!reportedSessions.add(session)) continue;
            client.execute(() -> client.getToastManager().add(SystemToast.create(client, SystemToast.Type.WORLD_BACKUP,
                    Text.translatable("worldvault.unreadable_session"), Text.translatable("worldvault.unreadable_session_hint", session.getFileName().toString()))));
        }
    }

    public void backupNow(WorldSetting world) {
        if (!canBackupNow(world)) return;
        var expected = world.backup();
        manualBackups.put(expected.worldId(), new BackupStatus.Result(BackupStatus.Kind.QUEUED));
        worker.execute(() -> {
            boolean snapshot = false;
            try {
                if (!matches(expected)) throw new IOException("Backup connection, account or preference changed");
                var open = openWorld(world.directory());
                manualBackups.put(expected.worldId(), new BackupStatus.Result(BackupStatus.Kind.BACKING_UP));
                if (open == null) {
                    if (saveGuard().guarded(world.directory())) throw new IOException("World closure was not confirmed. Reopen and cleanly save the local world before backing up.");
                    try (var local = WorldLocks.open(world.directory())) {
                        if (!matches(expected)) throw new IOException("Backup preference changed");
                        upload(world.directory(), local.world(), regions::scanClosed, local::close, true);
                    }
                } else {
                    var server = open.getKey();
                    var state = open.getValue();
                    if (!safePaused(server, state) || !pauseSnapshotQueued.compareAndSet(false, true)) throw new IOException("Pause the singleplayer world and wait for its current snapshot before backing up");
                    snapshot = true;
                    long activity = Waits.await(server.submit(() -> {
                        if (!safePaused(server, state)) throw new IllegalStateException("World is no longer safely paused");
                        boolean saved = server.saveAll(false, true, true);
                        if (!saved || state.failed()) throw new IllegalStateException("World save failed; local copies have been preserved");
                        return state.activity.get();
                    }), () -> server.isRunning() && server.getThread().isAlive() && !state.closed, java.time.Duration.ofMillis(250));
                    if (!matches(expected)) throw new IOException("Backup preference changed");
                    upload(world.directory(), state.world, regions::scanPaused, () -> {
                        if (!safePaused(server, state) || state.activity.get() != activity) throw new WorldResumed();
                    }, false);
                }
                manualBackups.remove(expected.worldId());
            } catch (Exception e) {
                manualBackups.put(expected.worldId(), new BackupStatus.Result(BackupStatus.Kind.BACKUP_FAILED,
                        e.getMessage() == null ? "" : e.getMessage()));
                backupFailed(world.directory(), e);
            } finally {
                if (snapshot) pauseSnapshotQueued.set(false);
                backupCompleted(expected);
            }
        });
    }

    private record ManagedSync(SyncCoordinator.Result result, List<WorldSetting> worlds) { }

    public void syncWorld(WorldBackupScreen parent, WorldSetting world) {
        if (!canSync(world) || !syncingWorlds.add(world.backup().worldId())) return;
        WorldBackupScreen returned = parent.afterSync(world);
        manualBackups.put(world.backup().worldId(), new BackupStatus.Result(BackupStatus.Kind.QUEUED));
        runManagedSync(returned, world, SyncCoordinator.Action.CHECK);
    }

    private void finishManagedSync(WorldSetting world) {
        syncingWorlds.remove(world.backup().worldId());
        manualBackups.remove(world.backup().worldId());
        backupCompleted(world.backup());
    }

    private void runManagedSync(WorldBackupScreen returned, WorldSetting world, SyncCoordinator.Action action) {
        task(returned, "worldvault.syncing", () -> {
            try {
                if (!matches(world.backup()) || openWorld(world.directory()) != null) throw new IOException("Close the world before syncing; connection, account and backup preference must still match");
                manualBackups.put(world.backup().worldId(), new BackupStatus.Result(BackupStatus.Kind.SYNCING));
                SyncCoordinator.Result result;
                try (VaultStore store = openStore()) {
                    result = syncCoordinator(store).syncOnly(world.directory(), MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().resolve(world.directory()), action);
                }
                return new ManagedSync(result, result.kind() == SyncCoordinator.Kind.PLAY ? worlds() : List.of());
            } catch (Exception e) {
                MinecraftClient.getInstance().execute(() -> {
                    selectWorldChanged();
                    finishManagedSync(world);
                });
                throw e;
            }
        }, outcome -> {
            MinecraftClient client = MinecraftClient.getInstance();
            selectWorldChanged();
            if (!matches(world.backup())) { finishManagedSync(world); client.setScreen(returned); return; }
            Runnable cancel = () -> { finishManagedSync(world); client.setScreen(returned); };
            switch (outcome.result().kind()) {
                case PLAY -> { finishManagedSync(world); returned.showLocalWorlds(outcome.worlds()); }
                case DIVERGED -> client.setScreen(new CloudConflictScreen(
                        () -> runManagedSync(returned, world, SyncCoordinator.Action.KEEP_BOTH),
                        () -> runManagedSync(returned, world, SyncCoordinator.Action.USE_CLOUD), cancel));
                case IN_USE -> {
                    finishManagedSync(world);
                    client.setScreen(new MessageScreen(returned, "worldvault.in_use", Text.translatable("worldvault.sync_in_use", outcome.result().marker().name()), null));
                }
                case OFFLINE, BUSY, MISSING_HISTORY, CLOUD_FAILED -> {
                    finishManagedSync(world);
                    client.setScreen(new MessageScreen(returned, "worldvault.error", switch (outcome.result().kind()) {
                        case OFFLINE -> Text.translatable("worldvault.sync_offline");
                        case BUSY -> Text.translatable("worldvault.sync_busy");
                        case CLOUD_FAILED -> Text.translatable("worldvault.sync_cloud_failed", outcome.result().detail());
                        default -> Text.translatable("worldvault.missing_history_hint");
                    }, null));
                }
            }
        });
    }

    public void downloadCloud(WorldBackupScreen parent, CloudWorld world) {
        task(parent, "worldvault.downloading", () -> {
            try (VaultStore store = openStore()) { return syncCoordinator(store).download(world.entry().worldId(), MinecraftClient.getInstance().getLevelStorage().getSavesDirectory()); }
        }, path -> {
            selectWorldChanged();
            parent.reload();
        });
    }

    private void selectWorldChanged() { selectWorldRefresh = true; }

    public boolean consumeSelectWorldRefresh() {
        boolean refresh = selectWorldRefresh;
        selectWorldRefresh = false;
        return refresh;
    }

    public void toggleBackup(WorldBackupScreen parent, WorldSetting world) {
        if (endpoint == null) {
            MinecraftClient.getInstance().setScreen(new SetupScreen(parent, () -> toggleBackup(parent, world)));
            return;
        }
        WorldBackupScreen updated = parent.afterToggle(world);
        task(parent, "worldvault.saving_preferences", () -> {
            var current = preferences().find(world.directory(), endpoint.identity(), owner()).orElse(null);
            preferences().toggle(world.directory(), endpoint.identity(), owner(), current == null || !current.enabled());
            return worlds();
        }, updated::showLocalWorlds);
    }

    public void deleteBackup(WorldBackupScreen parent, WorldSetting world) {
        deleteBackup(parent, world, false);
    }

    public void deleteBackup(WorldBackupScreen parent, CloudWorld world) {
        var backup = world.backup();
        String name = world.entry().revision() == null ? backup.directory() : world.entry().revision().name();
        deleteBackup(parent, new WorldSetting(backup.directory(), name, backup), true);
    }

    private void deleteBackup(WorldBackupScreen parent, WorldSetting world, boolean cloudOnly) {
        if (!connected()) {
            MinecraftClient.getInstance().setScreen(new SetupScreen(parent, () -> deleteBackup(parent, world, cloudOnly)));
            return;
        }
        task(parent, "worldvault.deleting", () -> {
            var backup = world.backup();
            if (cloudOnly) {
                if (!backup.endpoint().equals(endpoint.identity()) || !backup.owner().equals(owner())) throw new IOException("Backup connection or account changed");
                var current = preferences().find(world.directory(), endpoint.identity(), owner()).orElseThrow(() -> new IOException("Backup preference is missing"));
                if (!current.worldId().equals(backup.worldId())) throw new IOException("Backup preference changed");
                if (Files.exists(MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().resolve(world.directory()), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Local world exists; disable backups in Local Worlds before deleting NAS data");
                backup = preferences().toggle(world.directory(), endpoint.identity(), owner(), false);
            }
            try (VaultStore store = openStore()) { coordinator(store, WorldArchive::scan).delete(backup); }
            return true;
        }, ok -> parent.reload());
    }

    private VaultStore openStore() throws Exception {
        Callable<VaultStore> current = opener;
        if (current == null) throw new IOException("Connect through Options > Cloud Saves > SMB Connection, then save the world again to retry its backup.");
        return current.call();
    }

    private BackupCoordinator coordinator(VaultStore store, SessionManager.Scanner scanner) throws IOException {
        TransferProgress progress = (phase, bytes) -> {
            TaskScreen screen = transferScreen;
            if (screen != null) screen.progress(phase, bytes);
        };
        WorldArchive archive = new WorldArchive(progress);
        RevisionRepository repository = new RevisionRepository(store, archive, progress);
        SessionManager sessions = new SessionManager(cache(), endpoint.identity(), repository, archive, scanner);
        return new BackupCoordinator(preferences(), repository, sessions, endpoint.identity(), owner(), FabricLoader.getInstance().getGameDir().resolve("worldvault/replaced"));
    }

    public boolean syncEnabled(String directory) {
        return endpoint != null && preferences != null && preferences.find(directory, endpoint.identity(), owner()).map(BackupPreferences.Setting::enabled).orElse(false);
    }

    private SyncCoordinator syncCoordinator(VaultStore store) throws IOException {
        TransferProgress progress = (phase, bytes) -> { TaskScreen screen = transferScreen; if (screen != null) screen.progress(phase, bytes); };
        WorldArchive archive = new WorldArchive(progress);
        RevisionRepository repository = new RevisionRepository(store, archive, progress);
        return new SyncCoordinator(preferences(), repository, new SessionManager(cache(), endpoint.identity(), repository, archive), archive,
                endpoint.identity(), owner(), net.minecraft.SharedConstants.getGameVersion().getName(),
                net.minecraft.SharedConstants.getGameVersion().getSaveVersion().getId(),
                DeviceIdentity.load(FabricLoader.getInstance().getGameDir().resolve("worldvault/device.id")), java.time.Clock.systemUTC(),
                cache(), FabricLoader.getInstance().getGameDir().resolve("worldvault/replaced"), directory -> {
                    try (var local = WorldLocks.open(directory)) { }
                    catch (net.minecraft.util.path.SymlinkValidationException e) { throw new IOException("World contains an unsafe symbolic link", e); }
                }, directory -> saveGuard().guarded(directory), regions::downloaded);
    }

    public void prepareOpen(Screen parent, String directory, Runnable play) { prepareOpen(parent, directory, play, SyncCoordinator.Action.CHECK); }

    private void prepareOpen(Screen parent, String directory, Runnable play, SyncCoordinator.Action action) {
        task(parent, "worldvault.syncing", () -> {
            VaultStore store;
            try { store = openStore(); }
            catch (Exception e) { return SyncCoordinator.Result.of(SyncCoordinator.Kind.OFFLINE); }
            try (store) {
                return syncCoordinator(store).prepareOpen(directory, MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().resolve(directory), action);
            }
        }, result -> {
            MinecraftClient client = MinecraftClient.getInstance();
            Runnable cancel = () -> client.setScreen(parent);
            switch (result.kind()) {
                case PLAY -> play.run();
                case OFFLINE -> client.setScreen(new ConfirmScreen(yes -> { if (yes) play.run(); else cancel.run(); },
                        Text.translatable("worldvault.offline"), Text.translatable("worldvault.offline_hint"),
                        Text.translatable("worldvault.play_anyway"), Text.translatable("gui.cancel")));
                case BUSY -> client.setScreen(CloudConflictScreen.busy(() -> prepareOpen(parent, directory, play, action), play, cancel));
                case CLOUD_FAILED -> client.setScreen(new ConfirmScreen(yes -> { if (yes) play.run(); else cancel.run(); },
                        Text.translatable("worldvault.cloud_failed"), Text.translatable("worldvault.cloud_failed_hint", result.detail()),
                        Text.translatable("worldvault.play_anyway"), Text.translatable("gui.cancel")));
                case IN_USE -> client.setScreen(new ConfirmScreen(yes -> {
                    if (yes) prepareOpen(parent, directory, play, SyncCoordinator.Action.TAKE_OVER); else cancel.run();
                }, Text.translatable("worldvault.in_use"), Text.translatable(result.marker().stale(java.time.Clock.systemUTC()) ? "worldvault.stale_hint" : "worldvault.in_use_hint",
                        result.marker().name(), result.marker().heartbeat().equals(java.time.Instant.MAX) ? "Unknown" : result.marker().heartbeat().toString()),
                        Text.translatable("worldvault.take_over"), Text.translatable("gui.cancel")));
                case DIVERGED -> client.setScreen(new CloudConflictScreen(
                        () -> prepareOpen(parent, directory, play, SyncCoordinator.Action.KEEP_BOTH),
                        () -> prepareOpen(parent, directory, play, SyncCoordinator.Action.USE_CLOUD), cancel));
                case MISSING_HISTORY -> client.setScreen(new ConfirmScreen(yes -> {
                    if (yes) prepareOpen(parent, directory, play, SyncCoordinator.Action.NEW_HISTORY); else cancel.run();
                }, Text.translatable("worldvault.missing_history"), Text.translatable("worldvault.missing_history_hint"),
                        Text.translatable("worldvault.play"), Text.translatable("gui.cancel")));
            }
        });
    }

    public void shutdownFinished(MinecraftServer server) {
        SaveState state = saving.get(server);
        if (state != null) {
            state.closed = true;
            state.cleanFinish = state.guard.finish(state.world.getFileName().toString(), true);
        }
    }

    private SaveGuard saveGuard() {
        SaveGuard current = saveGuard;
        if (current == null) {
            synchronized (this) {
                current = saveGuard;
                if (current == null) {
                    Path saves = MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().toAbsolutePath().normalize();
                    current = new SaveGuard(saves, FabricLoader.getInstance().getGameDir().resolve("worldvault/save-failures"));
                    saveGuard = current;
                }
            }
        }
        return current;
    }

    public void saveSessionStarted(String directory) {
        saveGuard().begin(directory);
        regions.begin(MinecraftClient.getInstance().getLevelStorage().getSavesDirectory().resolve(directory));
    }

    /** Counted before and after each write, so a hash taken in between is never reused. */
    public static void regionWritten(Path file) {
        WorldVaultClient mod = instance;
        if (mod != null) mod.regions.wrote(file);
    }

    public static void vanillaSaveFailed(Path path) {
        WorldVaultClient mod = instance;
        if (mod != null) mod.saveGuard().record(path);
    }

    public void saveFailed() {
        for (var entry : saving.entrySet()) {
            if (entry.getKey().getThread() == Thread.currentThread()) entry.getValue().guard.record(entry.getValue().world);
        }
    }

    public void afterDisconnect(MinecraftServer server) {
        if (server != null && saving.containsKey(server)) disconnectedServer = server;
    }

    private void finishDisconnectedSession(MinecraftServer server) {
        SaveState state = saving.get(server);
        if (state == null) return;
        String directory = state.world.getFileName().toString();
        var setting = endpoint == null || preferences == null ? null : preferences.find(directory, endpoint.identity(), owner()).orElse(null);
        if (setting == null || !setting.enabled()) {
            worker.execute(() -> {
                try { server.getThread().join(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally {
                    if (!state.closed) state.guard.record(state.world);
                    saving.remove(server);
                }
            });
            return;
        }
        worker.execute(() -> {
            boolean backedUp = false;
            try {
                server.getThread().join();
                if (!state.closed) state.guard.record(state.world);
                if (!state.closed || !state.cleanFinish) throw new IOException("World closure was not confirmed. Reopen and cleanly save the local world before backing up.");
                try (var local = WorldLocks.open(directory)) {
                    upload(directory, local.world(), regions::scanClosed, local::close, true);
                }
                backedUp = true;
            } catch (Exception e) { backupFailed(directory, e); }
            finally { saving.remove(server); backupCompleted(setting); }
            if (backedUp) spotCheck(setting, state.world);
        });
    }

    /** The backup is already complete and reported, so nothing here may look like a failed backup. */
    private void spotCheck(BackupPreferences.Setting setting, Path world) {
        if (stopping || !matches(setting)) return;
        SpotCheck check = new SpotCheck(FabricLoader.getInstance().getGameDir().resolve("worldvault/checks"), () -> stopping, () -> !worker.getQueue().isEmpty());
        try (VaultStore store = openStore()) {
            if (check.run(new RevisionRepository(store, new WorldArchive()), setting.worldId(), world) == 0) return;
            MinecraftClient client = MinecraftClient.getInstance();
            client.execute(() -> client.getToastManager().add(SystemToast.create(client, SystemToast.Type.WORLD_BACKUP,
                    Text.translatable("worldvault.nas_damaged"), Text.translatable("worldvault.nas_damaged_hint", setting.directory()))));
        } catch (Exception e) { LOGGER.info("WorldVault could not check the NAS backup of {}", setting.directory(), e); }
    }

    private void queueHeartbeats() {
        if (stopping || !connected()) return;
        saving.forEach((server, state) -> {
            String directory = state.world.getFileName().toString();
            if (state.closed || !server.getThread().isAlive() || !syncEnabled(directory) || System.nanoTime() < state.nextHeartbeat
                    || !state.heartbeatQueued.compareAndSet(false, true)) return;
            state.nextHeartbeat = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            worker.execute(() -> {
                try {
                    if (stopping || state.closed || !server.getThread().isAlive()) return;
                    var setting = preferences().find(directory, endpoint.identity(), owner()).orElseThrow();
                    try (VaultStore store = openStore()) { syncCoordinator(store).heartbeat(setting, false); }
                } catch (Exception e) {
                    if (!state.heartbeatFailureLogged) { LOGGER.warn("WorldVault checkout heartbeat failed for {}", directory); state.heartbeatFailureLogged = true; }
                } finally { state.heartbeatQueued.set(false); }
            });
        });
    }

    private void worldActive(MinecraftServer server) {
        SaveState state = saving.get(server);
        if (state != null) state.activity.incrementAndGet();
    }

    public boolean pauseSnapshotDue(MinecraftServer server) {
        SaveState state = saving.get(server);
        UUID account = MinecraftClient.getInstance().getSession().getUuidOrNull();
        if (stopping || state == null || opener == null || endpoint == null || preferences == null || account == null) return false;
        for (var world : server.getWorlds()) if (world.savingDisabled) return false;
        var setting = preferences.find(state.world.getFileName().toString(), endpoint.identity(), account).orElse(null);
        if (setting == null || !setting.enabled()) return false;
        if (state.failed()) { reportPauseFailure(state); return false; }
        return pauseSnapshotQueued.compareAndSet(false, true);
    }

    private void reportPauseFailure(SaveState state) {
        if (state.pauseFailureReported) return;
        state.pauseFailureReported = true;
        backupFailed(state.world.getFileName().toString(), new WorldSaveFailed());
    }

    public void pauseSaved(MinecraftServer server, boolean saved) {
        SaveState state = saving.get(server);
        if (state == null) { pauseSnapshotQueued.set(false); return; }
        String directory = state.world.getFileName().toString();
        if (!saved || state.failed()) {
            pauseSnapshotQueued.set(false);
            reportPauseFailure(state);
            return;
        }
        long activity = state.activity.get();
        var setting = endpoint == null || preferences == null ? null : preferences.find(directory, endpoint.identity(), owner()).orElse(null);
        worker.execute(() -> {
            try {
                upload(directory, state.world, regions::scanPaused, () -> {
                    if (state.failed()) throw new WorldSaveFailed();
                    if (state.activity.get() != activity) throw new WorldResumed();
                }, false);
            } catch (WorldSaveFailed e) {
                reportPauseFailure(state);
            } catch (WorldResumed e) {
                LOGGER.info("WorldVault discarded the pause snapshot of {} because the world resumed", directory);
            } catch (Exception e) {
                backupFailed(directory, e);
            } finally { pauseSnapshotQueued.set(false); backupCompleted(setting); }
        });
    }

    private void upload(String directory, Path source, SessionManager.Scanner scanner, SessionManager.CaptureConfirmation captured,
                        boolean release) throws Exception {
        NbtCompound data = NbtIo.readCompressed(source.resolve("level.dat").toFile()).getCompound("Data");
        String name = data.getString("LevelName");
        String version = data.getCompound("Version").getString("Name");
        if (name.isBlank() || version.isBlank() || !data.contains("DataVersion", 3)) throw new IOException("Invalid world save metadata");
        try (VaultStore store = openStore()) {
            var setting = preferences().find(directory, endpoint.identity(), owner()).orElseThrow();
            SyncCoordinator sync = syncCoordinator(store);
            sync.heartbeat(setting, false);
            try { coordinator(store, scanner).backup(directory, source, name, version, data.getInt("DataVersion"), captured, sync.keepAlive(setting)); }
            catch (IOException e) {
                // If a remembered hash was the problem, reading every file next time solves it.
                if (!(e instanceof WorldResumed)) regions.forget(source);
                throw e;
            }
            syncCoordinator(store).heartbeat(preferences().find(directory, endpoint.identity(), owner()).orElseThrow(), release);
            manualBackups.computeIfPresent(setting.worldId(), (id, status) -> status.kind() == BackupStatus.Kind.BACKUP_FAILED ? null : status);
        }
    }

    private void backupFailed(String directory, Exception e) {
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        LOGGER.warn("WorldVault backup of {} failed", directory, e);
        Text message = e instanceof RevisionRepository.ConflictException
                ? Text.translatable("worldvault.cloud_conflict")
                : Text.literal(e.getMessage() == null ? "Backup failed. Local world data has been preserved." : e.getMessage());
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> client.getToastManager().add(SystemToast.create(client, SystemToast.Type.WORLD_BACKUP,
                Text.translatable("worldvault.backup_failed"), message)));
    }
}
