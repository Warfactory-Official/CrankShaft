package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer;
import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.far.VkNativeWater;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.NativeWaterRenderer;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlazeDhTerrainRenderer.class)
abstract class DhBlazeWaterRendererMixin implements NativeWaterRenderer {
    @Shadow
    private RenderPipeline transparentPipeline;
    @Unique
    private @Nullable NativeLayerSource flywheel$layer;
    @Unique
    private @Nullable RenderPipeline flywheel$layerPipeline;
    // The format of the depth the host's layer copies, set with the layer source.
    @Unique
    private int flywheel$depthFormat;

    // GL draws the native pipeline itself.
    @Override
    public boolean flywheel$waterReady() {
        return !VkContext.isVulkanHost()
                || flywheel$layer != null && VkNativeWater.layerReady(flywheel$layer, flywheel$depthFormat);
    }

    @Override
    public @Nullable NativeLayerSource flywheel$layerSource() {
        return flywheel$layer;
    }

    // Capture only after an ordinary host draw has requested its pipeline; preflight adds no synchronous native link.
    @Inject(method = "render", at = @At("RETURN"))
    private void flywheel$captureWater(DhApiRenderParam params, EDhApiTerrainRenderPass pass,
                                       IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> buffers,
                                       CallbackInfo ci) {
        if (pass == EDhApiTerrainRenderPass.TRANSPARENT) flywheel$captureWater(params);
    }

    @Unique
    private void flywheel$captureWater(DhApiRenderParam params) {
        if (ShadersModHelper.isShaderPackInUse() || !VkContext.isVulkanHost()) return;
        flywheel$depthFormat = VkContext.colorFormat(DistantHorizonsCompat.farHost(params).depth());
        if (flywheel$layerPipeline == transparentPipeline) return;
        var programs = VkPrograms.get();
        if (flywheel$layer != null && programs != null) programs.farPipelines().release(flywheel$layer);
        flywheel$layer = NativeLayerSource.of("dh/blaze-water", transparentPipeline);
        flywheel$layerPipeline = transparentPipeline;
    }
}
