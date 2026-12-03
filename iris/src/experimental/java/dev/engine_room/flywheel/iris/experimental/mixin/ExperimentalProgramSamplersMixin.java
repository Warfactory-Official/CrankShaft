package dev.engine_room.flywheel.iris.experimental.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;

@Mixin(ProgramSamplers.class)
abstract class ExperimentalProgramSamplersMixin {
    // Validate pack buffers against the overridable layout, which a guest program narrows.
    @WrapOperation(method = "finish", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/samplers/PackSamplers;getBufferBindings(Lnet/irisshaders/iris/pipeline/transform/ShaderResourceLayout;)Ljava/util/Map;"))
    private Map<String, List<GpuBufferSlice>> flywheel$packBuffers(PackSamplers pack, ShaderResourceLayout _,
                                                                   Operation<Map<String, List<GpuBufferSlice>>> original) {
        return original.call(pack, ((ProgramSamplers) (Object) this).getLayout());
    }
}
