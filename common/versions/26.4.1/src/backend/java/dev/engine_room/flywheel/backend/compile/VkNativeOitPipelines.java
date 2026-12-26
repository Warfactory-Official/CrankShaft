package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.engine_room.flywheel.backend.compile.NativeOitProducers.Variant;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorHeap;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Vanilla accumulate producers adapted to the engine's insert on Vulkan, compiled per render-pass subpass. Native
 * uniforms continue through Renderpearl's descriptor sets; the insert storage is pushed as set 1 after each native
 * descriptor update. All scope changes and GPU publication run on the render thread.
 */
public final class VkNativeOitPipelines {
    // Engine slots of mlab.glsl, moved above the native uniform bindings.
    private static final int OIT_SLOT_0 = VkNativePipelineCompiler.ENGINE_BINDING_BASE + 24;
    private static final int OIT_SLOT_1 = OIT_SLOT_0 + 1;
    private static final int OIT_SLOT_2 = OIT_SLOT_0 + 2;
    private static final int OIT_SLOT_3 = OIT_SLOT_0 + 3;
    private static final int ENGINE_SET = 1;
    static final Map<String, VkNativePipelineCompiler.EngineBinding> ENGINE_BINDINGS = engineBindings();
    private static final ColorTargetState ADDITIVE = PipelineOps.colorTarget(Optional.of(BlendFunction.ADDITIVE),
            GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
    // An emission replay of a producer that discards every fragment writes no target.
    private static final ColorTargetState DISCARDED = PipelineOps.colorTarget(Optional.empty(), GpuFormat.RGBA16_FLOAT,
            ColorTargetState.WRITE_NONE);
    private static final Map<ContextKey, PreparedContext> CONTEXTS = new HashMap<>();

    private VkNativeOitPipelines() {
    }

    static CompiledRenderPipeline select(NativeOitScope scope, RenderPipeline base, RenderPassLayout.Subpass subpass) {
        PreparedContext context = context(scope.variant, subpass);
        var overlays = TerrainOverlayPipelines.requestedSources();
        var selected = overlays.isEmpty() ? prepare(base, context)
                : context.overlayPipelines.get(new OverlayKey(base, overlays));
        scope.selected = selected;
        return selected.frontend();
    }

    /**
     * Allows loading/configuration warmup to populate the same context that producer draws select.
     */
    public static void precompileInsert(RenderPipeline base, OitInsertMode mode, boolean emission,
                                        RenderPassLayout.Subpass subpass) {
        RenderSystem.assertOnRenderThread();
        PreparedContext context = context(Variant.of(mode, emission), subpass);
        prepare(base, context);
        if (!NativeOitPipelines.terrain(base)) return;
        for (var overlays : TerrainOverlayPipelines.warmSources()) {
            context.overlayPipelines.warm(new OverlayKey(base, overlays));
        }
    }

    private static PreparedContext context(Variant variant, RenderPassLayout.Subpass subpass) {
        return CONTEXTS.computeIfAbsent(new ContextKey(variant, subpass), PreparedContext::new);
    }

    private static VkNativeFrontendCompiler.CompiledPipeline prepare(RenderPipeline base, PreparedContext context) {
        var cached = context.pipelines.get(base);
        if (cached != null) return cached;
        var prepared = compile(base, context, List.of());
        context.pipelines.put(base, prepared);
        return prepared;
    }

    private static VkNativeFrontendCompiler.CompiledPipeline compile(RenderPipeline base, PreparedContext context,
                                                                     List<Identifier> overlays) {
        Variant variant = context.key.variant;
        Variant.requireStage(base);
        var adapted = new AdaptedPipeline(base, variant, overlays);
        String cutoff = base.getShaderDefines().values().getOrDefault("ALPHA_CUTOUT", "0.0");
        try (var compiler = new VkNativeFrontendCompiler()) {
            return compiler.compile(adapted, new NativeSpirv.Source(
                    (id, type) -> NativeOitProducers.assemble(id, type, variant, overlays, cutoff), ENGINE_BINDINGS),
                    ENGINE_BINDINGS, context.key.subpass);
        }
    }

    private static List<BindGroupLayout> layouts(RenderPipeline base, List<Identifier> overlays) {
        var result = NativeOitProducers.layouts(base, NativeOitProducers.NATIVE_READS::contains, true);
        result.addAll(TerrainOverlayPipelines.layouts(overlays));
        return result;
    }

    private static Map<String, VkNativePipelineCompiler.EngineBinding> engineBindings() {
        int storage = VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        return Map.ofEntries(
                binding("_FlwMlabCount", OIT_SLOT_0, storage),
                binding("_FlwMlabData", OIT_SLOT_1, storage),
                binding("_FlwMlabUniforms", OIT_SLOT_2, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER),
                binding("_FlwAbufHead", OIT_SLOT_0, storage),
                binding("_FlwAbufNodes", OIT_SLOT_1, storage),
                binding("_FlwAbufCounter", OIT_SLOT_3, storage));
    }

    private static Map.Entry<String, VkNativePipelineCompiler.EngineBinding> binding(String name, int binding,
                                                                                     int type) {
        return Map.entry(name, new VkNativePipelineCompiler.EngineBinding(binding, type));
    }

    /**
     * Called after native descriptor updates, including draws whose native uniform list was already clean.
     */
    public static void pushDescriptors(VkCommandBuffer commandBuffer, VulkanRenderPipeline pipeline) {
        NativeOitScope scope = NativeOitScope.active();
        if (scope == null || scope.selected == null || scope.selected.backend() != pipeline) return;
        var resources = scope.selected.engineResources();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(resources.size(), stack);
            for (int i = 0; i < resources.size(); i++) {
                var resource = resources.get(i);
                VkBuffer buffer = switch (resource.binding()) {
                    case OIT_SLOT_0 -> scope.storage.buf24();
                    case OIT_SLOT_1 -> scope.storage.buf25();
                    case OIT_SLOT_2 -> scope.storage.ubo();
                    case OIT_SLOT_3 -> scope.storage.counter();
                    default -> throw new IllegalStateException("Unknown native engine buffer " + resource.name());
                };
                writes.get(i).sType$Default().dstBinding(resource.binding()).descriptorCount(1)
                      .descriptorType(resource.descriptorType())
                      .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer.vkBuffer()).offset(0)
                                                         .range(buffer.sizeBytes()));
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    scope.selected.pipelineLayout(), ENGINE_SET, writes);
        }
        VkDescriptorHeap.notifyForeignBind();
    }

    /**
     * Resource reload closes all variants before native handles are reused.
     */
    public static void reset() {
        RenderSystem.assertOnRenderThread();
        if (NativeOitScope.active() != null) {
            throw new IllegalStateException("Cannot reset native Vulkan variants during replay");
        }
        CONTEXTS.values().forEach(PreparedContext::close);
        CONTEXTS.clear();
        NativeOitProducers.reset();
    }

    private static final class AdaptedPipeline extends RenderPipeline {
        private AdaptedPipeline(RenderPipeline base, Variant variant, List<Identifier> overlays) {
            super(TerrainOverlayPipelines.withSources(NativeOitProducers.location("native_oit_vk", variant, base),
                            overlays), base.getShaders(), base.getShaderDefines(), layouts(base, overlays),
                    variant.emission ? new ColorTargetState[]{NativeOitProducers.discards(variant,
                            NativeOitProducers.defined(base.getShaderDefines(), NativeOitProducers.ADDITIVE))
                            ? DISCARDED : ADDITIVE} : new ColorTargetState[0],
                    base.getDepthStencilState(), base.getPolygonMode(), base.isCull(),
                    base.getVertexFormatBindings().toArray(VertexFormat[]::new), base.getPrimitiveTopology(),
                    base.pushConstantSize());
        }
    }

    private record ContextKey(Variant variant, RenderPassLayout.Subpass subpass) {
    }

    private record OverlayKey(RenderPipeline base, List<Identifier> overlays) {
    }

    private static final class PreparedContext {
        private final ContextKey key;
        private final Map<RenderPipeline, VkNativeFrontendCompiler.CompiledPipeline> pipelines =
                new IdentityHashMap<>();
        private final WarmupCache<OverlayKey, VkNativeFrontendCompiler.CompiledPipeline> overlayPipelines =
                new WarmupCache<>(overlay -> compile(overlay.base(), this, overlay.overlays()));

        private PreparedContext(ContextKey key) {
            this.key = key;
        }

        private void close() {
            pipelines.values().forEach(VkNativeFrontendCompiler.CompiledPipeline::close);
            overlayPipelines.delete(VkNativeFrontendCompiler.CompiledPipeline::close);
        }
    }
}
