package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.server.integrated.IntegratedServerLoader;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(IntegratedServerLoader.class)
public abstract class IntegratedServerLoaderMixin {
    @Unique private boolean worldvault$bypass;
    @Inject(method = "start(Lnet/minecraft/client/gui/screen/Screen;Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true)
    private void worldvault$prepareOpen(Screen parent, String directory, CallbackInfo ci) {
        if (worldvault$bypass) { worldvault$bypass = false; return; }
        var mod = WorldVaultClient.instance();
        if (mod != null && mod.syncEnabled(directory)) {
            ci.cancel();
            mod.prepareOpen(parent, directory, () -> {
                worldvault$bypass = true;
                ((IntegratedServerLoader) (Object) this).start(parent, directory);
            });
        }
    }
}
