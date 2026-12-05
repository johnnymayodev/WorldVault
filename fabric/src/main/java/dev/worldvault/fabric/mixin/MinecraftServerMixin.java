package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    @Inject(method = "createCrashReport", at = @At("HEAD"))
    private static void worldvault$crashed(Throwable cause, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<net.minecraft.util.crash.CrashReport> cir) {
        if (WorldVaultClient.instance() != null) WorldVaultClient.instance().saveFailed();
    }

    @Redirect(method = "shutdown", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;close()V"))
    private void worldvault$closeWorld(net.minecraft.server.world.ServerWorld world) throws java.io.IOException {
        try { world.close(); }
        catch (java.io.IOException e) {
            if (WorldVaultClient.instance() != null) WorldVaultClient.vanillaSaveFailed(world.getServer().getSavePath(net.minecraft.util.WorldSavePath.ROOT));
            throw e;
        }
    }

    @Inject(method = "shutdown", at = @At("RETURN"))
    private void worldvault$closed(CallbackInfo ci) {
        if (WorldVaultClient.instance() != null) WorldVaultClient.instance().shutdownFinished((MinecraftServer) (Object) this);
    }
}
