package dev.worldvault.fabric;

import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

public final class CloudConflictScreen extends ConfirmScreen {
    private final Runnable cancel;
    public CloudConflictScreen(Runnable keepBoth, Runnable useCloud, Runnable cancel) {
        super(keep -> { if (keep) keepBoth.run(); else useCloud.run(); }, Text.translatable("worldvault.diverged"),
                Text.translatable("worldvault.diverged_hint"), Text.translatable("worldvault.keep_both"), Text.translatable("worldvault.use_cloud"));
        this.cancel = cancel;
    }
    @Override protected void addButtons(int y) {
        addButton(ButtonWidget.builder(yesText, b -> callback.accept(true)).dimensions(width / 2 - 155, y, 100, 20).build());
        addButton(ButtonWidget.builder(noText, b -> callback.accept(false)).dimensions(width / 2 - 50, y, 100, 20).build());
        addButton(ButtonWidget.builder(Text.translatable("gui.cancel"), b -> cancel.run()).dimensions(width / 2 + 55, y, 100, 20).build());
    }
    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        if (key == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) { cancel.run(); return true; }
        return super.keyPressed(key, scan, modifiers);
    }
}
