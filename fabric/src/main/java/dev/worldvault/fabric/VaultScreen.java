package dev.worldvault.fabric;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

public class VaultScreen extends Screen {
    protected final Screen parent;
    protected Text description = Text.empty();

    public VaultScreen(Screen parent, String title) { super(Text.translatable(title)); this.parent = parent; }

    protected ButtonWidget button(String key, int x, int y, int width, Runnable action) {
        return addDrawableChild(ButtonWidget.builder(Text.translatable(key), b -> action.run()).dimensions(x, y, width, 20).build());
    }

    @Override public void close() { client.setScreen(parent); }

    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 12, 0xffffff);
        context.drawCenteredTextWithShadow(textRenderer, description, width / 2, 28, 0xaaaaaa);
        super.render(context, mouseX, mouseY, delta);
    }
}
