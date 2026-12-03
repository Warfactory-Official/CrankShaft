package dev.engine_room.flywheel.iris.experimental.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.iris.experimental.GuestProgramSamplers;
import net.irisshaders.iris.opengl.GlShaderBindings;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;

@Mixin(GlShaderBindings.class)
abstract class ExperimentalGlShaderBindingsMixin {
    @WrapOperation(method = "bind", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/samplers/PackSamplers;getBufferBindings(Lnet/irisshaders/iris/pipeline/transform/ShaderResourceLayout;)Ljava/util/Map;"))
    private Map<String, List<GpuBufferSlice>> flywheel$packBuffers(PackSamplers pack, ShaderResourceLayout layout,
                                                                   Operation<Map<String, List<GpuBufferSlice>>> original,
                                                                   @Local(argsOnly = true) ProgramSamplers resources) {
        return original.call(pack, resources instanceof GuestProgramSamplers ? resources.getLayout() : layout);
    }
}
