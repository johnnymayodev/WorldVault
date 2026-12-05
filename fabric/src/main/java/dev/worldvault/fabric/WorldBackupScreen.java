package dev.worldvault.fabric;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.text.Text;
import dev.worldvault.core.BackupStatus;
import net.minecraft.client.gui.widget.ButtonWidget;
import java.util.*;

public final class WorldBackupScreen extends VaultScreen {
    private WorldVaultClient.Management management;
    private List<WorldVaultClient.WorldSetting> worlds;
    private final Map<UUID, BackupStatus.Result> statuses = new HashMap<>();
    private final Map<WorldVaultClient.WorldSetting, ButtonWidget> manualButtons = new HashMap<>();
    private final Map<UUID, Long> generations = new HashMap<>();
    private int checks;
    private boolean cloudLoaded;
    private boolean cloud;
    private int page;
    public WorldBackupScreen(Screen parent) { this(parent, 0, false); }
    private WorldBackupScreen(Screen parent, int page, boolean cloud) { super(parent, "worldvault.manage_worlds"); this.page = page; this.cloud = cloud; }

    @Override protected void init() {
        description = Text.translatable("worldvault.backup_hint");
        if (management == null) {
            WorldVaultClient.instance().task(parent, "worldvault.listing", () -> cloud ? WorldVaultClient.instance().management() : new WorldVaultClient.Management(WorldVaultClient.instance().worlds(), List.of(), ""), values -> {
                management = values; worlds = values.local(); cloudLoaded = cloud; client.setScreen(this);
            });
            return;
        }
        manualButtons.clear();
        button("worldvault.local_worlds", width / 2 - 155, 44, 150, () -> { cloud = false; page = 0; clearAndInit(); });
        button("worldvault.cloud_worlds", width / 2 + 5, 44, 150, () -> {
            if (cloudLoaded) { cloud = true; page = 0; clearAndInit(); }
            else WorldVaultClient.instance().task(this, "worldvault.listing", () -> WorldVaultClient.instance().management(), values -> {
                management = values; cloudLoaded = true; cloud = true; page = 0; client.setScreen(this);
            });
        });
        int rows = Math.max(1, (height - 122) / 48);
        int size = cloud ? management.cloud().size() : worlds.size();
        page = Math.min(page, Math.max(0, (size - 1) / rows));
        for (int i = page * rows; i < Math.min(size, (page + 1) * rows); i++) {
            if (cloud) {
                var remote = management.cloud().get(i);
                int y = 86 + (i % rows) * 48;
                button(remote.entry().damaged() ? "worldvault.cloud_damaged" : "worldvault.download", width / 2 - 155, y, remote.backup() == null ? 310 : 125,
                        () -> WorldVaultClient.instance().downloadCloud(this, remote)).active = !remote.entry().damaged();
                if (remote.backup() != null) {
                    String name = remote.entry().revision() == null ? remote.backup().directory() : remote.entry().revision().name();
                    button("worldvault.delete_backup", width / 2 - 24, y, 179, () -> client.setScreen(new ConfirmScreen(confirmed -> {
                        if (confirmed) WorldVaultClient.instance().deleteBackup(this, remote);
                        else client.setScreen(this);
                    }, Text.translatable("worldvault.delete_backup"), Text.translatable("worldvault.delete_confirmation", name + " (" + remote.backup().directory() + ")"))));
                }
                continue;
            }
            var world = worlds.get(i);
            var backup = world.backup();
            boolean enabled = backup != null && backup.enabled();
            int y = 86 + (i % rows) * 48;
            button(enabled ? "worldvault.backup_on" : "worldvault.backup_off", width / 2 - 155, y, enabled ? 90 : 125,
                    () -> WorldVaultClient.instance().toggleBackup(this, world)).setTooltip(Tooltip.of(Text.literal(world.directory())));
            if (enabled) {
                var manual = button("worldvault.backup_now", width / 2 - 59, y, 86, () -> {
                    if (WorldVaultClient.instance().syncSuggested(world)) WorldVaultClient.instance().syncWorld(this, world);
                    else WorldVaultClient.instance().backupNow(world);
                });
                updateManual(world, manual);
                manualButtons.put(world, manual);
            }
            if (backup != null && !enabled && backup.revision() > 0) {
                button("worldvault.delete_backup", width / 2 - 24, y, 179, () -> client.setScreen(new ConfirmScreen(confirmed -> {
                    if (confirmed) WorldVaultClient.instance().deleteBackup(this, world);
                    else client.setScreen(this);
                }, Text.translatable("worldvault.delete_backup"), Text.translatable("worldvault.delete_confirmation", world.name() + " (" + world.directory() + ")"))));
            }
        }
        if (page > 0) button("worldvault.previous", width / 2 - 155, height - 52, 100, () -> { page--; clearAndInit(); });
        if ((page + 1) * rows < size) button("worldvault.next", width / 2 + 55, height - 52, 100, () -> { page++; clearAndInit(); });
        refreshStatuses();
        button("gui.done", width / 2 - 100, height - 26, 200, this::close);
    }

    private void refreshStatuses() {
        if (cloud || worlds == null) return;
        int rows = Math.max(1, (height - 122) / 48);
        var visible = worlds.subList(page * rows, Math.min(worlds.size(), (page + 1) * rows)).stream()
                .filter(world -> world.backup() != null && world.backup().enabled()).toList();
        var mod = WorldVaultClient.instance();
        var needed = visible.stream().filter(world -> !statuses.containsKey(world.backup().worldId())
                || !Objects.equals(generations.get(world.backup().worldId()), mod.backupGeneration(world.backup().worldId()))).toList();
        if (needed.isEmpty()) return;
        for (var world : needed) statuses.put(world.backup().worldId(), new BackupStatus.Result(BackupStatus.Kind.CHECKING));
        for (var world : needed) generations.put(world.backup().worldId(), mod.backupGeneration(world.backup().worldId()));
        Map<UUID, Long> requested = new HashMap<>(generations);
        int request = checks;
        WorldVaultClient.instance().checkStatuses(needed, values -> {
            if (client.currentScreen != this || request != checks) return;
            for (var world : needed) {
                var backup = world.backup();
                if (WorldVaultClient.instance().endpoint() == null || !WorldVaultClient.instance().endpoint().identity().equals(backup.endpoint())
                        || !backup.owner().equals(client.getSession().getUuidOrNull())) continue;
                if (!Objects.equals(requested.get(backup.worldId()), generations.get(backup.worldId()))
                        || requested.get(backup.worldId()) != mod.backupGeneration(backup.worldId())) continue;
                var current = values.get(backup.worldId());
                if (current != null) statuses.put(backup.worldId(), current);
            }
        });
    }

    private void updateManual(WorldVaultClient.WorldSetting world, ButtonWidget button) {
        var mod = WorldVaultClient.instance();
        boolean sync = mod.syncSuggested(world);
        button.setMessage(Text.translatable(sync ? "worldvault.sync" : "worldvault.backup_now"));
        button.active = sync ? mod.canSync(world) : mod.canBackupNow(world);
        button.setTooltip(Tooltip.of(mod.manualHint(world)));
    }

    @Override public void tick() {
        super.tick();
        manualButtons.forEach(this::updateManual);
        refreshStatuses();
    }

    @Override public void removed() {
        checks++;
        statuses.clear();
        super.removed();
    }

    public void showLocalWorlds(List<WorldVaultClient.WorldSetting> values) {
        management = new WorldVaultClient.Management(values, List.of(), "");
        worlds = values;
        cloudLoaded = false;
        net.minecraft.client.MinecraftClient.getInstance().setScreen(this);
    }

    public WorldBackupScreen afterSync(WorldVaultClient.WorldSetting world) {
        var returned = afterToggle(world);
        returned.management = management;
        returned.worlds = worlds;
        returned.cloudLoaded = cloudLoaded;
        return returned;
    }

    public WorldBackupScreen afterToggle(WorldVaultClient.WorldSetting world) {
        var updated = new WorldBackupScreen(parent, page, cloud);
        updated.statuses.putAll(statuses);
        updated.generations.putAll(generations);
        if (world.backup() != null) updated.statuses.remove(world.backup().worldId());
        updated.statuses.entrySet().removeIf(entry -> entry.getValue().kind() == BackupStatus.Kind.CHECKING);
        return updated;
    }

    public void reload() { client.setScreen(new WorldBackupScreen(parent, page, cloud)); }

    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        if (management == null) return;
        if (cloud && !management.status().isEmpty()) context.drawCenteredTextWithShadow(textRenderer, Text.translatable(management.status()), width / 2, 80, 0xaaaaaa);
        if (!cloud && worlds.isEmpty()) context.drawCenteredTextWithShadow(textRenderer, Text.translatable("worldvault.no_worlds"), width / 2, 80, 0xaaaaaa);
        int rows = Math.max(1, (height - 122) / 48);
        int size = cloud ? management.cloud().size() : worlds.size();
        for (int i = page * rows; i < Math.min(size, (page + 1) * rows); i++) {
            String name;
            if (cloud) {
                var remote = management.cloud().get(i).entry();
                name = remote.revision() == null ? remote.worldId().toString() : remote.revision().name();
            } else {
                var world = worlds.get(i);
                name = world.name();
                if (world.backup() != null && world.backup().enabled()) {
                    var status = WorldVaultClient.instance().manualStatus(world);
                    if (status == null) status = statuses.getOrDefault(world.backup().worldId(), new BackupStatus.Result(BackupStatus.Kind.CHECKING));
                    String key = "worldvault.status." + status.kind().name().toLowerCase(Locale.ROOT);
                    Text label = Text.translatable(key);
                    int x = width / 2 + 33;
                    int y = 86 + (i % rows) * 48;
                    context.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(label.getString(), 122), x, y + 6, 0xaaaaaa);
                    if (mouseX >= x && mouseX < x + 122 && mouseY >= y && mouseY < y + 20) {
                        Text explanation = Text.translatable(key + "_hint");
                        if (!status.detail().isEmpty()) explanation = explanation.copy().append("\n").append(status.detail());
                        context.drawOrderedTooltip(textRenderer, textRenderer.wrapLines(explanation, 260), mouseX, mouseY);
                    }
                }
            }
            context.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(name, 310), width / 2 - 155, 72 + (i % rows) * 48, 0xffffff);
        }
    }
}
