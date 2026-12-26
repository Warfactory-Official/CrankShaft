package dev.engine_room.flywheel.impl.event;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.BlockDestructionProgress;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Objects;
import java.util.SortedSet;

/**
 * Gives the engine a closed-pass interval after vanilla solid features, then resumes the caller's exact attachments
 * and uniform bindings.
 * The caller replaces its render-pass local with the returned pass, so classic transparency and both resource-close
 * paths consume the resumed pass. Render thread only.
 */
public final class LevelRenderPassScope {
    private static @Nullable RenderPassDescriptor lastDescriptor;
    private static boolean suspended;
    private static @Nullable HashMap<String, Object> resumingUniforms;

    private LevelRenderPassScope() {
    }

    public static RenderPass afterSolid(RenderPass pass, VisualizationManagerImpl manager) {
        requireSupported(manager);
        // Use the same camera and extraction tick that drove this render's visual updates.
        var ctx = manager.currentFrameContext();
        // A backend fallback in Iris's shadow pass replaces the manager mid-frame. The new one starts next frame.
        if (ctx == null) return pass;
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

    /** The main pass will rebind its attachments before returning control to the caller. */
    public static boolean suspended() {
        return suspended;
    }

    /** Closes the single-subpass {@code pass}. Its frontend leaves the uniform map intact on close. */
    public static Continuation suspend(RenderPass pass) {
        var access = (RenderPassDescriptorAccess) pass;
        // Only the load descriptor is immutable. Each handoff carries its own live uniform bindings.
        var descriptor = lastDescriptor;
        if (descriptor == null || !matches(descriptor, pass, access)) {
            var builder = RenderPassDescriptor.builder(() -> "Main after engine", pass.layout());
            var views = access.flywheel$attachments();
            for (int i = 0; i < views.size(); i++) {
                builder.withAttachment(views.get(i));
            }
            descriptor = builder.build(access.flywheel$renderArea());
            lastDescriptor = descriptor;
        }
        var continuation = new Continuation(descriptor, access.flywheel$uniforms());
        suspended = true;
        pass.close();
        return continuation;
    }

    private static boolean matches(RenderPassDescriptor descriptor, RenderPass pass, RenderPassDescriptorAccess access) {
        if (descriptor.layout() != pass.layout() || !Objects.equals(descriptor.renderArea(), access.flywheel$renderArea())) {
            return false;
        }
        var views = access.flywheel$attachments();
        for (int i = 0; i < views.size(); i++) {
            if (descriptor.attachments().get(i).textureView() != views.get(i)) return false;
        }
        return true;
    }

    /** Final resume. The returned pass takes ownership of the continuation's uniform bindings. */
    public static RenderPass resume(Continuation continuation) {
        return resume(continuation, false);
    }

    /** An intermediate pass may change its bindings before another resume of the original snapshot. */
    public static RenderPass resume(Continuation continuation, boolean resumeAgain) {
        suspended = false;
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        // Iris retains the frontend's uniform map in the pass constructor. Supply the bindings there,
        // so later setUniform calls and Iris's draw-time reads always use the same map.
        resumingUniforms = resumeAgain ? new HashMap<>(continuation.uniforms()) : continuation.uniforms();
        return encoder.createRenderPass(continuation.descriptor());
    }

    /** Called by the frontend render-pass constructor on the render thread. */
    public static HashMap<String, Object> createUniformMap() {
        var previous = resumingUniforms;
        if (previous == null) return new HashMap<>();
        resumingUniforms = null;
        return previous;
    }

    public record Continuation(RenderPassDescriptor descriptor, HashMap<String, Object> uniforms) {
    }
}
