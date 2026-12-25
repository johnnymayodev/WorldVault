package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.RegionBasedStorage;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.nio.file.Path;

@Mixin(RegionBasedStorage.class)
public abstract class RegionBasedStorageMixin {
    @Shadow @Final private Path directory;

    @Inject(method = "write", at = {@At("HEAD"), @At("RETURN")})
    private void worldvault$regionWritten(ChunkPos pos, NbtCompound chunk, CallbackInfo ci) {
        WorldVaultClient.regionWritten(directory.resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca"));
    }
}
