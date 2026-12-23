package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.*;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import java.io.*;
import java.nio.file.Path;

@Mixin(LevelStorage.Session.class)
public abstract class LevelSessionMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SessionLock;create(Ljava/nio/file/Path;)Lnet/minecraft/world/level/storage/SessionLock;"))
    private SessionLock worldvault$lock(Path world) throws IOException { return WorldLocks.create(world); }

    @Redirect(method = "backupLevelDataFile(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
            at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V", remap = false))
    private void worldvault$metadataFailure(org.slf4j.Logger logger, String message, Object world, Object cause) {
        if (world instanceof File directory) WorldVaultClient.vanillaSaveFailed(directory.toPath());
        logger.error(message, world, cause);
    }

    @Redirect(method = "backupLevelDataFile(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;backupAndReplace(Ljava/io/File;Ljava/io/File;Ljava/io/File;)V"))
    private void worldvault$metadataReplacement(File current, File replacement, File backup) {
        Util.backupAndReplace(current, replacement, backup);
        if (replacement.exists() || !current.isFile()) WorldVaultClient.vanillaSaveFailed(current.toPath());
    }
}
