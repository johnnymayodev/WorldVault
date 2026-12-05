package dev.worldvault.fabric;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;

public final class MessageScreen extends VaultScreen {
    private final Text message;
    private final Runnable retry;
    public MessageScreen(Screen parent, String title, Text message, Runnable retry) {
        super(parent, title); this.message = message; this.retry = retry;
    }
    @Override protected void init() {
        if (retry != null) button("worldvault.retry", width / 2 - 102, height - 30, 100, retry);
        button("gui.back", retry == null ? width / 2 - 50 : width / 2 + 2, height - 30, 100, this::close);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawTextWrapped(textRenderer, message, width / 2 - Math.min(200, width / 2 - 10), 58, Math.min(400, width - 20), 0xffffff);
    }
}
