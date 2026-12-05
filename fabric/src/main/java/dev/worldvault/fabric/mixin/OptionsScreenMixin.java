package dev.worldvault.fabric.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.worldvault.fabric.WorldVaultSettingsScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.OptionsScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.GridWidget;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OptionsScreen.class)
public abstract class OptionsScreenMixin extends Screen {
    protected OptionsScreenMixin(Text title) { super(title); }

    @Inject(method = "init", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/widget/GridWidget$Adder;add(Lnet/minecraft/client/gui/widget/Widget;ILnet/minecraft/client/gui/widget/Positioner;)Lnet/minecraft/client/gui/widget/Widget;"))
    private void worldvault$addCloudSaves(CallbackInfo ci, @Local GridWidget.Adder adder) {
        adder.add(ButtonWidget.builder(Text.translatable("worldvault.cloud_saves_button"),
                b -> client.setScreen(new WorldVaultSettingsScreen(this))).build());
    }

    @ModifyArg(method = "init", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/widget/EmptyWidget;ofHeight(I)Lnet/minecraft/client/gui/widget/EmptyWidget;"), index = 0)
    private int worldvault$shrinkSpacer(int height) {
        return this.height < 264 ? 2 : height;
    }
}
