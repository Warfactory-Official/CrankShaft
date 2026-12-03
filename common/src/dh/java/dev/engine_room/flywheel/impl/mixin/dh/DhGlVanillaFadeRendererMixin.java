#if DH >= 3.3.5
package dev.engine_room.flywheel.impl.mixin.dh335;
#else
package dev.engine_room.flywheel.impl.mixin.dh334;
#endif

import com.seibel.distanthorizons.common.render.openGl.postProcessing.fade.GlVanillaFadeRenderer;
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

@Mixin(GlVanillaFadeRenderer.class)
abstract class DhGlVanillaFadeRendererMixin {
    // Before its raw GL state; GlDhVanillaFadeShader samples the result.
    @Inject(method = "render", at = @At("HEAD"))
    private void flywheel$prepareFadeMask(#if DH >= 3.3.5 DhApiRenderParam #else RenderParams #endif params,
                                          CallbackInfo _) {
        DistantHorizonsFade.prepare(params);
    }
}
