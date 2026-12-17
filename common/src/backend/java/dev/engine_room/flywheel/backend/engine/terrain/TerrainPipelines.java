package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.renderpearl.api.GpuFormat;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.compat.backend.PipelineShaderSource;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

public final class TerrainPipelines {
    // Mirrors the guest instance OIT producers: depth range MAXes, the other two accumulate.
    private static final BlendFunction MAX_BLEND = new BlendFunction(BlendFactor.ONE, BlendFactor.ONE, BlendOp.MAX);
    private static final BlendFunction ADD_BLEND = new BlendFunction(BlendFactor.ONE, BlendFactor.ONE, BlendOp.ADD);
    private static final Identifier SOLID_FRAGMENT = ResourceUtil.rl("codegen/terrain/solid_frag");
    private static final Identifier CUTOUT_FRAGMENT = ResourceUtil.rl("codegen/terrain/cutout_frag");
    private static final Identifier SOLID_FRAGMENT_LINEAR = ResourceUtil.rl("codegen/terrain/solid_frag_linear");
    private static final Identifier CUTOUT_FRAGMENT_LINEAR = ResourceUtil.rl("codegen/terrain/cutout_frag_linear");

    private static final Identifier VERTEX_SOURCE = ResourceUtil.rl("terrain/terrain_solid.vert");
    private static final Identifier SOLID_FRAGMENT_SOURCE = ResourceUtil.rl("terrain/terrain_solid.frag");
    private static final Identifier CUTOUT_FRAGMENT_SOURCE = ResourceUtil.rl("terrain/terrain_cutout.frag");

    private static final Identifier TEXEL_FILTER = ResourceUtil.rl("internal/texel_filter.glsl");

    // Vanilla terrain's uniform groups: matrices ride ChunkSection. A declared-but-unbound DynamicTransforms fails
    // the RHI's validating trySetup (NeoForge dev).
    private static final RenderPipeline.Snippet SNIPPET = RenderPipeline.builder()
                                                                        .withBindGroupLayout(BindGroupLayouts.GLOBALS)
                                                                        .withBindGroupLayout(BindGroupLayouts.FOG)
                                                                        .withBindGroupLayout(
                                                                                BindGroupLayouts.PROJECTION)
                                                                        .buildSnippet();

    private static final PipelineShaderSource SHADER_SOURCE = (id, type) -> switch (type) {
        case VERTEX -> assembleVertex(ctx -> ctx.requireExtension("GL_ARB_shader_draw_parameters"));
        case FRAGMENT -> assembleFragment(id.equals(CUTOUT_FRAGMENT) || id.equals(CUTOUT_FRAGMENT_LINEAR),
                id.equals(SOLID_FRAGMENT_LINEAR) || id.equals(CUTOUT_FRAGMENT_LINEAR));
    };

    // Superseded variants (Iris's chunk vertex type, Sodium's fog shape and pixel filter) stay cached.
    private static final Map<Key, RenderPipeline> PIPELINES = new HashMap<>();
    private static final Map<RenderPipeline, Kind> KINDS = new IdentityHashMap<>();

    private TerrainPipelines() {
    }

    public static RenderPipeline solid() {
        return get(new Kind(false, false), TerrainAtlasFilter.linear(), false);
    }

    public static RenderPipeline cutout() {
        return get(new Kind(true, false), TerrainAtlasFilter.linear(), false);
    }

    /**
     * Guest translucent producers. {@code pass}: 0 depth range, 1 coefficients, 2 evaluate, 3 deferred capture. The
     * producer binds its framebuffer, so only the blend and depth state ride the pipeline.
     */
    public static RenderPipeline translucentOit(int pass) {
        return get(new Kind(false, false, pass), false, false);
    }

    /**
     * Iris's shadow pass: own programs (ProgramId.Shadow*) and no back-face culling, so its own pipeline identity.
     */
    public static RenderPipeline shadow(boolean cutout) {
        return get(new Kind(cutout, true), false, GuestTerrainGate.shadowReversed());
    }

    private static RenderPipeline get(Kind kind, boolean linear, boolean reversed) {
        var pipeline = PIPELINES.computeIfAbsent(new Key(kind, linear, reversed, TerrainVertexFormat.current(),
                TerrainFog.spherical(), GuestTerrainGate.enabled()), TerrainPipelines::build);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    /**
     * Which terrain pipeline this is, or {@code null} if it is not one. Reads the cache without building, so a
     * shaderpack guest can claim these pipelines from inside pipeline compilation.
     */
    public static @Nullable Kind terrainKind(RenderPipeline pipeline) {
        return KINDS.get(pipeline);
    }

    // Built from the state the key was taken from, which SHADER_SOURCE assembles against.
    private static RenderPipeline build(Key key) {
        Kind kind = key.kind();
        String name = kind.oitPass() >= 0 ? "oit_" + kind.oitPass()
                : (kind.shadow() ? "shadow_" : "") + (kind.cutout() ? "cutout" : "solid") + (key.linear() ? "_linear" : "")
                + (key.reversed() ? "_reversed" : "");
        String variant = (TerrainVertexFormat.extended() ? "_ext" : "") + TerrainFog.suffix();
        Identifier fragment = key.linear()
                ? (kind.cutout() ? CUTOUT_FRAGMENT_LINEAR : SOLID_FRAGMENT_LINEAR)
                : (kind.cutout() ? CUTOUT_FRAGMENT : SOLID_FRAGMENT);
        var builder = RenderPipeline.builder(SNIPPET)
                                    // The layout and fog shape ride the location and the vertex shader: variants
                                    // differing in either must not share a compiled program or shader module.
                                    .withLocation(ResourceUtil.rl("pipeline/terrain/" + name + variant))
                                    .withVertexShader(ResourceUtil.rl("codegen/terrain/vertex" + variant))
                                    .withFragmentShader(fragment)
                                    .withVertexBinding(0, key.format())
                                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                    .withCull(!kind.shadow())
                                    .withBindGroupLayout(BindGroupLayouts.CHUNK_SECTION)
                                    .withBindGroupLayout(samplerLayout(key.guest()).build());
        boolean oit = kind.oitPass() >= 0;
        if (oit) {
            boolean capture = kind.oitPass() == 3;
            builder.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, capture, 0.0f, 0.0f))
                   .withColorTargetState(PipelineOps.colorTarget(
                           capture ? Optional.empty() : Optional.of(kind.oitPass() == 0 ? MAX_BLEND : ADD_BLEND),
                           GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL));
        } else if (kind.shadow()) {
            // Iris emits forward-Z shadow positions unless the pack takes reversed depth natively. Its depth-state
            // inversion only recognizes its own pipeline identities, so this guest must select the pass's comparison.
            builder.withDepthStencilState(new DepthStencilState(key.reversed() ? CompareOp.GREATER_THAN_OR_EQUAL
                    : CompareOp.LESS_THAN_OR_EQUAL, true, 0.0f, 0.0f));
        } else {
            // T2's HiZ pyramid reads this depth.
            builder.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true, 0.0f, 0.0f));
        }
        #if MC >= 26.3
        // 26.3: Renderpearl requires an explicit state for the single color attachment.
        if (!oit) builder.withColorTargetState(PipelineOps.colorTarget(Optional.empty(), GpuFormat.RGBA8_UNORM,
                ColorTargetState.WRITE_ALL));
        #endif
        var pipeline = builder.build();
        KINDS.put(pipeline, kind);
        return pipeline;
    }

    private static BindGroupLayout.Builder samplerLayout(boolean guest) {
        BindGroupLayout.Builder samplerLayout = BindGroupLayout.builder()
                                                               .withImageSampler("Sampler0")
                                                               .withImageSampler("Sampler2");
        if (guest) {
            // A shaderpack's Sodium-patched terrain program reads these two exactly as Sodium's own program does,
            // so they are declared on the pipeline and fed with setUniform rather than bound by hand.
            samplerLayout.withUniform("u_Globals", UniformType.UNIFORM_BUFFER)
                         .withUniform("u_SectionTimeInfo", UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT);
        }
        return samplerLayout;
    }

    public static String assembleVertex() {
        return assembleVertex(ShaderAssembly.NO_EXTRA);
    }

    public static String assembleVertex(Consumer<Compilation> extra) {
        return ShaderAssembly.assembleFlattened(extra.andThen(TerrainVertexFormat::appendDefines)
                                                     .andThen(TerrainFog::appendDefines),
                List.of(FlwPrograms.SOURCES.get(VERTEX_SOURCE)));
    }

    public static String assembleOverlayVertex(Consumer<Compilation> extra) {
        return ShaderAssembly.assembleFlattened(extra.andThen(TerrainVertexFormat::appendDefines)
                                                     .andThen(TerrainFog::appendDefines)
                                                     .andThen(ctx -> ctx.define("main", "_flw_terrainVertexBase")),
                List.of(FlwPrograms.SOURCES.get(VERTEX_SOURCE), FlwPrograms.SOURCES.get(
                        TerrainOverlayPipelines.VERTEX_WRAPPER)));
    }

    public static String assembleFragment(boolean cutout, boolean linear) {
        return assembleFragment(cutout, linear, ShaderAssembly.NO_EXTRA);
    }

    public static String assembleFragment(boolean cutout, boolean linear, Consumer<Compilation> extra) {
        return assembleFragment(cutout, linear, extra, List.of());
    }

    public static String assembleOverlay(boolean cutout, boolean linear, List<Identifier> overlays) {
        return assembleOverlay(cutout, linear, overlays, ShaderAssembly.NO_EXTRA);
    }

    public static String assembleOverlay(boolean cutout, boolean linear, List<Identifier> overlays,
                                         Consumer<Compilation> extra) {
        return assembleFragment(cutout, linear, extra.andThen(ctx -> ctx.define("main", "_flw_terrainBase")),
                TerrainOverlayPipelines.tail(overlays));
    }

    private static String assembleFragment(boolean cutout, boolean linear, Consumer<Compilation> extra,
                                           List<SourceComponent> tail) {
        Identifier source = cutout ? CUTOUT_FRAGMENT_SOURCE : SOLID_FRAGMENT_SOURCE;
        var components = new ArrayList<SourceComponent>();
        components.add(FlwPrograms.SOURCES.get(TEXEL_FILTER));
        components.add(FlwPrograms.SOURCES.get(source));
        components.addAll(tail);
        // globals.glsl declares the Globals UBO (UseRgss) that texel_filter reads -- the import lands ahead of the
        // roots. The FLW_PIXEL_FILTER_LINEAR define (when set) gates flw_sampleAtlas to the smooth branch.
        return ShaderAssembly.assembleFlattened(ctx -> {
            ctx.mojImport("minecraft:globals.glsl");
            if (linear) {
                ctx.define(TerrainAtlasFilter.LINEAR_DEFINE);
            }
            extra.accept(ctx);
        }, components);
    }

    private record Key(Kind kind, boolean linear, boolean reversed, VertexFormat format, boolean spherical,
                       boolean guest) {
    }

    /**
     * {@code oitPass} >= 0 = a translucent OIT producer; otherwise an opaque solid/cutout pipeline.
     */
    public record Kind(boolean cutout, boolean shadow, int oitPass) {
        public Kind(boolean cutout, boolean shadow) {
            this(cutout, shadow, -1);
        }
    }
}
