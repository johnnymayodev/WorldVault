package dev.worldvault.fabric;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

public final class TaskScreen extends VaultScreen {
    private volatile Text progress = Text.empty();
    public void progress(String phase, long bytes) {
        progress = Text.translatable("worldvault.progress." + phase, String.format(java.util.Locale.ROOT, "%.1f", bytes / 1048576.0));
    }
    public TaskScreen(String action) {
        super(null, action);
        description = Text.translatable("worldvault.transfer_hint");
    }
    @Override public boolean shouldCloseOnEsc() { return false; }
    @Override public void close() { }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, progress, width / 2, 60, 0xffffff);
    }
}
