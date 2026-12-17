package dev.engine_room.flywheel.impl.event;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.BlockDestructionProgress;

import java.util.Map;
import java.util.SortedSet;

/**
 * Gives the engine a closed-pass interval after vanilla solid features, then resumes the caller's exact attachments
 * and uniform bindings.
 * The caller replaces its render-pass local with the returned pass, so classic transparency and both resource-close
 * paths consume the resumed pass. Render thread only.
 */
public final class LevelRenderPassScope {
    private LevelRenderPassScope() {
    }

    public static RenderPass afterSolid(RenderPass pass, VisualizationManagerImpl manager, RenderContextImpl ctx) {
        requireSupported(manager);
        Continuation continuation = suspend(pass);
        manager.renderDispatcher().afterEntities(ctx);
        manager.renderDispatcher().beforeCrumbling(ctx,
                (Long2ObjectOpenHashMap<SortedSet<BlockDestructionProgress>>) ctx.level().destructionProgress());
        return resume(continuation);
    }

    /** Rejects unfinished producer contracts before yielding the host pass or drawing engine terrain. */
    public static void requireSupported(VisualizationManagerImpl manager) {
        Backend backend = BackendManagerImpl.currentBackend();
        if (Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState.improvedTransparency
                && !NativeOitWarmup.supports(backend)) {
            throw new UnsupportedOperationException(
                    "CrankShaft native Improved Transparency does not support backend "
                    + Backend.REGISTRY.getIdOrThrow(backend));
        }
        if (manager.isShaderPackGuest()
                && Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState.improvedTransparency) {
            throw new UnsupportedOperationException(
                    "Iris shaderpacks own translucency and require native Improved Transparency to remain disabled");
        }
    }

    /** Closes the single-subpass {@code pass}; {@link #resume} reopens its attachments with its uniform bindings. */
    public static Continuation suspend(RenderPass pass) {
        var continuation = new Continuation(continuation(pass),
                Map.copyOf(((RenderPassDescriptorAccess) pass).flywheel$uniforms()));
        pass.close();
        return continuation;
    }

    public static RenderPass resume(Continuation continuation) {
        RenderPass resumed = RenderSystem.getDevice().createCommandEncoder()
                                         .createRenderPass(continuation.descriptor());
        // 26.4: the main pass binds WaterMaskSampler beside the default uniforms. No pipeline is bound yet, and
        // setPipeline applies the stored bindings.
        ((RenderPassDescriptorAccess) resumed).flywheel$uniforms().putAll(continuation.uniforms());
        return resumed;
    }

    // 26.4: the main pass clears on creation; its continuation loads every attachment instead.
    private static RenderPassDescriptor continuation(RenderPass pass) {
        var access = (RenderPassDescriptorAccess) pass;
        var builder = RenderPassDescriptor.builder(() -> "Main after engine", pass.layout());
        for (GpuTextureView view : access.flywheel$attachments()) builder.withAttachment(view);
        return builder.build(access.flywheel$renderArea());
    }

    public record Continuation(RenderPassDescriptor descriptor, Map<String, Object> uniforms) {
    }
}
