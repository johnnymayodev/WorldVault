package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.server.integrated.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/integrated/IntegratedServer;saveAll(ZZZ)Z"))
    private boolean worldvault$pauseSave(IntegratedServer server, boolean suppressLogs, boolean flush, boolean force) {
        WorldVaultClient mod = WorldVaultClient.instance();
        boolean snapshot = mod != null && mod.pauseSnapshotDue(server);
        boolean saved = server.saveAll(suppressLogs, flush || snapshot, force);
        if (snapshot) mod.pauseSaved(server, saved);
        return saved;
    }
}
