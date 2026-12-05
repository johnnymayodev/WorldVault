package dev.worldvault.smoke.mixin;

import dev.worldvault.smoke.ChunkSaveFault;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkSerializer.class)
public abstract class ChunkSerializerFaultMixin {
    @Inject(method = "serialize", at = @At("HEAD"))
    private static void worldvault$failSerialization(ServerWorld world, Chunk chunk, CallbackInfoReturnable<NbtCompound> cir) {
        if (ChunkSaveFault.fail) throw new IllegalStateException("Injected chunk serialization failure");
    }
}
