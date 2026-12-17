package dev.engine_room.flywheel.impl.mixin;

import com.seibel.distanthorizons.common.render.openGl.GlDhTerrainRenderer;
import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import dev.engine_room.flywheel.impl.compat.NativeWaterRenderer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

// DH's GL engine draws its own program into the layer, on GL only.
@Mixin(GlDhTerrainRenderer.class)
abstract class DhGlWaterRendererMixin implements NativeWaterRenderer {
    @Override
    public boolean flywheel$waterReady() {
        return true;
    }

    @Override
    public @Nullable NativeLayerSource flywheel$layerSource() {
        return null;
    }
}
