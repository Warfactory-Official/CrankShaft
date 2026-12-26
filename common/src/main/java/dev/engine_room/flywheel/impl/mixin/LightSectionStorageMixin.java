package dev.engine_room.flywheel.impl.mixin;

import dev.engine_room.flywheel.impl.light.LightStorageMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.BlockLightSectionStorage;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin({BlockLightSectionStorage.class, SkyLightSectionStorage.class})
abstract class LightSectionStorageMixin {
    @Redirect(method = "<init>", at = @At(value = "NEW", target = "it/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap"))
    private static Long2ObjectOpenHashMap<DataLayer> flywheel$lightSections() {
        return LightStorageMaps.sections();
    }
}
