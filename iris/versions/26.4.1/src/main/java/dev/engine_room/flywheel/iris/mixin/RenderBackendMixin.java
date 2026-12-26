package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.iris.IrisPassDescriptors;
import net.irisshaders.iris.backend.RenderBackend;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;
import java.util.function.Supplier;

@Mixin(RenderBackend.class)
interface RenderBackendMixin {
    @WrapMethod(method = "describeRenderPass")
    private static RenderPassDescriptor flywheel$describe(Supplier<String> label, List<GpuTextureView> colors,
                                                         @Nullable GpuTextureView depth, RenderPass.RenderArea area,
                                                         Operation<RenderPassDescriptor> original) {
        return IrisPassDescriptors.describe(label, colors, depth, area, original);
    }
}
