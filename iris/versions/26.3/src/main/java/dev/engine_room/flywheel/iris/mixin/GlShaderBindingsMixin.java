package dev.engine_room.flywheel.iris.mixin;

#if MC >= 26.4
import dev.engine_room.flywheel.iris.GlProgramBuffers;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Redirect;
#else
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
#endif
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import net.irisshaders.iris.opengl.GlShaderBindings;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;

@Mixin(GlShaderBindings.class)
abstract class GlShaderBindingsMixin {
    #if MC >= 26.4
    @Unique
    private GlProgramBuffers flywheel$buffers;

    @Redirect(method = "bind", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/samplers/PackSamplers;getBufferBindings(Lnet/irisshaders/iris/pipeline/transform/ShaderResourceLayout;)Ljava/util/Map;"))
    private Map<String, List<GpuBufferSlice>> flywheel$packBuffers(PackSamplers pack, ShaderResourceLayout layout,
                                                                   @Local(argsOnly = true) ProgramSamplers resources) {
        var packLayout = resources instanceof GuestProgramSamplers ? resources.getLayout() : layout;
        if (flywheel$buffers == null || flywheel$buffers.packLayout() != packLayout) {
            flywheel$buffers = new GlProgramBuffers(layout, packLayout);
        }
        return flywheel$buffers.prepare(pack);
    }

    @Redirect(method = "bind", at = @At(value = "INVOKE", target = "Ljava/util/Map;putAll(Ljava/util/Map;)V"))
    private void flywheel$drawBuffers(Map<String, List<GpuBufferSlice>> _, Map<String, List<GpuBufferSlice>> draw) {
        flywheel$buffers.merge(draw);
    }

    @Redirect(method = "bind", at = @At(value = "INVOKE", target = "Ljava/util/List;of(Ljava/lang/Object;)Ljava/util/List;"))
    private List<GpuBufferSlice> flywheel$frameBuffer(Object slice) {
        return flywheel$buffers.frame((GpuBufferSlice) slice);
    }
    #else
    @WrapOperation(method = "bind", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/samplers/PackSamplers;getBufferBindings(Lnet/irisshaders/iris/pipeline/transform/ShaderResourceLayout;)Ljava/util/Map;"))
    private Map<String, List<GpuBufferSlice>> flywheel$packBuffers(PackSamplers pack, ShaderResourceLayout layout,
                                                                   Operation<Map<String, List<GpuBufferSlice>>> original,
                                                                   @Local(argsOnly = true) ProgramSamplers resources) {
        return original.call(pack, resources instanceof GuestProgramSamplers ? resources.getLayout() : layout);
    }
    #endif
}
