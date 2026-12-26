package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Widens the texture units Minecraft's GL state cache tracks from 12 to those frontend pipelines bind: Improved
 * Transparency terrain alone takes 9, terrain overlays add theirs.
 */
@Mixin(GlStateManager.class)
abstract class GlStateManagerTextureUnitsMixin {
    // Compat with Iris: it raises the same count further, through the constant this argument loads.
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/util/stream/IntStream;range(II)Ljava/util/stream/IntStream;"), index = 1)
    private int flywheel$trackedTextureUnits(int units) {
        return Math.max(units, RenderPipelineCompiler.TEXTURE_UNITS);
    }
}
