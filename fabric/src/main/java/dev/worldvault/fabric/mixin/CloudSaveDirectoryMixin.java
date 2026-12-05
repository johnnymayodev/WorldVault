package dev.worldvault.fabric.mixin;

import dev.worldvault.core.BackupPreferences;
import dev.worldvault.fabric.WorldVaultClient;
import net.minecraft.client.gui.screen.world.WorldCreator;
import net.minecraft.util.PathUtil;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.nio.file.Path;
import java.util.regex.*;

@Mixin(WorldCreator.class)
public abstract class CloudSaveDirectoryMixin {
    @Shadow @Final private Path savesDirectory;
    @Unique private static final Pattern worldvault$numbered = Pattern.compile("^(.*) \\((\\d+)\\)$");

    @Inject(method = "toDirectoryName", at = @At("RETURN"), cancellable = true)
    private void worldvault$avoidRecordedDirectory(String worldName, CallbackInfoReturnable<String> cir) {
        try {
            BackupPreferences preferences = WorldVaultClient.instance().preferences();
            String directory = cir.getReturnValue();
            while (preferences.hasDirectory(directory)) {
                Matcher numbered = worldvault$numbered.matcher(directory);
                String next = numbered.matches() ? numbered.group(1) + " (" + (Integer.parseInt(numbered.group(2)) + 1) + ")" : directory + " (1)";
                directory = PathUtil.getNextUniqueName(savesDirectory, next, "");
            }
            cir.setReturnValue(directory);
        } catch (Exception ignored) { }
    }
}
