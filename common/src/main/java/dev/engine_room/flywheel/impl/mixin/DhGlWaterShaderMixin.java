package dev.engine_room.flywheel.impl.mixin;

import com.seibel.distanthorizons.common.render.openGl.terrain.GlDhTerrainShaderProgram;
import dev.engine_room.flywheel.impl.compat.NativeLodWater;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GlDhTerrainShaderProgram.class)
abstract class DhGlWaterShaderMixin {
    // Native setup binds DH's own framebuffer; the water layer replaces it.
    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/lwjgl/ILWJGLService;glDrawElements(IIII)V"))
    private void flywheel$waterLayer(CallbackInfo ci) {
        NativeLodWater.bindLayer();
    }

    @Inject(method = "free", at = @At("HEAD"))
    private void flywheel$releaseWater(CallbackInfo ci) {
        NativeLodWater.releaseDh();
    }
}
