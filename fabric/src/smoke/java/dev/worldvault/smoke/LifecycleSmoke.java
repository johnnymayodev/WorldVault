package dev.worldvault.smoke;

import dev.worldvault.core.*;
import dev.worldvault.fabric.*;
import dev.worldvault.smb.SmbEndpoint;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.*;
import net.minecraft.client.gui.screen.option.OptionsScreen;
import net.minecraft.client.gui.screen.world.*;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CyclingButtonWidget;
import net.minecraft.item.*;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import java.lang.reflect.Field;
import java.nio.file.*;

public final class LifecycleSmoke implements ClientModInitializer {
    private static final String INTERRUPTED = "This upload is interrupted and sent again.";
    private int phase;
    private int ticks;
    private int reportedPhase = -1;
    private long deadline;
    private Path fixture;
    private Path preferenceFile;
    private Path localWorld;
    private RevisionRepository repository;
    private BackupPreferences preferences;
    private net.minecraft.server.MinecraftServer localServer;
    private volatile boolean blockPlaced;
    private WorldVaultSettingsScreen settings;
    private String endpoint;
    private long finalRevision = 2;
    private String cloudFingerprint;
    private FixtureStore creationStore;
    private java.util.Map<String, Long> storedBefore = java.util.Map.of();
    private Path deletedBackup;
    private Path repairable;
    private Path unrepairable;
    private java.time.Instant initialHeartbeat;
    private java.util.UUID cloudWorldId;
    private BackupPreferences.Setting leftover;
    private BackupPreferences.Setting lateRecord;
    private String creationName;
    private Object configuredOpener;
    private FixtureStore manualStore;
    private WorldVaultClient.WorldSetting manualWorld;
    private BackupPreferences.Setting statusWitness;
    private BackupStatus.Result witnessStatus;
    private String syncBeforeFingerprint;
    private BackupPreferences.Setting syncBeforePreference;
    private java.util.List<SessionRecord> syncBeforePending;
    private Path earlyTrap;
    private Path secondWorld;
    private String secondDirectory;
    private java.util.concurrent.CountDownLatch workerRelease;
    private String playerId;
    private WorldVaultClient.WorldSetting scenarioWorld;
    private Path playerDataTrap;
    private net.minecraft.client.gui.screen.world.SelectWorldScreen selectScreen;
    private Path replacedDirectory;
    private Path replacedAside;
    private boolean replacedSentinel;
    private boolean replacedBackupMoved;
    private volatile boolean quitScreenShown;
    private java.util.Map<Object, Object> hashesBefore;
    private Path editedRegion;
    private long editedWrites;

    @Override public void onInitializeClient() {
        if (!Boolean.getBoolean("worldvault.smoke")) return;
        try {
            verifyReplacedRecovery();
            Path vault = FabricLoader.getInstance().getGameDir().resolve("worldvault");
            recoverReplaced(vault.resolve("replaced"), vault.resolve("replaced-smoke-backup"));
        } catch (Exception error) {
            throw new IllegalStateException("Could not recover the replaced-world smoke fixture", error);
        }
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(300);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (earlyTrap != null) {
                try { WorldArchive.deleteTree(earlyTrap); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                earlyTrap = null;
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient client) {
        if (phase == 99) return;
        try {
            client.options.pauseOnLostFocus = false;
            if (client.currentScreen instanceof net.minecraft.client.gui.screen.AccessibilityOnboardingScreen) {
                client.options.onboardAccessibility = false;
                client.setScreen(new TitleScreen());
            }
            if (phase != reportedPhase) {
                System.out.println("WorldVault settings smoke phase " + phase);
                reportedPhase = phase;
            }
            if (System.nanoTime() > deadline) throw new IllegalStateException("Timed out in phase " + phase);
            WorldVaultClient mod = WorldVaultClient.instance();
            if ((phase == 431 || phase == 432 || phase == 433) && client.currentScreen instanceof WorldBackupScreen screen) {
                require(((java.util.Map<?, ?>) get(screen, "statuses")).get(statusWitness.worldId()) == witnessStatus,
                        "Another enabled world's cached status changed during or after Backup Now");
            }
            if (phase == 0 && client.currentScreen instanceof TitleScreen && client.getOverlay() == null) {
                fixture = Files.createTempDirectory(FabricLoader.getInstance().getGameDir(), "settings-fixture-");
                FixtureStore store = new FixtureStore(fixture.resolve("nas"));
                creationStore = store;
                WorldArchive archive = new WorldArchive();
                repository = new RevisionRepository(store, archive);
                var connection = new SmbEndpoint("fixture", "fixture", "", "fixture", "", false);
                endpoint = connection.identity();
                preferenceFile = fixture.resolve("backups.properties");
                preferences = new BackupPreferences(preferenceFile);
                set(mod, "opener", (java.util.concurrent.Callable<VaultStore>) () -> store);
                set(mod, "endpoint", connection);
                set(mod, "preferences", preferences);
                creationName = "Cloud Creation " + fixture.getFileName();
                leftover = preferences.toggle(creationName, "other-endpoint", java.util.UUID.randomUUID(), true);
                phase = 50;
                client.setScreen(new SelectWorldScreen(new TitleScreen()));
            } else if (phase == 50 && client.currentScreen instanceof SelectWorldScreen screen) {
                phase = 51;
                findButton(screen, "selectWorld.create").onPress();
            } else if (phase == 50 && client.currentScreen instanceof CreateWorldScreen) {
                // Vanilla skips Select World when there are no saves yet.
                phase = 51;
            } else if (phase == 51 && client.currentScreen instanceof CreateWorldScreen screen) {
                require(!((CloudSaveChoice) screen).worldvault$cloudSave(), "Cloud Save must default off");
                var cloud = cloudSaveButton(screen);
                require(cloud.active, "Configured Cloud Save must be active");
                verifyCloudLayout(screen);
                screenshot(client, "world-creation-cloud-off.png");
                cloud.onPress();
                require(((CloudSaveChoice) screen).worldvault$cloudSave(), "Cloud Save did not turn on");
                screen.getWorldCreator().setWorldName(creationName);
                screen.getWorldCreator().setSeed("123");
                require(!screen.getWorldCreator().getWorldDirectoryName().equals(creationName), "Creation reused a recorded folder");
                require(screen.getWorldCreator().getWorldDirectoryName().startsWith(creationName + " ("), "Creation must use vanilla folder suffixes");
                lateRecord = preferences.toggle(screen.getWorldCreator().getWorldDirectoryName(), "late-endpoint", java.util.UUID.randomUUID(), true);
                screenshot(client, "world-creation-cloud-on.png");
                phase = 52; ticks = 0;
                findButton(screen, "selectWorld.create").onPress();
            } else if (phase == 52 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                localWorld = localServer.getSavePath(net.minecraft.util.WorldSavePath.ROOT).toAbsolutePath().normalize();
                require(preference().enabled() && preference().revision() == 0, "Cloud creation did not persist a fresh enabled preference");
                require(new BackupPreferences(preferenceFile).find(preference().directory(), endpoint, WorldVaultClient.owner()).orElseThrow().equals(preference()), "Cloud creation preference did not persist");
                require(preferences.find(leftover.directory(), leftover.endpoint(), leftover.owner()).orElseThrow().equals(leftover), "Creation changed the leftover record");
                require(!preference().worldId().equals(leftover.worldId()), "Creation adopted the leftover history");
                require(!localWorld.getFileName().toString().equals(lateRecord.directory()), "Creation did not recheck names immediately before creating its session");
                require(preferences.find(lateRecord.directory(), lateRecord.endpoint(), lateRecord.owner()).orElseThrow().equals(lateRecord), "Creation changed the late record");
                phase = 520;
                // A region the player never goes near, so later pauses must not read it.
                localServer.execute(() -> { localServer.getOverworld().getChunk(200, 200); blockPlaced = true; });
            } else if (phase == 520 && blockPlaced && distantRegionSaved()) {
                blockPlaced = false;
                phase = 53;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 53 && preference().revision() == 1 && !((java.util.concurrent.atomic.AtomicBoolean) get(mod, "pauseSnapshotQueued")).get()) {
                require(repository.latest(preference().worldId()) == 1, "Cloud creation did not upload its first snapshot");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "First snapshot did not write a checkout");
                }
                verifyPausedBackup(1);
                verifySent(1);
                hashesBefore = regionHashes(mod);
                require(hashesBefore.containsKey(localWorld.resolve("region/r.6.6.mca")), "The first pause did not remember the distant region");
                phase = 531;
                client.setScreen(new WorldBackupScreen(new GameMenuScreen(true)));
            } else if (phase == 531 && client.currentScreen instanceof WorldBackupScreen screen) {
                manualWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Manual paused fixture", preference());
                if (!client.isPaused()) return;
                require(mod.canBackupNow(manualWorld), "Safely paused world must allow manual backup");
                localServer.getOverworld().savingDisabled = true;
                require(!mod.canBackupNow(manualWorld), "Disabled saving must disable manual backup");
                localServer.getOverworld().savingDisabled = false;
                var snapshotFlag = (java.util.concurrent.atomic.AtomicBoolean) get(mod, "pauseSnapshotQueued");
                snapshotFlag.set(true);
                require(!mod.canBackupNow(manualWorld), "Existing snapshot must disable manual backup");
                snapshotFlag.set(false);
                Object lanPort = get(localServer, "lanPort");
                set(localServer, "lanPort", 25565);
                require(!mod.canBackupNow(manualWorld), "LAN world must disable manual backup");
                set(localServer, "lanPort", lanPort);
                Object checked = get(mod, "checkedStatuses");
                Object prior = ((java.util.Map<?, ?>) checked).get(preference().worldId());
                checked.getClass().getMethod("put", Object.class, Object.class).invoke(checked, preference().worldId(), new BackupStatus.Result(BackupStatus.Kind.CLOUD_NEWER));
                require(mod.syncSuggested(manualWorld) && !mod.canSync(manualWorld) && !mod.canBackupNow(manualWorld), "An open world with cloud-ahead status must disable Sync and Backup Now");
                if (prior == null) checked.getClass().getMethod("remove", Object.class).invoke(checked, preference().worldId());
                else checked.getClass().getMethod("put", Object.class, Object.class).invoke(checked, preference().worldId(), prior);
                int manualRow = focusWorld(screen, mod);
                var toggle = screen.children().stream().filter(ButtonWidget.class::isInstance).map(ButtonWidget.class::cast)
                        .filter(button -> button.getY() == manualRow && button.getMessage().equals(Text.translatable("worldvault.backup_on"))).findFirst().orElseThrow();
                var manual = screen.children().stream().filter(ButtonWidget.class::isInstance).map(ButtonWidget.class::cast)
                        .filter(button -> button.getY() == manualRow && button.getMessage().equals(Text.translatable("worldvault.backup_now"))).findFirst().orElseThrow();
                require(toggle.getWidth() == 90 && manual.getWidth() == 86 && manual.getX() == toggle.getX() + 96, "Enabled backup controls must fit approved layout");
                screenshot(client, "worldvault-backup-now.png");
                mod.backupNow(manualWorld);
                require(!mod.canBackupNow(manualWorld), "Duplicate manual backup must be disabled immediately");
                mod.backupNow(manualWorld);
                phase = 532;
            } else if (phase == 532 && mod.manualStatus(manualWorld) == null && preference().revision() == 2) {
                require(playing(client) && repository.latest(preference().worldId()) == 2, "Paused manual backup must publish once without closing");
                verifyPausedBackup(2);
                verifySent(2);
                verifyReuse(mod);
                client.setScreen(null);
                require(!mod.canBackupNow(manualWorld), "Active play must disable manual backup");
                var edited = localServer.getOverworld().getSpawnPos();
                editedRegion = localWorld.resolve("region/r." + (edited.getX() >> 9) + "." + (edited.getZ() >> 9) + ".mca");
                editedWrites = regionWrites(mod);
                localServer.execute(() -> {
                    var world = localServer.getOverworld();
                    var state = net.minecraft.block.Blocks.DIAMOND_BLOCK.getDefaultState();
                    blockPlaced = world.setBlockState(edited, state) || world.getBlockState(edited).equals(state);
                });
                phase = 533; ticks = 0;
            } else if (phase == 533 && blockPlaced) {
                if (++ticks < 20) return;
                blockPlaced = false;
                phase = 534;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 534 && preference().revision() == 3 && !((java.util.concurrent.atomic.AtomicBoolean) get(mod, "pauseSnapshotQueued")).get()) {
                require(regionWrites(mod) > editedWrites, "Saving an edited chunk was not counted as a write to " + editedRegion);
                require(regionHashes(mod).get(editedRegion) != hashesBefore.get(editedRegion), "The edited region was not read again");
                verifyPausedBackup(3);
                verifySent(3);
                verifyReuse(mod);
                require(!Files.exists(savedIndex()), "An open world must not have a saved index");
                // Quitting keeps the icon, but replaces level.dat_old, so only revision 3 still needs that content.
                repairable = damageStored(localWorld.resolve("icon.png"));
                unrepairable = damageStored(localWorld.resolve("level.dat_old"));
                client.setScreen(null);
                phase = 54;
                quit(client);
            } else if (phase == 54 && quitFinished(mod)) {
                require(preference().revision() == 4, "Cloud creation did not upload on close");
                require(Files.isRegularFile(savedIndex()), "Save & Quit did not save the index");
                phase = 541; ticks = 0;
            } else if (phase == 541) {
                // The toast is added on the next frame and then slides in.
                if (++ticks < 40) return;
                verifySpotCheck(client);
                screenshot(client, "worldvault-nas-damaged.png");
                require(new BackupPreferences(preferenceFile).find(leftover.directory(), leftover.endpoint(), leftover.owner()).orElseThrow().equals(leftover), "Uploading changed the leftover record");
                FixtureStore store = new FixtureStore(fixture.resolve("main-nas"));
                manualStore = store;
                repository = new RevisionRepository(store, new WorldArchive());
                preferenceFile = fixture.resolve("main-backups.properties");
                preferences = new BackupPreferences(preferenceFile);
                set(mod, "preferences", preferences);
                set(mod, "opener", (java.util.concurrent.Callable<VaultStore>) () -> store);
                phase = 1;
                client.setScreen(new SelectWorldScreen(new TitleScreen()));
            } else if (phase == 1 && client.currentScreen instanceof SelectWorldScreen screen) {
                require(findButton(screen, "worldvault.worlds") == null, "NAS Worlds must be removed from Singleplayer");
                configuredOpener = get(mod, "opener");
                set(mod, "opener", null);
                phase = 2;
                ticks = 0;
                findButton(screen, "selectWorld.create").onPress();
            } else if (phase == 2 && client.currentScreen instanceof CreateWorldScreen screen) {
                if (++ticks < 5) return;
                require(!((CloudSaveChoice) screen).worldvault$cloudSave(), "A second creation must default off");
                require(!cloudSaveButton(screen).active, "Cloud Save without a connection must be inactive");
                require(cloudSaveButton(screen).getTooltip() != null, "Inactive Cloud Save must explain setup");
                verifyCloudLayout(screen);
                screenshot(client, "world-creation-no-connection.png");
                var recorded = preferences.toggle("Recorded Offline World", "another-endpoint", java.util.UUID.randomUUID(), false);
                screen.getWorldCreator().setWorldName(recorded.directory());
                require(!screen.getWorldCreator().getWorldDirectoryName().equals(recorded.directory()), "Offline creation reused a recorded folder");
                set(mod, "opener", configuredOpener);
                screenshot(client, "world-creation-normal.png");
                screen.getWorldCreator().setWorldName("A Backup Test World");
                screen.getWorldCreator().setSeed("123");
                phase = 3;
                ticks = 0;
                findButton(screen, "selectWorld.create").onPress();
            } else if (phase == 3 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                localWorld = localServer.getSavePath(net.minecraft.util.WorldSavePath.ROOT).toAbsolutePath().normalize();
                require(localWorld.getParent().equals(client.getLevelStorage().getSavesDirectory().toAbsolutePath().normalize()), "New worlds must stay local");
                localServer.execute(() -> {
                    localServer.getPlayerManager().getPlayerList().get(0).getInventory().setStack(0, new ItemStack(Items.DIAMOND, 7));
                    localServer.getOverworld().setBlockState(new BlockPos(0, 100, 0), Blocks.DIAMOND_BLOCK.getDefaultState());
                    blockPlaced = true;
                });
                phase = 4;
            } else if (phase == 4 && blockPlaced) {
                phase = 5;
                quit(client);
            } else if (phase == 5 && !localServer.getThread().isAlive()) {
                require(repository.list().isEmpty(), "Backups must default to OFF");
                phase = 6;
                ticks = 0;
                client.setScreen(new OptionsScreen(new TitleScreen(), client.options));
            } else if (phase == 6 && client.currentScreen instanceof OptionsScreen screen) {
                if (++ticks < 5) return;
                screenshot(client, "worldvault-options.png");
                var entry = findButton(screen, "worldvault.cloud_saves_button");
                require(entry != null, "Cloud Saves entry is missing from Options");
                assertDonePosition(screen);
                int width = screen.width;
                int height = screen.height;
                screen.resize(client, 320, 240);
                assertDonePosition(screen);
                var worldvault = findButton(screen, "worldvault.cloud_saves_button");
                require(worldvault.getX() >= 0 && worldvault.getX() + worldvault.getWidth() <= 320, "Cloud Saves must fit minimum GUI width");
                screen.resize(client, width, height);
                phase = 7;
                ticks = 0;
                findButton(screen, "worldvault.cloud_saves_button").onPress();
            } else if (phase == 7 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                if (++ticks < 5) return;
                require(screen.children().stream().filter(ButtonWidget.class::isInstance).count() == 3, "Settings must have only SMB, worlds, and Done buttons");
                settings = screen;
                screenshot(client, "worldvault-settings.png");
                phase = 8;
                findButton(screen, "worldvault.setup").onPress();
            } else if (phase == 8 && client.currentScreen instanceof SetupScreen screen) {
                require(findButton(screen, "worldvault.test_connect") != null, "SMB connection test is missing");
                screen.close();
                require(client.currentScreen == settings, "SMB Back must return to WorldVault settings");
                phase = 9;
                findButton(settings, "worldvault.manage_worlds").onPress();
            } else if (phase == 9 && client.currentScreen instanceof WorldBackupScreen screen) {
                require(findButton(screen, "worldvault.delete_backup") == null, "A world with no backup must not offer deletion");
                phase = 10;
                toggle(screen, mod, "worldvault.backup_off");
            } else if (phase == 10 && client.currentScreen instanceof WorldBackupScreen screen) {
                var enabled = preference();
                require(enabled.enabled(), "World backup toggle did not enable");
                require(new BackupPreferences(preferenceFile).find(enabled.directory(), endpoint, WorldVaultClient.owner()).orElseThrow().enabled(), "Backup toggle did not persist");
                require(findButton(screen, "worldvault.delete_backup") == null, "Enabled backups must not offer deletion");
                phase = 11;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), enabled.directory());
            } else if (phase == 11 && playing(client)) {
                if (++ticks < 40) return;
                require(client.player.getInventory().getStack(0).isOf(Items.DIAMOND), "Local inventory was not preserved");
                localServer = client.getServer();
                try (var lease = repository.lock(preference().worldId())) {
                    var marker = repository.readCheckout(preference().worldId(), lease);
                    require(marker != null, "Checkout marker must exist while playing");
                    initialHeartbeat = marker.heartbeat();
                }
                Object state = ((java.util.Map<?, ?>) get(mod, "saving")).get(localServer);
                set(state, "nextHeartbeat", 0L);
                phase = 22;
            } else if (phase == 22) {
                Object state = ((java.util.Map<?, ?>) get(mod, "saving")).get(localServer);
                if (((java.util.concurrent.atomic.AtomicBoolean) get(state, "heartbeatQueued")).get()) return;
                try (var lease = repository.lock(preference().worldId())) {
                    if (!repository.readCheckout(preference().worldId(), lease).heartbeat().isAfter(initialHeartbeat)) return;
                }
                phase = 21;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 21 && preference().revision() == 1 && !((java.util.concurrent.atomic.AtomicBoolean) get(mod, "pauseSnapshotQueued")).get()) {
                require(playing(client) && localServer.getThread().isAlive(), "Pause snapshot must not close the world");
                require(repository.latest(preference().worldId()) == 1, "Enabled world did not back up when paused");
                client.setScreen(null);
                phase = 12;
                quit(client);
            } else if (phase == 12 && quitFinished(mod)) {
                require(client.currentScreen instanceof TitleScreen, "Background backup must not replace the title screen");
                var setting = preference();
                try (var lease = repository.lock(setting.worldId())) { require(repository.readCheckout(setting.worldId(), lease) == null, "Checkout marker must be cleared after Save & Quit"); }
                require(repository.latest(setting.worldId()) == 2, "Enabled world did not back up after Save & Quit");
                Path restored = fixture.resolve("restored");
                try (var lease = repository.lock(setting.worldId())) { repository.download(setting.worldId(), 2, restored, lease); }
                try (var files = Files.walk(localWorld)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        Path relative = localWorld.relativize(file);
                        if (relative.toString().equals("session.lock")) continue;
                        require(Files.mismatch(file, restored.resolve(relative)) == -1, "Backup file differs: " + relative);
                    }
                }
                phase = 30;
                mod.task(new TitleScreen(), "worldvault.syncing", () -> { publishOldCloud(3, "cloud three"); return true; }, ok -> client.setScreen(new SelectWorldScreen(new TitleScreen())));
            } else if (phase == 30 && client.currentScreen instanceof SelectWorldScreen screen) {
                if (!openFromList(screen)) return;
                phase = 31; ticks = 0;
            } else if (phase == 31 && playing(client)) {
                if (++ticks < 20) return;
                require(Files.readString(localWorld.resolve("cloud-proof.txt")).equals("cloud three"), "Opening from Singleplayer did not download N+1");
                require(preference().fingerprint().equals(cloudFingerprint), "Downloaded content differs from cloud revision");
                require(!regionHashes(mod).isEmpty() && !Files.exists(savedIndex()), "The downloaded world's index was not loaded and removed");
                localServer = client.getServer(); phase = 32; quit(client);
            } else if (phase == 32 && quitFinished(mod)) {
                require(preference().revision() == 4, "Cloud world did not upload after playing");
                require(storedFormat(2) == 0 && storedFormat(3) == 1 && storedFormat(4) == 2, "Playing a 0.1.1 backup must keep it and add an incremental one");
                require(restore(3).equals(cloudFingerprint), "The 0.1.1 backup no longer restores beside an incremental one");
                require(restore(4).equals(new WorldArchive().fingerprint(localWorld)), "The incremental backup after a 0.1.1 one differs from the local world");
                phase = 33;
                mod.task(new TitleScreen(), "worldvault.syncing", () -> {
                    publishCloud(5, "cloud five");
                    Files.writeString(localWorld.resolve("offline-progress.txt"), "keep this progress");
                    return true;
                }, ok -> client.setScreen(new SelectWorldScreen(new TitleScreen())));
            } else if (phase == 33 && client.currentScreen instanceof SelectWorldScreen screen) {
                if (!openFromList(screen)) return;
                phase = 34;
            } else if (phase == 34 && client.currentScreen instanceof CloudConflictScreen screen) {
                screenshot(client, "worldvault-diverged.png");
                phase = 35; ticks = 0;
                findButton(screen, "worldvault.keep_both").onPress();
            } else if (phase == 35 && playing(client)) {
                if (++ticks < 20) return;
                require(Files.readString(localWorld.resolve("cloud-proof.txt")).equals("cloud five"), "Keep both did not install cloud copy");
                require(!Files.exists(localWorld.resolve("offline-progress.txt")), "Cloud copy retained divergent local file");
                var copied = preferences.list(endpoint, WorldVaultClient.owner()).stream()
                        .filter(s -> !s.directory().equals(localWorld.getFileName().toString()) && !s.enabled()
                                && Files.exists(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt")))
                        .findFirst().orElseThrow();
                require(Files.readString(localWorld.getParent().resolve(copied.directory()).resolve("offline-progress.txt")).equals("keep this progress"), "Keep both lost local progress");
                localServer = client.getServer(); phase = 36; quit(client);
            } else if (phase == 36 && quitFinished(mod)) {
                finalRevision = 6;
                require(preference().revision() == finalRevision, "Keep both world did not upload after play");
                cloudWorldId = preference().worldId();
                phase = 400;
                mod.task(settings, "worldvault.listing", () -> {
                    WorldArchive.deleteTree(localWorld);
                    var management = mod.management();
                    require(management.local().stream().noneMatch(w -> w.directory().equals(localWorld.getFileName().toString())), "Deleted local world must not stay in Local Worlds");
                    require(management.cloud().stream().anyMatch(w -> w.entry().worldId().equals(cloudWorldId) && w.backup() != null), "Deleted mapped world must appear in Cloud Worlds");
                    return true;
                }, ok -> {
                    selectScreen = new net.minecraft.client.gui.screen.world.SelectWorldScreen(new TitleScreen());
                    settings = new WorldVaultSettingsScreen(selectScreen);
                    client.setScreen(selectScreen);
                });
            } else if (phase == 400 && client.currentScreen == selectScreen) {
                if (++ticks < 10) return;
                var search = (net.minecraft.client.gui.widget.TextFieldWidget) get(selectScreen, "searchBox");
                search.setText("A Backup");
                findButton(selectScreen, "worldvault.title").onPress();
                phase = 401;
                ticks = 0;
            } else if (phase == 401 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                phase = 402;
                findButton(screen, "worldvault.manage_worlds").onPress();
            } else if (phase == 402 && client.currentScreen instanceof WorldBackupScreen screen) {
                phase = 403;
                findButton(screen, "worldvault.cloud_worlds").onPress();
            } else if (phase == 403 && client.currentScreen instanceof WorldBackupScreen screen) {
                require(findButton(screen, "worldvault.delete_backup") != null, "Mapped cloud-only world must offer Delete from NAS");
                screenshot(client, "worldvault-cloud-worlds.png");
                phase = 404;
                findButton(screen, "worldvault.download").onPress();
            } else if (phase == 404 && client.currentScreen instanceof WorldBackupScreen screen) {
                var linked = preferences.list(endpoint, WorldVaultClient.owner()).stream().filter(s -> s.worldId().equals(cloudWorldId)).findFirst().orElseThrow();
                require(linked.enabled(), "Cloud download must enable the existing mapping");
                require(linked.directory().equals(localWorld.getFileName().toString()), "Restore must reuse the original directory");
                require(preferences.list(endpoint, WorldVaultClient.owner()).stream().filter(s -> s.worldId().equals(cloudWorldId)).count() == 1, "Restore must retain a single mapping");
                localWorld = client.getLevelStorage().getSavesDirectory().resolve(linked.directory()).toAbsolutePath().normalize();
                Path expected = fixture.resolve("cloud-download-expected");
                try (var lease = repository.lock(cloudWorldId)) { repository.download(cloudWorldId, finalRevision, expected, lease); }
                require(new WorldArchive().fingerprint(localWorld).equals(new WorldArchive().fingerprint(expected)), "Cloud download changed world files");
                require(new WorldArchive().fingerprint(localWorld).equals(linked.fingerprint()), "Cloud fingerprint was not saved");
                findButton(screen, "gui.done").onPress();
                phase = 405;
                ticks = 0;
            } else if (phase == 405 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "gui.done").onPress();
                phase = 406;
                ticks = 0;
            } else if (phase == 406 && client.currentScreen == selectScreen) {
                if (++ticks > 200) throw new IllegalStateException("Timed out waiting for the downloaded world in Select World");
                var search = (net.minecraft.client.gui.widget.TextFieldWidget) get(selectScreen, "searchBox");
                require(search.getText().equals("A Backup"), "Select World search text was not preserved");
                if (!worldListContains(selectScreen, localWorld.getFileName().toString())) return;
                System.out.println("WorldVault smoke: Select World shortcut refreshed the downloaded world");
                client.setScreen(new WorldBackupScreen(settings));
                phase = 43;
                ticks = 0;
            } else if (phase == 43 && client.currentScreen instanceof WorldBackupScreen screen) {
                manualWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Closed manual fixture", preference());
                var copied = preferences.list(endpoint, WorldVaultClient.owner()).stream().filter(setting -> !setting.enabled()
                        && Files.exists(localWorld.getParent().resolve(setting.directory()).resolve("offline-progress.txt"))).findFirst().orElseThrow();
                statusWitness = preferences.toggle(copied.directory(), endpoint, WorldVaultClient.owner(), true);
                var witness = new WorldVaultClient.WorldSetting(statusWitness.directory(), "Status witness", statusWitness);
                set(screen, "worlds", java.util.List.of(manualWorld, witness));
                set(screen, "page", 0);
                screen.resize(client, screen.width, screen.height);
                phase = 430;
            } else if (phase == 430 && client.currentScreen instanceof WorldBackupScreen screen) {
                var cached = (java.util.Map<?, ?>) get(screen, "statuses");
                witnessStatus = (BackupStatus.Result) cached.get(statusWitness.worldId());
                var targetStatus = (BackupStatus.Result) cached.get(manualWorld.backup().worldId());
                if (witnessStatus == null || witnessStatus.kind() == BackupStatus.Kind.CHECKING
                        || targetStatus == null || targetStatus.kind() == BackupStatus.Kind.CHECKING) return;
                require(witnessStatus.kind() == BackupStatus.Kind.NO_BACKUP, "Second enabled row must have a settled checked status");
                Files.writeString(localWorld.resolve("interrupted-upload.txt"), INTERRUPTED);
                manualStore.failArchiveUpload = true;
                mod.backupNow(manualWorld);
                screen.tick();
                require(((java.util.Map<?, ?>) get(screen, "statuses")).get(statusWitness.worldId()) == witnessStatus,
                        "Queuing Backup Now must preserve another world's cached status");
                require(!mod.canBackupNow(manualWorld), "Closed duplicate must be rejected");
                mod.backupNow(manualWorld);
                phase = 431;
            } else if (phase == 431 && mod.manualStatus(manualWorld) != null && mod.manualStatus(manualWorld).kind() == BackupStatus.Kind.BACKUP_FAILED) {
                require(preference().revision() == finalRevision, "Failed manual upload changed confirmed revision");
                var sessions = new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive());
                require(sessions.pending().stream().anyMatch(record -> record.revision().worldId().equals(preference().worldId()) && record.state() == SessionRecord.State.PUBLISHING), "Failed manual upload must preserve pending snapshot");
                require(Files.isRegularFile(localWorld.resolve("level.dat")), "Failed manual upload lost local world");
                require(manualStore.failedUpload.contains("/objects/"), "The injected failure must hit the changed file");
                manualStore.failArchiveUpload = false;
                manualStore.sent.set(0);
                manualStore.sentContents.set(0);
                mod.backupNow(manualWorld);
                phase = 432;
            } else if (phase == 432 && mod.manualStatus(manualWorld) == null && preference().revision() == finalRevision + 2) {
                finalRevision += 2;
                // The waiting snapshot and a fresh backup were published. Only one small file had changed.
                long sent = manualStore.sent.get();
                System.out.println("WorldVault two closed backups sent " + sent + " bytes for a world of " + worldSize() + " bytes");
                require(manualStore.sentContents.get() == INTERRUPTED.length() && sent < 100_000, "A closed world with one changed file sent " + sent + " bytes");
                require(restore(finalRevision).equals(new WorldArchive().fingerprint(localWorld)), "The backup after an interrupted upload differs from the local world");
                require(client.currentScreen instanceof WorldBackupScreen, "Manual backup must leave Manage Worlds in place");
                focusWorld((WorldBackupScreen) client.currentScreen, mod);
                ticks = 0;
                phase = 433;
            } else if (phase == 433 && client.currentScreen instanceof WorldBackupScreen screen) {
                var statuses = (java.util.Map<?, ?>) get(screen, "statuses");
                var status = (BackupStatus.Result) statuses.get(preference().worldId());
                if (status == null || status.kind() == BackupStatus.Kind.CHECKING) return;
                require(status.kind() == BackupStatus.Kind.UP_TO_DATE, "Completed manual upload must refresh to Up to date: " + status);
                if (++ticks < 120) return;
                screenshotFrame(client, "worldvault-backup-now-closed.png");
                var returned = screen.afterSync(manualWorld);
                phase = 600; ticks = 0;
                mod.task(screen, "worldvault.syncing", () -> { publishCloud(finalRevision + 1, "manual sync clean"); return mod.worlds(); }, returned::showLocalWorlds);
            } else if (phase == 600 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.CLOUD_NEWER) return;
                focusWorld(screen, mod);
                screen.tick();
                var sync = findButton(screen, "worldvault.sync");
                require(sync != null && sync.getWidth() == 86 && sync.active && !mod.canBackupNow(manualWorld), "Cloud newer must replace Backup Now with enabled Sync in the same slot");
                if (++ticks < 5) return;
                screenshotFrame(client, "worldvault-sync-button.png");
                sync.onPress();
                require(!mod.canSync(manualWorld), "Sync must reject duplicates immediately");
                mod.syncWorld(screen, manualWorld);
                phase = 601;
            } else if (phase == 601 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.UP_TO_DATE || preference().revision() != finalRevision + 1) return;
                finalRevision++;
                require(client.world == null && Files.readString(localWorld.resolve("cloud-proof.txt")).equals("manual sync clean"), "Clean Sync must download without opening the world");
                try (var lease = repository.lock(preference().worldId())) { require(repository.readCheckout(preference().worldId(), lease) == null, "Management Sync must not claim a checkout"); }
                require(((java.util.Map<?, ?>) get(screen, "statuses")).get(statusWitness.worldId()) == witnessStatus, "Sync must preserve other checked rows");
                var returned = screen.afterSync(manualWorld);
                phase = 602;
                mod.task(screen, "worldvault.syncing", () -> {
                    publishCloud(finalRevision + 1, "manual sync conflict");
                    Files.writeString(localWorld.resolve("manual-sync-offline.txt"), "preserve on cancel");
                    syncBeforeFingerprint = new WorldArchive().fingerprint(localWorld);
                    syncBeforePreference = preference();
                    syncBeforePending = new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive()).pending();
                    return mod.worlds();
                }, returned::showLocalWorlds);
            } else if (phase == 602 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.BOTH_CHANGED) return;
                focusWorld(screen, mod); screen.tick();
                require(!mod.canBackupNow(manualWorld), "Both changed must gate Backup Now");
                findButton(screen, "worldvault.sync").onPress();
                phase = 603;
            } else if (phase == 603 && client.currentScreen instanceof CloudConflictScreen screen) {
                require(!mod.canSync(manualWorld), "An unresolved Sync must reject duplicates");
                findButton(screen, "gui.cancel").onPress();
                phase = 604;
            } else if (phase == 604 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.BOTH_CHANGED) return;
                require(client.world == null && preference().equals(syncBeforePreference), "Cancelling Sync must preserve preferences and keep the world closed");
                var returned = screen.afterSync(manualWorld);
                phase = 605;
                mod.task(screen, "worldvault.listing", () -> {
                    require(new WorldArchive().fingerprint(localWorld).equals(syncBeforeFingerprint), "Cancelling Sync changed local files");
                    require(new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive()).pending().equals(syncBeforePending), "Cancelling Sync changed pending sessions");
                    require(repository.latest(preference().worldId()) == finalRevision + 1, "Cancelling Sync changed NAS history");
                    return mod.worlds();
                }, returned::showLocalWorlds);
            } else if (phase == 605 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.BOTH_CHANGED) return;
                focusWorld(screen, mod); screen.tick();
                findButton(screen, "worldvault.sync").onPress();
                phase = 606;
            } else if (phase == 606 && client.currentScreen instanceof CloudConflictScreen screen) {
                findButton(screen, "worldvault.use_cloud").onPress();
                phase = 607;
            } else if (phase == 607 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.checkedStatus(manualWorld) != BackupStatus.Kind.UP_TO_DATE || preference().revision() != finalRevision + 1) return;
                finalRevision++;
                require(client.world == null && !Files.exists(localWorld.resolve("manual-sync-offline.txt")), "Use cloud must resolve Sync without opening the world");
                require(((java.util.Map<?, ?>) get(screen, "statuses")).get(statusWitness.worldId()) == witnessStatus, "Resolved Sync must preserve other checked rows");
                phase = 13;
            } else if (phase == 13 && client.currentScreen instanceof WorldBackupScreen screen) {
                phase = 14;
                ticks = 0;
                toggle(screen, mod, "worldvault.backup_on");
            } else if (phase == 14 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (++ticks < 5) return;
                require(!preference().enabled() && preference().revision() == finalRevision, "Disabling backups must retain NAS history");
                require(((java.util.Map<?, ?>) get(screen, "statuses")).get(statusWitness.worldId()) == witnessStatus,
                        "Toggling one world must retain another world's checked status");
                var delete = findButton(screen, "worldvault.delete_backup");
                require(delete != null, "Disabled existing backup must offer Delete from NAS");
                screenshot(client, "worldvault-manage-worlds.png");
                phase = 15;
                delete.onPress();
            } else if (phase == 15 && client.currentScreen instanceof ConfirmScreen screen) {
                findButton(screen, "gui.no").onPress();
                require(repository.latest(preference().worldId()) == finalRevision, "Cancelling deletion changed NAS data");
                phase = 16;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 16 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                phase = 17;
                quit(client);
            } else if (phase == 17 && !localServer.getThread().isAlive()) {
                require(repository.latest(preference().worldId()) == finalRevision, "Disabled world uploaded another revision");
                phase = 18;
                client.setScreen(new WorldBackupScreen(settings));
            } else if (phase == 18 && client.currentScreen instanceof WorldBackupScreen screen) {
                phase = 19;
                focusWorld(screen, mod);
                findButton(screen, "worldvault.delete_backup").onPress();
            } else if (phase == 19 && client.currentScreen instanceof ConfirmScreen screen) {
                deletedBackup = fixture.resolve("main-nas/WorldVault/" + preference().worldId());
                require(Files.isDirectory(deletedBackup.resolve("objects")), "The backup to delete must have stored files");
                phase = 20;
                findButton(screen, "gui.yes").onPress();
            } else if (phase == 20 && client.currentScreen instanceof WorldBackupScreen screen && preference().revision() == 0) {
                require(repository.list().isEmpty(), "NAS backup deletion failed");
                require(!Files.exists(deletedBackup), "Delete from NAS left files behind");
                require(Files.isRegularFile(localWorld.resolve("level.dat")), "Deleting backup removed the local world");
                require(findButton(screen, "worldvault.delete_backup") == null, "Deleted backup must not offer deletion");
                preferences.toggle(preference().directory(), endpoint, WorldVaultClient.owner(), true);
                secondDirectory = "B Save Failure";
                Path markers = FabricLoader.getInstance().getGameDir().resolve("worldvault/save-failures");
                Files.deleteIfExists(markers.resolve(preference().directory()));
                Files.deleteIfExists(markers.resolve(secondDirectory));
                secondWorld = client.getLevelStorage().getSavesDirectory().resolve(secondDirectory);
                if (Files.exists(secondWorld)) WorldArchive.deleteTree(secondWorld);
                earlyTrap = localWorld.resolve("level.dat_old");
                WorldArchive.deleteTree(earlyTrap);
                Files.createDirectories(earlyTrap);
                Files.writeString(earlyTrap.resolve("trap"), "x");
                phase = 80;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 80 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                playerId = client.player.getUuidAsString();
                require(earlyTrap == null, "Early level trap was not removed after server start");
                require(Files.exists(marker(preference().directory())), "Early level.dat replacement failure was not detected");
                System.out.println("WorldVault smoke: early level.dat replacement guarded " + preference().directory());
                phase = 81;
                ticks = 0;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 81) {
                if (++ticks < 40) return;
                require(client.isPaused(), "Early level failure phase must stay paused");
                require(preference().revision() == 0 && repository.latest(preference().worldId()) == 0, "Early level failure must not publish a pause snapshot");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Early level failure must keep the checkout");
                }
                require(Files.exists(marker(preference().directory())), "Early level failure marker disappeared");
                phase = 82;
                quit(client);
            } else if (phase == 82 && quitFinished(mod)) {
                require(preference().revision() == 0 && repository.latest(preference().worldId()) == 0, "Early level failure must not publish on Save & Quit");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Early level failure must keep the checkout after quit");
                }
                require(Files.exists(marker(preference().directory())), "Early level failure marker must persist");
                phase = 83;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 83 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                playerId = client.player.getUuidAsString();
                phase = 84;
                quit(client);
            } else if (phase == 84 && quitFinished(mod)) {
                require(preference().revision() == 1 && repository.latest(preference().worldId()) == 1, "One clean session must clear the early failure and upload");
                require(!Files.exists(marker(preference().directory())), "Clean session must remove the failure marker");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) == null, "Clean Save & Quit must clear the checkout");
                }
                phase = 85;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 85 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                playerId = client.player.getUuidAsString();
                workerRelease = new java.util.concurrent.CountDownLatch(1);
                var started = new java.util.concurrent.CountDownLatch(1);
                ((java.util.concurrent.ExecutorService) get(mod, "worker")).execute(() -> {
                    started.countDown();
                    try { workerRelease.await(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                });
                require(started.await(5, java.util.concurrent.TimeUnit.SECONDS), "Worker did not start holding task");
                phase = 86;
                quit(client);
            } else if (phase == 86) {
                if (++ticks < 20) return;
                require(preference().revision() == 1, "Held A quit must not upload before the second world fails");
                WorldArchive.deleteTree(secondWorld);
                copyTree(localWorld, secondWorld);
                phase = 87;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), secondDirectory);
            } else if (phase == 87 && playing(client)) {
                if (++ticks < 40) return;
                playerId = client.player.getUuidAsString();
                Path playerdata = secondWorld.resolve("playerdata");
                Files.createDirectories(playerdata);
                Path trap = playerdata.resolve(playerId + ".dat_old");
                WorldArchive.deleteTree(trap);
                Files.createDirectories(trap);
                Files.writeString(trap.resolve("trap"), "x");
                phase = 88;
                ticks = 0;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 88) {
                if (++ticks < 40) return;
                require(Files.exists(marker(secondDirectory)), "Second world's player-data replacement failure was not detected");
                require(!Files.exists(marker(preference().directory())), "Second world's failure must not guard the first world");
                System.out.println("WorldVault smoke: second world guarded while first quit is held");
                phase = 89;
                quit(client);
            } else if (phase == 89 && !localServer.getThread().isAlive()) {
                if (++ticks < 20) return;
                require(Files.exists(marker(secondDirectory)), "Second world's marker must persist");
                require(!Files.exists(marker(preference().directory())), "Second world's failure must not guard the first world");
                workerRelease.countDown();
                phase = 90;
                ticks = 0;
            } else if (phase == 90 && quitFinished(mod)) {
                require(preference().revision() == 2 && repository.latest(preference().worldId()) == 2, "Held clean quit must upload despite the second world's failure");
                require(!Files.exists(marker(preference().directory())), "Held clean quit must not create a first-world marker");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) == null, "Held clean quit must clear the checkout");
                }
                playerDataTrap = localWorld.resolve("playerdata").resolve(playerId + ".dat_old");
                WorldArchive.deleteTree(playerDataTrap);
                Files.createDirectories(playerDataTrap);
                Files.writeString(playerDataTrap.resolve("trap"), "x");
                phase = 91;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 91 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                phase = 92;
                ticks = 0;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 92) {
                if (++ticks < 40) return;
                require(preference().revision() == 2 && repository.latest(preference().worldId()) == 2, "Player-data replacement failure must not publish a pause snapshot");
                require(Files.exists(marker(preference().directory())), "Player-data replacement failure was not detected on pause");
                System.out.println("WorldVault smoke: player-data replacement guarded on pause");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Failed pause must keep the checkout");
                }
                phase = 93;
                quit(client);
            } else if (phase == 93 && quitFinished(mod)) {
                require(preference().revision() == 2 && repository.latest(preference().worldId()) == 2, "Player-data replacement failure must not publish on Save & Quit");
                require(Files.exists(marker(preference().directory())), "Player-data failure marker must persist after quit");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Failed quit must keep the checkout");
                }
                WorldArchive.deleteTree(playerDataTrap);
                ((java.util.Map<?, ?>) get(mod, "checkedStatuses")).clear();
                scenarioWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Closed failure", preference());
                mod.backupNow(scenarioWorld);
                phase = 94;
                ticks = 0;
            } else if (phase == 94) {
                if (++ticks < 20) return;
                var status = mod.manualStatus(scenarioWorld);
                require(status != null && status.kind() == BackupStatus.Kind.BACKUP_FAILED, "Closed Backup Now must be refused while guarded");
                System.out.println("WorldVault smoke: closed Backup Now refused while guarded");
                require(preference().revision() == 2 && repository.latest(preference().worldId()) == 2, "Refused Backup Now must not publish");
                require(Files.exists(marker(preference().directory())), "Refused Backup Now must keep the marker");
                phase = 95;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 95 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                phase = 96;
                quit(client);
            } else if (phase == 96 && quitFinished(mod)) {
                require(preference().revision() == 3 && repository.latest(preference().worldId()) == 3, "Clean session after a failed quit must upload");
                System.out.println("WorldVault smoke: clean session cleared the guard");
                require(!Files.exists(marker(preference().directory())), "Clean session must remove the marker");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) == null, "Clean Save & Quit must clear the checkout");
                }
                ((java.util.Map<?, ?>) get(mod, "checkedStatuses")).clear();
                scenarioWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Closed recovery", preference());
                mod.backupNow(scenarioWorld);
                phase = 97;
                ticks = 0;
            } else if (phase == 97) {
                if (++ticks < 100) return;
                require(mod.manualStatus(scenarioWorld) == null, "Closed Backup Now must succeed after a clean session");
                require(preference().revision() == 4 && repository.latest(preference().worldId()) == 4, "Closed Backup Now must publish after recovery");
                phase = 98;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 98 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                localServer.execute(() -> localServer.getOverworld().setBlockState(new BlockPos(1, 100, 0), Blocks.GOLD_BLOCK.getDefaultState()));
                phase = 981;
                ticks = 0;
            } else if (phase == 981) {
                if (++ticks < 5) return;
                dev.worldvault.smoke.ChunkSaveFault.fail = true;
                phase = 982;
                ticks = 0;
                client.setScreen(new GameMenuScreen(true));
            } else if (phase == 982) {
                if (++ticks < 40) return;
                require(preference().revision() == 4 && repository.latest(preference().worldId()) == 4, "Chunk serialization failure must not publish a pause snapshot");
                require(Files.exists(marker(preference().directory())), "Chunk serialization failure was not detected");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Chunk serialization failure must keep the checkout");
                }
                System.out.println("WorldVault smoke: chunk serialization failure guarded " + preference().directory());
                dev.worldvault.smoke.ChunkSaveFault.fail = false;
                phase = 983;
                quit(client);
            } else if (phase == 983 && quitFinished(mod)) {
                require(preference().revision() == 4 && repository.latest(preference().worldId()) == 4, "Chunk serialization failure must not publish on Save & Quit");
                require(Files.exists(marker(preference().directory())), "Chunk failure marker must persist after quit");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) != null, "Chunk failure must keep the checkout");
                }
                phase = 984;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 984 && playing(client)) {
                if (++ticks < 40) return;
                localServer = client.getServer();
                phase = 985;
                quit(client);
            } else if (phase == 985 && quitFinished(mod)) {
                require(preference().revision() == 5 && repository.latest(preference().worldId()) == 5, "Clean session after a chunk failure must upload");
                require(!Files.exists(marker(preference().directory())), "Clean session must remove the chunk failure marker");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) == null, "Clean Save & Quit must clear the checkout");
                }
                var sessions = new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive());
                try (var active = sessions.backupWorld(localWorld, new Revision(preference().worldId(), 6, "World", "1.20.1", 3465, WorldVaultClient.owner()))) { }
                WorldVaultClient.vanillaSaveFailed(localWorld.resolve("level.dat"));
                phase = 990;
                ticks = 0;
                client.createIntegratedServerLoader().start(new TitleScreen(), preference().directory());
            } else if (phase == 990 && playing(client)) {
                if (++ticks < 40) return;
                require(preference().revision() == 5 && repository.latest(preference().worldId()) == 5, "Guarded open must not publish a held pending snapshot");
                var pending = new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive()).pending();
                require(pending.size() == 1 && pending.get(0).state() == SessionRecord.State.READY, "Guarded open must preserve the READY pending snapshot");
                require(Files.exists(marker(preference().directory())), "Guarded open must keep the save-failure marker");
                phase = 991;
                quit(client);
            } else if (phase == 991 && quitFinished(mod)) {
                require(preference().revision() == 7 && repository.latest(preference().worldId()) == 7, "Clean quit must retry the held pending snapshot and publish current progress");
                require(!Files.exists(marker(preference().directory())), "Clean quit must clear the guard");
                require(new SessionManager(FabricLoader.getInstance().getGameDir().resolve("worldvault/sessions"), endpoint, repository, new WorldArchive()).pending().isEmpty(), "Clean quit must publish the held pending snapshot");
                try (var lease = repository.lock(preference().worldId())) {
                    require(repository.readCheckout(preference().worldId(), lease) == null, "Clean quit must clear the checkout");
                }
                System.out.println("WorldVault smoke: guarded open skipped pending snapshot; clean quit published it");
                Files.writeString(localWorld.resolve("offline-progress.txt"), "keep both via shortcut");
                publishCloud(8, "keep both via shortcut");
                @SuppressWarnings("unchecked")
                java.util.Map<java.util.UUID, BackupStatus.Result> statuses = (java.util.Map<java.util.UUID, BackupStatus.Result>) get(mod, "checkedStatuses");
                statuses.clear();
                statuses.put(preference().worldId(), new BackupStatus.Result(BackupStatus.Kind.BOTH_CHANGED));
                selectScreen = new net.minecraft.client.gui.screen.world.SelectWorldScreen(new TitleScreen());
                settings = new WorldVaultSettingsScreen(selectScreen);
                client.setScreen(selectScreen);
                phase = 992;
                ticks = 0;
            } else if (phase == 992 && client.currentScreen == selectScreen) {
                if (++ticks < 10) return;
                ((net.minecraft.client.gui.widget.TextFieldWidget) get(selectScreen, "searchBox")).setText("A Backup");
                findButton(selectScreen, "worldvault.title").onPress();
                phase = 993;
                ticks = 0;
            } else if (phase == 993 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "worldvault.manage_worlds").onPress();
                phase = 994;
                ticks = 0;
            } else if (phase == 994 && client.currentScreen instanceof WorldBackupScreen screen) {
                scenarioWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Keep both shortcut", preference());
                require(mod.canSync(scenarioWorld), "Cloud shortcut Keep both must be available");
                mod.syncWorld(screen, scenarioWorld);
                phase = 995;
                ticks = 0;
            } else if (phase == 995 && client.currentScreen instanceof CloudConflictScreen screen) {
                findButton(screen, "worldvault.keep_both").onPress();
                phase = 996;
                ticks = 0;
            } else if (phase == 996 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.manualStatus(scenarioWorld) != null) return;
                var copy = preferences.list(endpoint, WorldVaultClient.owner()).stream()
                        .filter(s -> !s.directory().equals(preference().directory())
                                && Files.isRegularFile(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt"))
                                && read(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt")).equals("keep both via shortcut"))
                        .findFirst().orElseThrow(() -> new IllegalStateException("Keep both copy is missing"));
                require(!copy.enabled(), "Keep both copy must be disabled");
                findButton(screen, "gui.done").onPress();
                phase = 997;
                ticks = 0;
            } else if (phase == 997 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "gui.done").onPress();
                phase = 998;
                ticks = 0;
            } else if (phase == 998 && client.currentScreen == selectScreen) {
                if (++ticks > 600) throw new IllegalStateException("Timed out waiting for both worlds in Select World; local=" + preference().directory());
                if (!worldListContains(selectScreen, preference().directory())) return;
                var copy = preferences.list(endpoint, WorldVaultClient.owner()).stream()
                        .filter(s -> !s.directory().equals(preference().directory())
                                && Files.isRegularFile(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt"))
                                && read(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt")).equals("keep both via shortcut"))
                        .findFirst().orElseThrow();
                if (!worldListContains(selectScreen, copy.directory())) return;
                System.out.println("WorldVault smoke: Select World shortcut refreshed the Keep both copy");
                // A status check from Manage Worlds may still be running; let its callback land before seeding a status.
                phase = 9980;
                ((java.util.concurrent.ExecutorService) get(mod, "worker")).execute(() -> client.execute(() -> phase = 9981));
            } else if (phase == 9981 && client.currentScreen == selectScreen) {
                publishCloud(9, "renamed cloud", "Renamed World");
                @SuppressWarnings("unchecked")
                java.util.Map<java.util.UUID, BackupStatus.Result> statuses = (java.util.Map<java.util.UUID, BackupStatus.Result>) get(mod, "checkedStatuses");
                statuses.clear();
                statuses.put(preference().worldId(), new BackupStatus.Result(BackupStatus.Kind.CLOUD_NEWER));
                selectScreen = new net.minecraft.client.gui.screen.world.SelectWorldScreen(new TitleScreen());
                settings = new WorldVaultSettingsScreen(selectScreen);
                client.setScreen(selectScreen);
                phase = 999;
                ticks = 0;
            } else if (phase == 999 && client.currentScreen == selectScreen) {
                if (++ticks < 10) return;
                ((net.minecraft.client.gui.widget.TextFieldWidget) get(selectScreen, "searchBox")).setText("A Backup");
                findButton(selectScreen, "worldvault.title").onPress();
                phase = 1000;
                ticks = 0;
            } else if (phase == 1000 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "worldvault.manage_worlds").onPress();
                phase = 1001;
                ticks = 0;
            } else if (phase == 1001 && client.currentScreen instanceof WorldBackupScreen screen) {
                scenarioWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Renamed sync", preference());
                require(mod.canSync(scenarioWorld), "Renamed cloud revision must be syncable");
                mod.syncWorld(screen, scenarioWorld);
                phase = 1002;
                ticks = 0;
            } else if (phase == 1002 && client.currentScreen instanceof WorldBackupScreen screen) {
                if (mod.manualStatus(scenarioWorld) != null) return;
                findButton(screen, "gui.done").onPress();
                phase = 1003;
                ticks = 0;
            } else if (phase == 1003 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "gui.done").onPress();
                phase = 1004;
                ticks = 0;
            } else if (phase == 1004 && client.currentScreen == selectScreen) {
                if (++ticks > 200) throw new IllegalStateException("Timed out waiting for the renamed world");
                String name = worldListName(selectScreen, preference().directory());
                if (!"Renamed World".equals(name)) return;
                System.out.println("WorldVault smoke: Cloud Saves sync refreshed the renamed world");
                Files.writeString(client.getLevelStorage().getSavesDirectory().resolve(preference().directory()).resolve("offline-progress.txt"), "keep both failure");
                publishCloud(10, "keep both failure");
                @SuppressWarnings("unchecked")
                java.util.Map<java.util.UUID, BackupStatus.Result> statuses = (java.util.Map<java.util.UUID, BackupStatus.Result>) get(mod, "checkedStatuses");
                statuses.clear();
                statuses.put(preference().worldId(), new BackupStatus.Result(BackupStatus.Kind.BOTH_CHANGED));
                replacedDirectory = FabricLoader.getInstance().getGameDir().resolve("worldvault/replaced");
                replacedAside = FabricLoader.getInstance().getGameDir().resolve("worldvault/replaced-smoke-backup");
                if (Files.exists(replacedAside)) throw new IllegalStateException("Stale replaced smoke backup was not recovered");
                if (Files.exists(replacedDirectory)) {
                    Files.move(replacedDirectory, replacedAside);
                    replacedBackupMoved = true;
                }
                Files.writeString(replacedDirectory, "keep-both swap fault");
                replacedSentinel = true;
                selectScreen = new net.minecraft.client.gui.screen.world.SelectWorldScreen(new TitleScreen());
                settings = new WorldVaultSettingsScreen(selectScreen);
                client.setScreen(selectScreen);
                phase = 1005;
                ticks = 0;
            } else if (phase == 1005 && client.currentScreen == selectScreen) {
                if (++ticks < 10) return;
                findButton(selectScreen, "worldvault.title").onPress();
                phase = 1006;
                ticks = 0;
            } else if (phase == 1006 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "worldvault.manage_worlds").onPress();
                phase = 1007;
                ticks = 0;
            } else if (phase == 1007 && client.currentScreen instanceof WorldBackupScreen screen) {
                scenarioWorld = new WorldVaultClient.WorldSetting(preference().directory(), "Keep both failure", preference());
                require(mod.canSync(scenarioWorld), "Keep both failure fixture must be syncable");
                mod.syncWorld(screen, scenarioWorld);
                phase = 1008;
                ticks = 0;
            } else if (phase == 1008 && client.currentScreen instanceof CloudConflictScreen screen) {
                findButton(screen, "worldvault.keep_both").onPress();
                phase = 1009;
                ticks = 0;
            } else if (phase == 1009 && client.currentScreen instanceof dev.worldvault.fabric.MessageScreen screen) {
                restoreReplacedFixture();
                findButton(screen, "gui.back").onPress();
                phase = 1010;
                ticks = 0;
            } else if (phase == 1010 && client.currentScreen instanceof WorldBackupScreen screen) {
                findButton(screen, "gui.done").onPress();
                phase = 1011;
                ticks = 0;
            } else if (phase == 1011 && client.currentScreen instanceof WorldVaultSettingsScreen screen) {
                findButton(screen, "gui.done").onPress();
                phase = 1012;
                ticks = 0;
            } else if (phase == 1012 && client.currentScreen == selectScreen) {
                if (++ticks > 200) throw new IllegalStateException("Timed out waiting for the failed Keep both copy");
                var copy = preferences.list(endpoint, WorldVaultClient.owner()).stream()
                        .filter(s -> !s.directory().equals(preference().directory())
                                && Files.isRegularFile(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt"))
                                && read(localWorld.getParent().resolve(s.directory()).resolve("offline-progress.txt")).equals("keep both failure"))
                        .findFirst().orElse(null);
                if (copy == null || !worldListContains(selectScreen, copy.directory())) return;
                System.out.println("WorldVault smoke: failed Keep both swap refreshed the preserved copy");
                verifyBackgroundLocks(client, preference().directory());
                phase = 1013;
                ticks = 0;
                require(openFromList(selectScreen), "Could not reopen the world for the quit scenario");
            } else if (phase == 1013 && client.currentScreen instanceof dev.worldvault.fabric.CloudConflictScreen screen) {
                findButton(screen, "worldvault.use_cloud").onPress();
            } else if (phase == 1013 && playing(client) && ++ticks > 20) {
                closeWindowInsideWorld(client);
            }
        } catch (Throwable error) { error.printStackTrace(); finish(client, "FAIL phase " + phase + ": " + error); }
    }

    private static String read(Path path) {
        try { return Files.readString(path); }
        catch (java.io.IOException e) { return ""; }
    }

    private Path marker(String directory) {
        return FabricLoader.getInstance().getGameDir().resolve("worldvault/save-failures").resolve(directory);
    }

    private static void copyTree(Path source, Path target) throws java.io.IOException {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else if (!path.getFileName().toString().equals("session.lock")) Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Background work must neither hide a world from Select World nor lose its own lock to vanilla's check. */
    private static void verifyBackgroundLocks(MinecraftClient client, String directory) throws Exception {
        var storage = client.getLevelStorage();
        try (var held = dev.worldvault.fabric.WorldLocks.open(directory)) {
            var listed = storage.loadSummaries(storage.getLevelList()).join().stream().filter(s -> s.getName().equals(directory)).findFirst();
            require(listed.isPresent(), "A background lock hid its world from Select World");
            require(!listed.get().isLocked(), "A background lock made its world unplayable");
            try (var second = storage.createSession(directory)) { throw new IllegalStateException("A held world was locked twice"); }
            catch (java.io.IOException expected) { }
        }
        var locking = java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 300; i++) {
                try (var held = dev.worldvault.fabric.WorldLocks.open(directory)) { }
                catch (Exception e) { throw new IllegalStateException("Listing worlds broke a background lock", e); }
            }
        });
        int lists = 0;
        do {
            require(storage.loadSummaries(storage.getLevelList()).join().stream().anyMatch(s -> s.getName().equals(directory)),
                    "A world disappeared while background locks changed");
            lists++;
        } while (!locking.isDone());
        locking.join();
        try (var free = storage.createSession(directory)) { }
        System.out.println("WorldVault smoke: listed worlds " + lists + " times during background locking");
    }

    private String worldListName(SelectWorldScreen screen, String directory) throws Exception {
        WorldListWidget list = (WorldListWidget) get(screen, "levelList");
        for (var entry : list.children()) {
            if (entry instanceof WorldListWidget.WorldEntry worldEntry) {
                var level = (net.minecraft.world.level.storage.LevelSummary) get(worldEntry, "level");
                if (level.getName().equals(directory)) return level.getDisplayName();
            }
        }
        return null;
    }

    private boolean worldListContains(SelectWorldScreen screen, String directory) throws Exception {
        WorldListWidget list = (WorldListWidget) get(screen, "levelList");
        for (var entry : list.children()) {
            if (entry instanceof WorldListWidget.WorldEntry worldEntry) {
                var level = (net.minecraft.world.level.storage.LevelSummary) get(worldEntry, "level");
                if (level.getName().equals(directory)) return true;
            }
        }
        return false;
    }

    private boolean openFromList(SelectWorldScreen screen) throws Exception {
        WorldListWidget list = (WorldListWidget) get(screen, "levelList");
        for (var entry : list.children()) {
            if (entry instanceof WorldListWidget.WorldEntry worldEntry) {
                var level = (net.minecraft.world.level.storage.LevelSummary) get(worldEntry, "level");
                if (level.getName().equals(localWorld.getFileName().toString())) { list.setSelected(entry); findButton(screen, "selectWorld.select").onPress(); return true; }
            }
        }
        return false;
    }

    /** Another device downloads the latest backup, changes it, and backs it up as WorldVault does now. */
    private void publishCloud(long number, String proof) throws Exception { publishCloud(number, proof, null); }
    private void publishCloud(long number, String proof, String displayName) throws Exception {
        Path source = cloudSource(number, proof, displayName);
        var sessions = new SessionManager(fixture.resolve("other-device"), endpoint, repository, new WorldArchive());
        try (var active = sessions.backupWorld(source, cloudRevision(number, displayName))) {
            active.publish();
            cloudFingerprint = active.fingerprint();
        }
        require(storedFormat(number) == 2, "The other device must store an incremental backup");
    }
    /** The same from a device that still runs 0.1.1, which stores the whole world in one archive. */
    private void publishOldCloud(long number, String proof) throws Exception {
        Path source = cloudSource(number, proof, null), captured = fixture.resolve("cloud-" + number + ".wva");
        Revision next = cloudRevision(number, null);
        try (var out = Files.newOutputStream(captured)) { cloudFingerprint = new WorldArchive().capture(source, next, out); }
        try (var lease = repository.lock(next.worldId())) { repository.publish(captured, next, number - 1, lease); }
        require(storedFormat(number) == 1, "The 0.1.1 device must store a full archive");
    }
    private Path cloudSource(long number, String proof, String displayName) throws Exception {
        Path source = fixture.resolve("cloud-source-" + number);
        WorldArchive.deleteTree(source);
        try (var lease = repository.lock(preference().worldId())) { repository.download(preference().worldId(), number - 1, source, lease); }
        if (displayName != null) {
            NbtCompound root = NbtIo.readCompressed(source.resolve("level.dat").toFile());
            root.getCompound("Data").putString("LevelName", displayName);
            NbtIo.writeCompressed(root, source.resolve("level.dat").toFile());
        }
        Files.writeString(source.resolve("cloud-proof.txt"), proof);
        return source;
    }
    private Revision cloudRevision(long number, String displayName) throws Exception {
        Revision previous = repository.inspect(preference().worldId(), number - 1);
        return displayName == null ? previous.next()
                : new Revision(previous.worldId(), number, displayName, previous.minecraftVersion(), previous.dataVersion(), previous.owner());
    }
    /** 1 for a full archive, 2 for an incremental backup, 0 if the NAS no longer has the revision. */
    private int storedFormat(long number) throws java.io.IOException {
        Path stored = fixture.resolve("main-nas/WorldVault/" + preference().worldId() + "/" + String.format("%020d", number) + ".wva");
        if (!Files.exists(stored)) return 0;
        try (var in = new java.io.DataInputStream(new java.util.zip.GZIPInputStream(Files.newInputStream(stored)))) { return in.readInt() - 0x57564130; }
    }
    private String restore(long number) throws Exception {
        Path restored = fixture.resolve("restored-" + preference().worldId() + "-" + number);
        try (var lease = repository.lock(preference().worldId())) { repository.download(preference().worldId(), number, restored, lease); }
        return new WorldArchive().fingerprint(restored);
    }
    private long worldSize() throws java.io.IOException { return new WorldArchive().scan(localWorld).stream().mapToLong(WorldManifest.Entry::size).sum(); }

    private static void assertDonePosition(OptionsScreen screen) {
        var done = findButton(screen, "gui.done");
        require(done.getWidth() == 200, "Cloud Saves must not resize Done");
        int offset = screen.height < 264 ? 168 : 192;
        require(done.getX() == screen.width / 2 - 100 && done.getY() == screen.height / 6 + offset,
                "Cloud Saves must not move Done horizontally or clip it");
    }

    private int focusWorld(WorldBackupScreen screen, WorldVaultClient mod) throws Exception {
        var worlds = ((java.util.List<?>) get(screen, "worlds")).stream().map(WorldVaultClient.WorldSetting.class::cast).toList();
        int index = -1;
        for (int i = 0; i < worlds.size(); i++) if (worlds.get(i).directory().equals(localWorld.getFileName().toString())) index = i;
        require(index >= 0, "Local test world is missing from management");
        int rows = Math.max(1, (screen.height - 122) / 48);
        while ((int) get(screen, "page") < index / rows) findButton(screen, "worldvault.next").onPress();
        while ((int) get(screen, "page") > index / rows) findButton(screen, "worldvault.previous").onPress();
        return 86 + (index % rows) * 48;
    }

    private void toggle(WorldBackupScreen screen, WorldVaultClient mod, String key) throws Exception {
        int row = focusWorld(screen, mod);
        screen.children().stream().filter(ButtonWidget.class::isInstance).map(ButtonWidget.class::cast)
                .filter(button -> button.getY() == row && button.getMessage().equals(Text.translatable(key)))
                .findFirst().orElseThrow().onPress();
    }

    /** While the world is paused or closed, the published revision must be exactly what a full read of it gives. */
    private void verifyPausedBackup(long revision) throws Exception {
        String expected = new WorldArchive().fingerprint(localWorld);
        require(preference().fingerprint().equals(expected), "Backup " + revision + " differs from the local world");
        require(restore(revision).equals(expected), "Published backup " + revision + " differs from the local world");
    }
    /** A pause must send every content the NAS did not have yet exactly once, and besides that only its small list of files. */
    private void verifySent(long revision) throws java.io.IOException {
        var stored = creationStore.sizes("WorldVault/" + preference().worldId() + "/objects");
        long added = stored.entrySet().stream().filter(file -> !storedBefore.containsKey(file.getKey())).mapToLong(java.util.Map.Entry::getValue).sum();
        long contents = creationStore.sentContents.getAndSet(0), other = creationStore.sent.getAndSet(0) - contents;
        System.out.println("WorldVault pause backup " + revision + " sent " + contents + " + " + other + " bytes for a world of " + worldSize() + " bytes");
        require(contents == added, "Pause backup " + revision + " sent " + contents + " bytes of world files, but only " + added + " were new");
        require(other < 100_000, "Pause backup " + revision + " sent " + other + " bytes besides world files");
        storedBefore = stored;
    }
    /** Flips the first byte of what the NAS stores for a file of the paused world, as a failing disk would. */
    private Path damageStored(Path file) throws Exception {
        byte[] data = Files.readAllBytes(file);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        Path stored;
        try (var paths = Files.walk(fixture.resolve("nas"))) { stored = paths.filter(path -> path.endsWith(hash)).findFirst().orElseThrow(); }
        data[0] ^= 1;
        Files.write(stored, data);
        return stored;
    }
    /** The world is closed and backed up, and the check of its NAS files that follows has released the world again. */
    private boolean quitFinished(WorldVaultClient mod) throws ReflectiveOperationException {
        var worker = (java.util.concurrent.ThreadPoolExecutor) get(mod, "worker");
        return !localServer.getThread().isAlive() && ((java.util.Map<?, ?>) get(mod, "saving")).isEmpty()
                && worker.getActiveCount() == 0 && worker.getQueue().isEmpty();
    }
    private void verifySpotCheck(MinecraftClient client) throws Exception {
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(repairable)));
        require(repairable.endsWith(hash), "Save & Quit did not repair a damaged NAS file");
        require(!Files.exists(unrepairable) && Files.isRegularFile(unrepairable.resolveSibling(unrepairable.getFileName() + ".damaged")), "A NAS file that cannot be repaired was not set aside");
        require(client.getToastManager().getToast(net.minecraft.client.toast.SystemToast.class, net.minecraft.client.toast.SystemToast.Type.WORLD_BACKUP) != null, "A NAS file that cannot be repaired was not reported");
        verifyPausedBackup(4);
    }
    /** The game unloads and saves the 400 chunks it made for the distant one a little later. After that it leaves the region alone. */
    private boolean distantRegionSaved() throws java.io.IOException {
        Path region = localWorld.resolve("region/r.6.6.mca");
        if (!Files.exists(region)) return false;
        java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(4096);
        try (var channel = java.nio.channels.FileChannel.open(region)) { while (header.hasRemaining() && channel.read(header) >= 0) { } }
        int chunks = 0;
        for (header.flip(); header.remaining() >= 4; ) if (header.getInt() != 0) chunks++;
        return chunks >= 400;
    }
    private Path savedIndex() {
        return FabricLoader.getInstance().getGameDir().resolve("worldvault/index").resolve(localWorld.getFileName().toString());
    }
    /** A hash that was reused is still the same object, so an equal stamp on another object means a needless read. */
    private void verifyReuse(WorldVaultClient mod) throws ReflectiveOperationException {
        var hashes = regionHashes(mod);
        int reused = 0;
        for (var hash : hashes.entrySet()) {
            Object before = hashesBefore.get(hash.getKey());
            if (hash.getValue() == before) reused++;
            else require(before == null || !get(before, "stamp").equals(get(hash.getValue(), "stamp")), "An unchanged region was read again: " + hash.getKey());
        }
        Path distant = localWorld.resolve("region/r.6.6.mca");
        require(hashes.get(distant) == hashesBefore.get(distant), "The distant region was read again");
        System.out.println("WorldVault reused " + reused + " of " + hashes.size() + " region hashes in " + localWorld.getFileName());
        hashesBefore = hashes;
    }
    private java.util.Map<Object, Object> regionHashes(WorldVaultClient mod) throws ReflectiveOperationException {
        var hashes = new java.util.HashMap<Object, Object>((java.util.Map<?, ?>) get(get(mod, "regions"), "known"));
        hashes.keySet().removeIf(file -> !((Path) file).startsWith(localWorld));
        return hashes;
    }
    private long regionWrites(WorldVaultClient mod) throws ReflectiveOperationException {
        Object writes = ((java.util.Map<?, ?>) get(get(mod, "regions"), "writes")).get(editedRegion);
        return writes == null ? 0 : (Long) writes;
    }

    private BackupPreferences.Setting preference() {
        return preferences.find(localWorld.getFileName().toString(), endpoint, WorldVaultClient.owner()).orElseThrow();
    }
    private static boolean playing(MinecraftClient client) { return client.world != null && client.player != null && client.getServer() != null; }
    private static void quit(MinecraftClient client) {
        client.world.disconnect();
        client.disconnect(new net.minecraft.client.gui.screen.MessageScreen(Text.translatable("menu.savingLevel")));
        client.setScreen(new TitleScreen());
    }
    private static void verifyCloudLayout(CreateWorldScreen screen) {
        var name = screen.children().stream().filter(net.minecraft.client.gui.widget.TextFieldWidget.class::isInstance)
                .map(net.minecraft.client.gui.widget.TextFieldWidget.class::cast).findFirst().orElseThrow();
        var controls = java.util.List.of(cyclingButton(screen, "selectWorld.gameMode"),
                cyclingButton(screen, "options.difficulty"), cyclingButton(screen, "selectWorld.allowCommands"), cloudSaveButton(screen));
        int x = screen.width / 2 - 105;
        require(name.getX() == x + 1 && name.getWidth() == 208 && name.getHeight() == 20, "World name must keep its vanilla size and x position");
        int y = name.getY() + 29;
        System.out.println("WorldVault layout screen " + screen.width + "x" + screen.height + " name x=" + name.getX() + " y=" + name.getY() + " w=" + name.getWidth());
        for (var control : controls) {
            require(control.getX() == x && control.getWidth() == 210 && control.getHeight() == 20, "Game controls must keep their vanilla size and x position");
            require(control.getY() == y, "Game controls must keep vanilla order and spacing, with Cloud Save below Allow Cheats");
            System.out.println("WorldVault layout " + control.getMessage().getString() + " x=" + control.getX() + " y=" + control.getY() + " w=" + control.getWidth());
            y += 28;
        }
    }
    private static CyclingButtonWidget<?> cyclingButton(CreateWorldScreen screen, String key) {
        return screen.children().stream().filter(CyclingButtonWidget.class::isInstance).map(w -> (CyclingButtonWidget<?>) w)
                .filter(button -> button.getMessage().getString().startsWith(Text.translatable(key).getString() + ":"))
                .findFirst().orElseThrow();
    }
    private static CyclingButtonWidget<?> cloudSaveButton(CreateWorldScreen screen) {
        return screen.children().stream().filter(CyclingButtonWidget.class::isInstance).map(w -> (CyclingButtonWidget<?>) w)
                .filter(button -> button.getMessage().getString().startsWith(Text.translatable("worldvault.cloud_save").getString() + ":"))
                .findFirst().orElseThrow();
    }
    private static ButtonWidget findButton(Screen screen, String key) {
        return screen.children().stream().filter(ButtonWidget.class::isInstance).map(ButtonWidget.class::cast)
                .filter(button -> button.getMessage().equals(Text.translatable(key))).findFirst().orElse(null);
    }
    private static void screenshot(MinecraftClient client, String name) throws java.io.IOException {
        client.setScreenAndRender(client.currentScreen);
        screenshotFrame(client, name);
    }
    private static void screenshotFrame(MinecraftClient client, String name) throws java.io.IOException {
        Path screenshots = FabricLoader.getInstance().getGameDir().resolve("screenshots");
        Files.createDirectories(screenshots);
        try (var image = net.minecraft.client.util.ScreenshotRecorder.takeScreenshot(client.getFramebuffer())) { image.writeTo(screenshots.resolve(name)); }
    }
    private static Object get(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
    private static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private void restoreReplacedFixture() throws java.io.IOException {
        if (replacedSentinel) {
            if (!Files.isRegularFile(replacedDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new java.io.IOException("Refusing to remove a non-file replaced path: " + replacedDirectory);
            }
            Files.delete(replacedDirectory);
            replacedSentinel = false;
        }
        if (replacedBackupMoved) {
            if (!Files.exists(replacedAside, LinkOption.NOFOLLOW_LINKS)) {
                throw new java.io.IOException("Replaced smoke backup is missing: " + replacedAside);
            }
            if (Files.exists(replacedDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new java.io.IOException("Refusing to overwrite an existing replaced path: " + replacedDirectory);
            }
            Files.move(replacedAside, replacedDirectory);
            replacedBackupMoved = false;
        }
    }

    private static void recoverReplaced(Path replaced, Path backup) throws java.io.IOException {
        if (Files.isRegularFile(replaced, LinkOption.NOFOLLOW_LINKS)) Files.delete(replaced);
        if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) Files.move(backup, replaced);
        if (!Files.exists(replaced, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(replaced);
    }

    private static void verifyReplacedRecovery() throws java.io.IOException {
        Path root = Files.createTempDirectory("worldvault-replaced-recovery");
        try {
            Path replaced = root.resolve("replaced");
            Path backup = root.resolve("replaced-smoke-backup");
            Files.createDirectories(backup);
            Files.writeString(backup.resolve("kept.txt"), "kept");
            Files.writeString(replaced, "sentinel");
            recoverReplaced(replaced, backup);
            require(Files.isDirectory(replaced) && Files.isRegularFile(replaced.resolve("kept.txt")), "Recovery did not restore a sentinel+backup fixture");
            require(!Files.exists(backup), "Recovery left the backup behind with a sentinel");

            Files.move(replaced, backup);
            recoverReplaced(replaced, backup);
            require(Files.isDirectory(replaced) && Files.isRegularFile(replaced.resolve("kept.txt")), "Recovery did not restore a backup-only fixture");
            require(!Files.exists(backup), "Recovery left the backup behind without a sentinel");
        } finally {
            WorldArchive.deleteTree(root);
        }
    }

    /** Closes the game from inside a world; the JVM must stay alive until that session is published. */
    private void closeWindowInsideWorld(MinecraftClient client) throws Exception {
        long before = repository.latest(preference().worldId());
        restoreReplacedFixture();
        Path result = FabricLoader.getInstance().getGameDir().resolve("smoke-result.txt");
        // Queued ahead of the final backup so the upload cannot win the race against process exit.
        ((java.util.concurrent.ExecutorService) get(WorldVaultClient.instance(), "worker")).execute(() -> {
            try {
                Thread.sleep(2000);
                com.mojang.blaze3d.systems.RenderSystem.recordRenderCall(() -> {
                    quitScreenShown = client.currentScreen instanceof dev.worldvault.fabric.QuitScreen;
                    try { screenshotFrame(client, "quit-finishing-backup.png"); }
                    catch (java.io.IOException e) { e.printStackTrace(); }
                });
                Thread.sleep(1000);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            String outcome;
            try {
                long after = repository.latest(preference().worldId());
                require(after > before, "Closing the window inside a world lost its final backup");
                require(quitScreenShown, "Quitting did not show transfer progress");
                require(preference().revision() == after, "Final backup was not confirmed before exit");
                outcome = "PASS";
            } catch (Throwable error) { outcome = "FAIL quit: " + error; }
            try { Files.writeString(result, outcome + "\n"); }
            catch (java.io.IOException error) { error.printStackTrace(); }
        }));
        phase = 99;
        client.scheduleStop();
    }

    private void finish(MinecraftClient client, String result) {
        phase = 99;
        String finalResult = result;
        try {
            restoreReplacedFixture();
        } catch (java.io.IOException error) {
            finalResult = result.startsWith("FAIL") ? result + "; cleanup failed: " + error : "FAIL cleanup: " + error;
        }
        try { Files.writeString(FabricLoader.getInstance().getGameDir().resolve("smoke-result.txt"), finalResult + "\n"); }
        catch (java.io.IOException error) { throw new IllegalStateException(error); }
        client.scheduleStop();
    }
}
