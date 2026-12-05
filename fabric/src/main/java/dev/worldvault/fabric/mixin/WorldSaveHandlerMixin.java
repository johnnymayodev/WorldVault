package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.util.Util;
import net.minecraft.world.WorldSaveHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.io.File;

@Mixin(WorldSaveHandler.class)
public abstract class WorldSaveHandlerMixin {
    @Shadow @Final private File playerDataDir;

    @Inject(method = "savePlayerData", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V", remap = false))
    private void worldvault$playerDataFailure(CallbackInfo ci) {
        WorldVaultClient.vanillaSaveFailed(playerDataDir.toPath());
    }

    @Redirect(method = "savePlayerData", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/Util;backupAndReplace(Ljava/io/File;Ljava/io/File;Ljava/io/File;)V"))
    private void worldvault$playerDataReplacement(File current, File replacement, File backup) {
        Util.backupAndReplace(current, replacement, backup);
        if (replacement.exists() || !current.isFile()) WorldVaultClient.vanillaSaveFailed(current.toPath());
    }
}
