package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldLocks;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(LevelStorage.class)
public abstract class LevelStorageMixin {
    /** Inside the loadSummaries lambda, which drops a world from the list when this check throws. */
    @Redirect(method = "method_43418", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SessionLock;isLocked(Ljava/nio/file/Path;)Z"))
    private boolean worldvault$isLocked(Path world) throws IOException { return WorldLocks.isLocked(world); }
}
