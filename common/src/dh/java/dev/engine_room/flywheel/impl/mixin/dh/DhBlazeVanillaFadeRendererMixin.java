#if DH >= 3.3.5
package dev.engine_room.flywheel.impl.mixin.dh335;
#else
package dev.engine_room.flywheel.impl.mixin.dh334;
#endif

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeVanillaFadeRenderer;
#if DH >= 3.3.5
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
#else
import com.seibel.distanthorizons.core.render.RenderParams;
#endif
import dev.engine_room.flywheel.impl.compat.DistantHorizonsFade;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlazeVanillaFadeRenderer.class)
abstract class DhBlazeVanillaFadeRendererMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void flywheel$prepareFadeMask(#if DH >= 3.3.5 DhApiRenderParam #else RenderParams #endif params,
                                          CallbackInfo _) {
        DistantHorizonsFade.prepare(params);
    }

    // The fade overwrites every drawn pixel past its band with LoD colour, far entities included.
    @ModifyExpressionValue(method = "render", at = @At(value = "INVOKE",
            #if MC >= 26.3
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;getDepthTexture()Lcom/mojang/renderpearl/api/textures/GpuTexture;"))
            #else
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;getDepthTexture()Lcom/mojang/blaze3d/textures/GpuTexture;"))
            #endif
    private GpuTexture flywheel$fadeMask(GpuTexture _) {
        return DistantHorizonsFade.mask();
    }
}
