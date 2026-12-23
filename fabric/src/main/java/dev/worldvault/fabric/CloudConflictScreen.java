package dev.worldvault.fabric;

import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

public final class CloudConflictScreen extends ConfirmScreen {
    private final Runnable cancel;
    public CloudConflictScreen(Runnable keepBoth, Runnable useCloud, Runnable cancel) {
        this("worldvault.diverged", "worldvault.diverged_hint", "worldvault.keep_both", keepBoth, "worldvault.use_cloud", useCloud, cancel);
    }
    private CloudConflictScreen(String title, String hint, String first, Runnable onFirst, String second, Runnable onSecond, Runnable cancel) {
        super(yes -> { if (yes) onFirst.run(); else onSecond.run(); }, Text.translatable(title), Text.translatable(hint),
                Text.translatable(first), Text.translatable(second));
        this.cancel = cancel;
    }
    public static CloudConflictScreen busy(Runnable retry, Runnable play, Runnable cancel) {
        return new CloudConflictScreen("worldvault.busy", "worldvault.busy_hint", "worldvault.try_again", retry, "worldvault.play_anyway", play, cancel);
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
