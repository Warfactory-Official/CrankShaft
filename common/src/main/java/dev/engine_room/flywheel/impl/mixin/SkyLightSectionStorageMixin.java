package dev.engine_room.flywheel.impl.mixin;

import dev.engine_room.flywheel.impl.light.LightStorageMaps;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SkyLightSectionStorage.class)
abstract class SkyLightSectionStorageMixin {
    @Redirect(method = "<init>", at = @At(value = "NEW", target = "it/unimi/dsi/fastutil/longs/Long2IntOpenHashMap"))
    private static Long2IntOpenHashMap flywheel$skyColumns() {
        return LightStorageMaps.columns();
    }
}
