package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftClient.class)
public abstract class MinecraftClientMixin {
    @Shadow private IntegratedServer server;
    @Unique private IntegratedServer worldvault$disconnecting;
    @Inject(method = "startIntegratedServer", at = @At("HEAD"))
    private void worldvault$beginSaveSession(String levelName, LevelStorage.Session session,
                                             net.minecraft.resource.ResourcePackManager dataPackManager,
                                             net.minecraft.server.SaveLoader saveLoader, boolean newWorld, CallbackInfo ci) {
        if (WorldVaultClient.instance() != null) WorldVaultClient.instance().saveSessionStarted(session.getDirectoryName());
    }
    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screen/Screen;)V", at = @At("HEAD"))
    private void worldvault$beforeDisconnect(CallbackInfo ci) { worldvault$disconnecting = server; }
    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screen/Screen;)V", at = @At("RETURN"))
    private void worldvault$afterDisconnect(CallbackInfo ci) {
        if (WorldVaultClient.instance() != null) WorldVaultClient.instance().afterDisconnect(worldvault$disconnecting);
        worldvault$disconnecting = null;
    }
}
