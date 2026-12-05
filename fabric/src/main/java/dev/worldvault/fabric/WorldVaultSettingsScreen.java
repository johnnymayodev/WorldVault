package dev.worldvault.fabric;

import net.minecraft.client.gui.screen.Screen;

public final class WorldVaultSettingsScreen extends VaultScreen {
    public WorldVaultSettingsScreen(Screen parent) { super(parent, "worldvault.title"); }
    @Override protected void init() {
        int top = height / 2 - 30;
        button("worldvault.setup", width / 2 - 100, top, 200, () -> client.setScreen(new SetupScreen(this)));
        button("worldvault.manage_worlds", width / 2 - 100, top + 26, 200, () -> client.setScreen(new WorldBackupScreen(this)));
        button("gui.done", width / 2 - 100, height - 30, 200, this::close);
    }
}
