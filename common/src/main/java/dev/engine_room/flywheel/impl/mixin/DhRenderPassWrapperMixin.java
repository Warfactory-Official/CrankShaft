package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
#if MC >= 26.4
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
#endif
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.IDhBlazeTexture;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeUniformBufferWrapper;
import dev.engine_room.flywheel.backend.engine.far.NativeLayerDraws;
import dev.engine_room.flywheel.impl.compat.NativeLodWater;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * A pass opened while {@link NativeLodWater#capturing} records its draw calls instead of opening: the native water
 * layer replays them later with the native pipeline rebuilt.
 */
@Mixin(RenderPassWrapper.class)
abstract class DhRenderPassWrapperMixin {
    // Spelled out: "<init>" alone selects no target here.
    @Unique
    private static final String CTOR = "<init>(Ljava/util/function/Supplier;"
            + "Lcom/seibel/distanthorizons/common/render/blaze/wrappers/texture/IDhBlazeTexture;"
            + "Lcom/seibel/distanthorizons/common/render/blaze/wrappers/texture/IDhBlazeTexture;)V";
    @Unique
    private @Nullable NativeLayerDraws flywheel$capture;

    #if MC >= 26.4
    @Redirect(method = CTOR, at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass"))
    private RenderPass flywheel$capture(CommandEncoder encoder, Supplier<String> label, RenderPassLayout layout,
                                        GpuTextureView color, Optional<Vector4fc> clearColor, GpuTextureView depth,
                                        OptionalDouble clearDepth) {
        flywheel$capture = NativeLodWater.capturing();
        return flywheel$capture != null ? null
                : encoder.createRenderPass(label, layout, color, clearColor, depth, clearDepth);
    }
    #else
    #if MC >= 26.3
    @Redirect(method = CTOR, at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass"))
    #else
    @Redirect(method = CTOR, at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/CommandEncoder;createRenderPass"))
    #endif
    private RenderPass flywheel$capture(CommandEncoder encoder, Supplier<String> label, GpuTextureView color,
                                        Optional<Vector4fc> clearColor, GpuTextureView depth,
                                        OptionalDouble clearDepth) {
        flywheel$capture = NativeLodWater.capturing();
        return flywheel$capture != null ? null : encoder.createRenderPass(label, color, clearColor, depth, clearDepth);
    }
    #endif

    @Inject(method = "bindTexture", at = @At("HEAD"), cancellable = true)
    private void flywheel$texture(String name, IDhBlazeTexture texture, CallbackInfo ci) {
        if (flywheel$capture == null) return;
        flywheel$capture.texture(name, texture.getTextureView(), texture.getTextureSampler());
        ci.cancel();
    }

    @Inject(method = "setUniform", at = @At("HEAD"), cancellable = true)
    private void flywheel$uniform(String name, BlazeUniformBufferWrapper uniform, CallbackInfo ci) {
        if (flywheel$capture == null) return;
        flywheel$capture.uniform(name, uniform.getGpuBuffer());
        ci.cancel();
    }

    @Inject(method = "setVertexBuffer", at = @At("HEAD"), cancellable = true)
    private void flywheel$vertices(GpuBuffer buffer, CallbackInfo ci) {
        if (flywheel$capture == null) return;
        flywheel$capture.vertices(buffer);
        ci.cancel();
    }

    @Inject(method = "setIndexBuffer", at = @At("HEAD"), cancellable = true)
    private void flywheel$indices(GpuBuffer buffer, CallbackInfo ci) {
        if (flywheel$capture == null) return;
        flywheel$capture.indices(buffer);
        ci.cancel();
    }

    // No pass opened: the layer rebuilds its pipeline, and nothing closes.
    @Inject(method = {"setPipeline", "close"}, at = @At("HEAD"), cancellable = true)
    private void flywheel$skip(CallbackInfo ci) {
        if (flywheel$capture != null) ci.cancel();
    }

    @Inject(method = "drawIndexed", at = @At("HEAD"), cancellable = true)
    private void flywheel$draw(int indexCount, CallbackInfo ci) {
        if (flywheel$capture == null) return;
        flywheel$capture.drawIndexed(indexCount);
        ci.cancel();
    }
}
