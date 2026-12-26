package dev.engine_room.flywheel.iris.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RenderRegion.class)
public interface ShadowRenderRegionAccessor {
    @Accessor("sections")
    RenderSection[] flywheel$getSections();
}
