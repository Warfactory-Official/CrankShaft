package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.vk.VkContext;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.ShaderDefines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(RenderPipeline.class)
abstract class RenderPipelineDepthBoundsMixin {
    @ModifyReturnValue(method = "getColorTargetStates", at = @At("RETURN"))
    private List<ColorTargetState> flywheel$depthBoundsFormat(List<ColorTargetState> targets) {
        if (targets.size() != 1 || targets.getFirst() == null
                || targets.getFirst().format() != GpuFormat.RGBA32_FLOAT || !VkContext.isVulkanHost()) {
            return targets;
        }
        GpuFormat format = OitFramebuffer.depthBoundsFormat();
        if (format == GpuFormat.RGBA32_FLOAT) {
            return targets;
        }
        RenderPipeline pipeline = (RenderPipeline) (Object) this;
        ShaderDefines defines = pipeline.getShaderDefines();
        if (defines.flags().contains("OIT_DEPTH_BOUNDS") || defines.values().containsKey("OIT_DEPTH_BOUNDS")
                || pipeline == RenderPipelines.BLIT_DEPTH_BOUNDS || pipeline == RenderPipelines.OIT_DEPTH_BOUNDS_CULL
                || pipeline == RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS) {
            ColorTargetState target = targets.getFirst();
            return List.of(new ColorTargetState(target.blendFunction(), format, target.writeMask()));
        }
        return targets;
    }
}
