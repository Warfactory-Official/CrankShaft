package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.backend.engine.indirect.VkMlabBuffers;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.jspecify.annotations.Nullable;

/**
 * The insert replay of vanilla accumulate producers in progress: adapts their pipeline lookups to the engine's insert
 * for the subpass they draw in. Render thread only; replays cannot nest. 26.4: depth bins draw vanilla producers
 * unadapted, so only insert opens a scope.
 */
public final class NativeOitScope {
    private static @Nullable NativeOitScope active;
    private static boolean additiveSeen;

    final NativeOitProducers.Variant variant;
    final boolean vulkan;
    final @Nullable VkMlabBuffers storage;
    // Vulkan: the most recent selection, whose engine descriptors follow vanilla's.
    VkNativeFrontendCompiler.@Nullable CompiledPipeline selected;

    private NativeOitScope(NativeOitProducers.Variant variant, @Nullable VkMlabBuffers storage) {
        this.variant = variant;
        this.vulkan = VkContext.isVulkanHost();
        this.storage = storage;
        if (vulkan == (storage == null)) {
            throw new IllegalArgumentException("Vulkan insert replays take the chain's storage; GL binds its own");
        }
    }

    /**
     * {@code emission}: the additive replay after every insert; {@code storage}: the Vulkan chain's insert buffers;
     * null on GL, which binds its storage before the call.
     */
    public static void runInsert(OitInsertMode mode, boolean emission, @Nullable VkMlabBuffers storage,
                                 Runnable draw) {
        RenderSystem.assertOnRenderThread();
        if (active != null) throw new IllegalStateException("Native OIT producer scopes cannot nest");
        active = new NativeOitScope(NativeOitProducers.Variant.of(mode, emission), storage);
        try {
            draw.run();
        } finally {
            active = null;
        }
    }

    public static @Nullable NativeOitScope active() {
        return active;
    }

    /** Native pipeline lookup for {@code subpass}; null keeps the native pipeline. */
    public static @Nullable CompiledRenderPipeline select(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        NativeOitScope scope = active;
        if (scope == null || !NativeOitProducers.isProducer(pipeline.getShaderDefines())) return null;
        NativeOitProducers.Variant.requireStage(pipeline);
        selected(NativeOitProducers.defined(pipeline.getShaderDefines(), NativeOitProducers.ADDITIVE));
        return scope.vulkan ? VkNativeOitPipelines.select(scope, pipeline, subpass)
                : NativeOitPipelines.select(scope, pipeline, subpass);
    }

    public static void beginFrame() {
        additiveSeen = false;
    }

    /** Whether an actually selected native pipeline contributed additive emission this frame. */
    public static boolean hasAdditive() {
        return additiveSeen;
    }

    private static void selected(boolean additive) {
        additiveSeen |= additive;
    }

    public boolean emission() {
        return variant.emission;
    }

    public boolean vulkan() {
        return vulkan;
    }

    public OitInsertMode insertMode() {
        return variant.insert;
    }

    public @Nullable VkMlabBuffers storage() {
        return storage;
    }
}
