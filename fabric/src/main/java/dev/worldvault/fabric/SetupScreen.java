package dev.worldvault.fabric;

import dev.worldvault.smb.SmbEndpoint;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;
import java.util.*;

public final class SetupScreen extends VaultScreen {
    private final List<TextFieldWidget> fields = new ArrayList<>();
    private final List<String> labels = List.of("host", "share", "subfolder", "username", "domain", "password");
    private boolean encryption;
    private final Runnable afterConnect;
    public SetupScreen(Screen parent) { this(parent, null); }
    public SetupScreen(Screen parent, Runnable afterConnect) {
        super(parent, "worldvault.setup"); this.afterConnect = afterConnect;
    }

    @Override protected void init() {
        List<String> old = fields.stream().map(TextFieldWidget::getText).toList();
        fields.clear();
        SmbEndpoint saved = WorldVaultClient.instance().endpoint();
        List<String> values = old.isEmpty()
                ? saved == null ? List.of("", "", "", "", "", "")
                : List.of(saved.host(), saved.share(), saved.subfolder(), saved.username(), saved.domain(), "") : old;
        if (old.isEmpty() && saved != null) encryption = saved.encryptionRequired();
        int top = Math.max(40, height / 2 - 104);
        for (int i = 0; i < labels.size(); i++) {
            TextFieldWidget field = new TextFieldWidget(textRenderer, width / 2 - 20, top + i * 24, 160, 20,
                    Text.translatable("worldvault." + labels.get(i)));
            field.setMaxLength(256);
            field.setText(values.get(i));
            if (i == 5) {
                field.setRenderTextProvider((value, first) -> Text.literal("*".repeat(value.length())).asOrderedText());
                if (saved != null && WorldVaultClient.instance().connected()) field.setPlaceholder(Text.translatable("worldvault.password_saved"));
            }
            fields.add(addDrawableChild(field));
        }
        button(encryption ? "worldvault.encryption_on" : "worldvault.encryption_off", width / 2 - 140, top + 148, saved == null ? 280 : 178, () -> {
            encryption = !encryption; clearAndInit();
        });
        if (saved != null) button("worldvault.forget", width / 2 + 42, top + 148, 98, () -> WorldVaultClient.instance().forget(parent));
        button("worldvault.test_connect", width / 2 - 140, top + 172, 178, this::connect);
        button("gui.back", width / 2 + 42, top + 172, 98, this::close);
        setInitialFocus(fields.get(0));
    }

    private void connect() {
        try {
            SmbEndpoint endpoint = new SmbEndpoint(fields.get(0).getText().trim(), fields.get(1).getText().trim(),
                    fields.get(2).getText().trim().replace('\\', '/'), fields.get(3).getText(), fields.get(4).getText(), encryption);
            char[] password = fields.get(5).getText().toCharArray();
            fields.get(5).setText("");
            WorldVaultClient.instance().connect(this, endpoint, password,
                    afterConnect == null ? () -> client.setScreen(parent) : afterConnect);
        } catch (IllegalArgumentException e) { client.setScreen(new MessageScreen(this, "worldvault.error", Text.literal(e.getMessage()), null)); }
    }

    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        for (int i = 0; i < fields.size(); i++) context.drawTextWithShadow(textRenderer,
                Text.translatable("worldvault." + labels.get(i)), width / 2 - 140, fields.get(i).getY() + 6, 0xffffff);
    }
}
