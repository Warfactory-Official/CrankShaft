package dev.engine_room.flywheel.iris.experimental.mixin;

import dev.engine_room.flywheel.impl.BackendManagerImpl;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.shaderpack.IdMap;
import net.irisshaders.iris.shaderpack.properties.PackDirectives;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.FrameUpdateNotifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CommonUniforms.class)
abstract class ExperimentalCommonUniformsMixin {
    // Pack programs read it from the frame uniforms; their draw uniforms are never evaluated per frame.
    @Inject(method = "addNonDynamicUniforms", at = @At("RETURN"))
    private static void flywheel$deferredEnabled(UniformHolder uniforms, IdMap _, PackDirectives _,
                                                 FrameUpdateNotifier _, CallbackInfo _) {
        uniforms.uniform1b(UniformUpdateFrequency.PER_FRAME, "flw_oitActive", BackendManagerImpl::isBackendOn);
    }
}
