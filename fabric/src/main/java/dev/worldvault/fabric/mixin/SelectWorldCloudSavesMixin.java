package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import dev.worldvault.fabric.WorldVaultSettingsScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.world.SelectWorldScreen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.TexturedButtonWidget;
import net.minecraft.client.gui.screen.world.WorldListWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SelectWorldScreen.class)
public abstract class SelectWorldCloudSavesMixin extends Screen {
    private static final Identifier WORLDS_ICON = new Identifier("worldvault", "textures/gui/cloud_saves.png");
    @Shadow private WorldListWidget levelList;

    protected SelectWorldCloudSavesMixin(Text title) { super(title); }

    @Inject(method = "init", at = @At("TAIL"))
    private void worldvault$addCloudSaves(CallbackInfo ci) {
        Text label = Text.translatable("worldvault.title");
        TexturedButtonWidget button = new TexturedButtonWidget(width / 2 + 104, 22, 20, 20,
                0, 0, 20, WORLDS_ICON, 20, 40,
                widget -> client.setScreen(new WorldVaultSettingsScreen(this)), label);
        button.setTooltip(Tooltip.of(label, null));
        addDrawableChild(button);
        if (WorldVaultClient.instance() != null && WorldVaultClient.instance().consumeSelectWorldRefresh())
            ((WorldListWidgetInvoker) levelList).worldvault$load();
    }
}
