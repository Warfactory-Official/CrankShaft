package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.opengl.GlPipelineRecompiler;
import dev.engine_room.flywheel.backend.compile.NativeSpirv;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Native programs recompile for the engine's GLSL version: their engine stages need storage buffers, explicit
 * bindings and the packing built-ins that vanilla's GLSL 330 lacks.
 */
@Mixin(GlPipelineRecompiler.class)
abstract class GlPipelineRecompilerMixin {
    // The recompiler sets its GLSL version first.
    @ModifyArg(method = "decompileShader", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/util/spvc/Spvc;spvc_compiler_options_set_uint(JII)I", ordinal = 0), index = 2)
    private int flywheel$engineGlslVersion(int version, @Local(argsOnly = true) SpvModule module) {
        return NativeSpirv.recompiledGlslVersion(module, version);
    }
}
