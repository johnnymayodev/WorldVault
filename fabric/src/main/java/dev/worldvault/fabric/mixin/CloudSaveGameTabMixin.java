package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.*;
import net.minecraft.client.gui.screen.world.CreateWorldScreen;
import net.minecraft.client.gui.tab.GridScreenTab;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.*;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.client.gui.screen.world.CreateWorldScreen$GameTab")
public abstract class CloudSaveGameTabMixin extends GridScreenTab {
    private CloudSaveGameTabMixin() {
        super(Text.empty());
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void worldvault$addCloudSave(CreateWorldScreen screen, CallbackInfo ci) {
        CloudSaveChoice choice = (CloudSaveChoice) screen;
        CyclingButtonWidget<Boolean> cloud = CyclingButtonWidget.onOffBuilder(choice.worldvault$cloudSave())
                .build(0, 0, 210, 20, Text.translatable("worldvault.cloud_save"), (button, value) -> choice.worldvault$cloudSave(value));
        cloud.active = WorldVaultClient.instance().connected();
        if (!cloud.active) cloud.setTooltip(Tooltip.of(Text.translatable("worldvault.cloud_save_setup")));
        grid.add(cloud, 4, 0);
    }
}
