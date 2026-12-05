package dev.worldvault.fabric.mixin;

import dev.worldvault.fabric.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.world.CreateWorldScreen;
import net.minecraft.client.toast.SystemToast;
import net.minecraft.text.Text;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.Optional;

@Mixin(CreateWorldScreen.class)
public abstract class CloudSaveCreationMixin implements CloudSaveChoice {
    @Unique private boolean worldvault$cloudSave;

    @Override public boolean worldvault$cloudSave() { return worldvault$cloudSave; }
    @Override public void worldvault$cloudSave(boolean enabled) { worldvault$cloudSave = enabled; }

    @Inject(method = "createSession", at = @At("HEAD"))
    private void worldvault$recheckDirectory(CallbackInfoReturnable<Optional<LevelStorage.Session>> cir) {
        CreateWorldScreen screen = (CreateWorldScreen) (Object) this;
        try {
            if (WorldVaultClient.instance().preferences().hasDirectory(screen.getWorldCreator().getWorldDirectoryName())) {
                screen.getWorldCreator().setWorldName(screen.getWorldCreator().getWorldName());
            }
        } catch (Exception ignored) { }
    }

    @Inject(method = "createSession", at = @At("RETURN"))
    private void worldvault$created(CallbackInfoReturnable<Optional<LevelStorage.Session>> cir) {
        if (!worldvault$cloudSave || cir.getReturnValue().isEmpty()) return;
        WorldVaultClient mod = WorldVaultClient.instance();
        try {
            if (!mod.connected()) throw new java.io.IOException("Connection is unavailable");
            mod.preferences().created(cir.getReturnValue().get().getDirectoryName(), mod.endpoint().identity(), WorldVaultClient.owner());
        } catch (Exception e) {
            worldvault$cloudSave = false;
            MinecraftClient client = MinecraftClient.getInstance();
            client.getToastManager().add(SystemToast.create(client, SystemToast.Type.WORLD_BACKUP,
                    Text.translatable("worldvault.create_failed"), Text.translatable("worldvault.create_failed_hint")));
        }
    }
}
