package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultSettingsScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.OptionsScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OptionsScreen.class)
public abstract class OptionsScreenMixin extends Screen {
    protected OptionsScreenMixin(Text title) { super(title); }
    @Inject(method = "init", at = @At("TAIL"))
    private void worldvault$addSettings(CallbackInfo ci) {
        addDrawableChild(ButtonWidget.builder(Text.translatable("worldvault.title"), b ->
                client.setScreen(new WorldVaultSettingsScreen(this))).dimensions(width - 108, 8, 100, 20).build());
    }
}
