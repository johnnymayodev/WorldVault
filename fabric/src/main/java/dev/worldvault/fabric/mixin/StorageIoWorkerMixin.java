package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.world.storage.StorageIoWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.nio.file.Path;

@Mixin(StorageIoWorker.class)
public abstract class StorageIoWorkerMixin {
    @Unique private Path worldvault$directory;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void worldvault$captureDirectory(Path directory, boolean dsync, String name, CallbackInfo ci) {
        worldvault$directory = directory;
    }

    @Inject(method = "write", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;completeExceptionally(Ljava/lang/Throwable;)Z", remap = false))
    private void worldvault$chunkWriteFailure(CallbackInfo ci) {
        if (worldvault$directory != null) WorldVaultClient.vanillaSaveFailed(worldvault$directory);
    }

    @Inject(method = "close", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V", remap = false))
    private void worldvault$storageCloseFailure(CallbackInfo ci) {
        if (worldvault$directory != null) WorldVaultClient.vanillaSaveFailed(worldvault$directory);
    }
}
