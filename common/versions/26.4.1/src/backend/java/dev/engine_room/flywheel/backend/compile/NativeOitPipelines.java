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
import com.mojang.renderpearl.backend.opengl.GlProgram;
import dev.engine_room.flywheel.backend.compile.NativeOitProducers.Variant;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Adapts vanilla Improved Transparency accumulate producers while their prepared draws replay into an engine insert
 * pass. Scope, pipeline compilation and resource invalidation run on the render thread.
 */
public final class NativeOitPipelines {
    private static final ColorTargetState ADDITIVE = PipelineOps.colorTarget(Optional.of(BlendFunction.ADDITIVE),
            GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
    private static final ColorTargetState NO_COLOR = PipelineOps.colorTarget(Optional.empty(),
            GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE);
    private static final Map<RenderPipeline, EnumMap<Variant, AdaptedPipeline>> PIPELINES = new IdentityHashMap<>();
    // Foreign owners register their current declarations again after resource invalidation.
    private static final Set<RenderPipeline> REGISTERED = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final WarmupCache<OverlayKey, AdaptedPipeline> OVERLAY_PIPELINES = new WarmupCache<>(key -> {
        REGISTERED.add(key.base());
        return new AdaptedPipeline(key.base(), key.variant(), key.overlays());
    });

    private NativeOitPipelines() {
    }

    /**
     * Render thread; registers a declaration for this resource generation's configuration warmup.
     */
    public static void register(RenderPipeline pipeline) {
        RenderSystem.assertOnRenderThread();
        if (NativeOitProducers.isProducer(pipeline.getShaderDefines())) REGISTERED.add(pipeline);
    }

    /**
     * Snapshot for configuration-boundary warmup: vanilla's dynamic producers of the current options and the
     * optional foreign declarations of this generation.
     */
    public static List<RenderPipeline> registeredPipelines() {
        RenderSystem.assertOnRenderThread();
        var context = new ShaderManager.PipelineCompilationContext(
                Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState,
                RenderSystem.isMultidrawIndirectAvailable());
        RenderPipelines.dynamicPipelinesToPrecompile(context).forEach(key -> register(key.pipeline()));
        return List.copyOf(REGISTERED);
    }

    /**
     * Declares the selected insert's adapted producers for the engine's insert passes inside the owning
     * {@link RenderPipelineCompiler#warm} batch; depth bins draw vanilla's precompiled producers. {@code producer}:
     * the insert producer pass's subpass, {@code emission}: the emission pass's.
     */
    public static void precompileSelected(OitInsertMode insert, RenderPassLayout.Subpass producer,
                                          RenderPassLayout.Subpass emission) {
        RenderSystem.assertOnRenderThread();
        if (NativeOitScope.active() != null) {
            throw new IllegalStateException("Cannot warm native OIT pipelines during producer replay");
        }
        List<RenderPipeline> declarations = registeredPipelines();
        RenderPipelineCompiler.feature(ProgramAvailability.insert(insert), () -> {
            for (RenderPipeline pipeline : declarations) {
                if (NativeOitProducers.stage(pipeline.getShaderDefines()) == OitMode.EVALUATE) {
                    precompile(pipeline, Variant.of(insert, false), producer);
                    // The additive emission replay; its ordinary draws discard.
                    precompile(pipeline, Variant.of(insert, true), emission);
                }
            }
        });
    }

    /**
     * One accumulate producer's insert variant for {@code subpass}, inside the owning warm batch and insert feature.
     */
    public static void precompileInsert(RenderPipeline base, OitInsertMode mode, boolean emission,
                                        RenderPassLayout.Subpass subpass) {
        precompile(base, Variant.of(mode, emission), subpass);
    }

    private static void precompile(RenderPipeline base, Variant variant, RenderPassLayout.Subpass subpass) {
        AdaptedPipeline pipeline = adapted(base, variant);
        RenderPipelineCompiler.precompile(pipeline, pipeline.source, subpass);
        if (!terrain(base)) return;
        for (var overlays : TerrainOverlayPipelines.warmSources()) {
            AdaptedPipeline overlay = OVERLAY_PIPELINES.warm(new OverlayKey(base, variant, overlays));
            RenderPipelineCompiler.precompile(overlay, overlay.source, subpass);
        }
    }

    /**
     * A terrain producer: the only kind {@link TerrainOverlayPipelines#nativeCompiled} requests with overlays.
     */
    static boolean terrain(RenderPipeline base) {
        var vertex = base.getShaders().get(ShaderType.VERTEX);
        return vertex.getNamespace().equals("sodium")
                || vertex.getNamespace().equals("minecraft") && vertex.getPath().equals("core/terrain");
    }

    static CompiledRenderPipeline select(NativeOitScope scope, RenderPipeline pipeline,
                                         RenderPassLayout.Subpass subpass) {
        var overlays = TerrainOverlayPipelines.requestedSources();
        AdaptedPipeline adapted = overlays.isEmpty() ? adapted(pipeline, scope.variant)
                : OVERLAY_PIPELINES.get(new OverlayKey(pipeline, scope.variant, overlays));
        return RenderPipelineCompiler.compile(adapted, adapted.source, subpass);
    }

    private static AdaptedPipeline adapted(RenderPipeline pipeline, Variant variant) {
        var variants = PIPELINES.get(pipeline);
        if (variants == null) {
            REGISTERED.add(pipeline);
            variants = new EnumMap<>(Variant.class);
            PIPELINES.put(pipeline, variants);
        }
        var adapted = variants.get(variant);
        if (adapted == null) {
            adapted = new AdaptedPipeline(pipeline, variant, List.of());
            variants.put(variant, adapted);
        }
        return adapted;
    }

    /**
     * Drops declarations and source bytes after the owning native pipeline cache has been invalidated.
     */
    public static void reset() {
        PIPELINES.clear();
        OVERLAY_PIPELINES.delete(_ -> {
        });
        REGISTERED.clear();
        NativeOitProducers.reset();
    }

    private static List<BindGroupLayout> layouts(RenderPipeline base, List<Identifier> overlays) {
        List<BindGroupLayout> result =
                NativeOitProducers.layouts(base, NativeOitProducers.NATIVE_READS::contains, true);
        result.addAll(TerrainOverlayPipelines.layouts(overlays));
        return result;
    }

    private record OverlayKey(RenderPipeline base, Variant variant, List<Identifier> overlays) {
    }

    private static final class AdaptedPipeline extends RenderPipeline implements GlPipelineProgram {
        private final AssembledShaderSource source;
        private final boolean sodiumPushConstants;

        private AdaptedPipeline(RenderPipeline base, Variant variant, List<Identifier> overlays) {
            super(TerrainOverlayPipelines.withSources(NativeOitProducers.location("native_oit", variant, base),
                            overlays), base.getShaders(), base.getShaderDefines(), layouts(base, overlays),
                    new ColorTargetState[]{variant.emission ? ADDITIVE : NO_COLOR}, base.getDepthStencilState(),
                    base.getPolygonMode(), base.isCull(), base.getVertexFormatBindings().toArray(VertexFormat[]::new),
                    base.getPrimitiveTopology(), base.pushConstantSize());
            sodiumPushConstants = GlPushConstantProgram.supports(base);
            var cutoff = base.getShaderDefines().values().getOrDefault("ALPHA_CUTOUT", "0.0");
            source = new NativeSpirv.Source(
                    (id, type) -> NativeOitProducers.assemble(id, type, variant, overlays, cutoff),
                    VkNativeOitPipelines.ENGINE_BINDINGS);
        }

        @Override
        public boolean supportsGlPushConstants() {
            return sodiumPushConstants;
        }

        @Override
        public GlProgram createGlProgram(int handle) {
            return sodiumPushConstants ? new GlPushConstantProgram(handle, getLocation().toString()) : new GlProgram(
                    handle, getLocation().toString());
        }
    }
}
