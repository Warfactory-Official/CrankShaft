package dev.engine_room.flywheel.iris.experimental.mixin;

import dev.engine_room.flywheel.iris.compile.NativeDepth;
import net.irisshaders.iris.gl.sampler.GlSampler;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL14C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * A native-depth pack's hardware shadow comparisons follow its reversed shadow depth. Only the per-pack sampler cache
 * creates GL samplers, each on first use under its pack.
 */
@Mixin(GlSampler.class)
abstract class ExperimentalNativeGlShadowSamplersMixin {
    @ModifyArg(method = "createGlSampler", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/gl/IrisRenderSystem;samplerParameteri(III)V"), index = 2)
    private int flywheel$reversedCompare(int _, int parameter, int value) {
        return parameter == GL14C.GL_TEXTURE_COMPARE_FUNC && NativeDepth.active() ? GL11C.GL_GEQUAL : value;
    }
}
