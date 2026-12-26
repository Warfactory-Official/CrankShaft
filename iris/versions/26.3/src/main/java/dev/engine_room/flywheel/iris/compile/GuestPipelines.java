package dev.engine_room.flywheel.iris.compile;

import com.google.common.collect.ImmutableSet;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.opengl.GlConst;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.component.HeapComponent;
import dev.engine_room.flywheel.backend.compile.component.InstanceStructComponent;
import dev.engine_room.flywheel.backend.compile.component.SsboInstanceComponent;
import dev.engine_room.flywheel.backend.compile.component.StructComponent;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.CrumblingPipelines;
import dev.engine_room.flywheel.backend.engine.far.FarStaticMeshes;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.instancing.InstancingPipeline;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainVertexFormat;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.iris.DepthClamps;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import dev.engine_room.flywheel.iris.compile.patches.GuestLodOcclusion;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.iris.mixin.ProgramFallbackResolverAccessor;
import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.gl.blending.AlphaTests;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.blending.BufferBlendInformation;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.loading.ProgramId;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.targets.WorldRenderTargets.Phase;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import org.joml.Vector2i;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Pipeline-owned guest shaders and retirement on Iris's selected backend. Draw states of one resolved program share
 * its shader through their own Iris pipelines.
 */
public final class GuestPipelines {
    /**
     * Sampler-heap slots reserved at pack load; further overlay registrations draw unfused.
     */
    public static final int MAX_OVERLAYS = 8;
    private static final VertexFormat VERTICES = VertexFormat.builder(0)
                                                             .addAttribute("_flw_aPosition", GpuFormat.RGB32_FLOAT)
                                                             .addAttribute("_flw_aColor", GpuFormat.RGBA8_UNORM)
                                                             .addAttribute("_flw_aTexCoord", GpuFormat.RG32_FLOAT)
                                                             .addAttribute("_flw_aOverlay", GpuFormat.RG16_SINT)
                                                             .addAttribute("_flw_aLight", GpuFormat.RG16_UINT)
                                                             .addAttribute("_flw_aNormal", 4, GpuFormat.RGB8_SNORM)
                                                             .build();
    private static final VertexFormat EXTRAS = VertexFormat.builder(0)
                                                           .addAttribute("_flw_aIrisEntity", GpuFormat.RG16_SINT)
                                                           .addAttribute("_flw_aMidTexCoord", GpuFormat.RG32_FLOAT)
                                                           .addAttribute("_flw_aTangent", GpuFormat.RGBA8_SNORM)
                                                           .addAttribute("_flw_aMidBlock", GpuFormat.RGBA8_SNORM)
                                                           .addAttribute("_flw_aFaceNormal", GpuFormat.RGBA8_SNORM)
                                                           .build();
    private static final List<VertexFormat> FORMATS = List.of(VERTICES, EXTRAS);
    /**
     * Captured static meshes ({@code FarStaticMeshes}), as {@code FarStaticDraw}'s vertex inputs name them.
     */
    public static final VertexFormat STATIC_VERTICES = VertexFormat.builder(0)
                                                                   .addAttribute("_flw_staticPosition", GpuFormat.RGB32_FLOAT)
                                                                   .addAttribute("_flw_staticVertexColor",
                                                                           GpuFormat.RGBA8_UNORM)
                                                                   .addAttribute("_flw_staticVertexUv", GpuFormat.RG32_FLOAT)
                                                                   .addAttribute("_flw_staticVertexOverlay",
                                                                           GpuFormat.RG16_SINT)
                                                                   .addAttribute("_flw_staticVertexLight",
                                                                           GpuFormat.RG16_UINT)
                                                                   .addAttribute("_flw_staticVertexNormal",
                                                                           FarStaticMeshes.VERTEX_STRIDE - 32,
                                                                           GpuFormat.RGB32_FLOAT)
                                                                   .build();
    private static final Material TERRAIN_MATERIAL = SimpleMaterial.builder().build();
    private static final Map<Key, Program> PROGRAMS = new HashMap<>();
    private static final Map<Attachments, RenderFramebuffer> FRAMEBUFFERS = new HashMap<>();
    private static final Map<ShaderKey, Shader> SHADERS = new HashMap<>();
    private static final Map<ComputeKey, Compute> COMPUTES = new HashMap<>();
    private static final Set<String> EXTERNAL_STORAGE = Set.of("InstanceBuffer", "_FlwVisibleInstances",
            "_flw_RegionInputBuf", "_flw_RegionTimeBuf", "TargetBuffer", "DrawBuffer", "MatrixBuffer", "LightLut",
            "LightSections", "_FlwTextureHandles", "_FlwGuestTextureInfo", "_FlwPrevInstanceBuffer",
            "_FlwPrevMatrixBuffer", "_FlwPrevMovedBuffer", "_FlwStaticInstances", "_FlwStaticMapping",
            "_FlwStaticClips", "_FlwFarHits", "_FlwFarHitMapping", "_FlwHeap", "_FlwPrevHeap",
            FarMaterialTextures.BLOCK);
    private static final Identifier FRAME_UNIFORMS = ResourceUtil.rl("internal/uniforms/frame.glsl");
    private static IrisRenderingPipeline owner;
    private static boolean overlayCapWarned;
    private static boolean velocityDemanded;
    private static int generation;

    /** Draw managers drop references to compiled programs when the render thread releases this set. */
    public static int generation() {
        return generation;
    }

    public static boolean velocityDemanded() {
        return velocityDemanded && owner == Iris.getPipelineManager().getPipelineNullable();
    }

    private GuestPipelines() {
    }

    static List<BlendMode> blends(BlendMode blend, List<BufferBlendInformation> overrides, int[] drawBuffers) {
        List<BlendMode> blends = new ArrayList<>(Collections.nCopies(drawBuffers.length, blend));
        for (var override : overrides) {
            for (int i = 0; i < drawBuffers.length; i++) {
                if (drawBuffers[i] == override.index()) blends.set(i, override.blendMode());
            }
        }
        return blends;
    }

    public static Program get(PackRole role, Material material, InstanceType<?> type, boolean embedded,
                              boolean indirect, Phase phase) {
        return get(role, material, type, embedded, indirect, phase, null);
    }

    public static Program get(PackRole role, Material material, InstanceType<?> type, boolean embedded,
                              boolean indirect, Phase phase, OitPass pass) {
        var parent = parent();
        return program(parent, key(role, material, type, embedded, indirect, phase, null, pass));
    }

    /**
     * Depth-only redraw of a translucent draw: the colour program's positions, depth written, no colour.
     */
    public static Program depthFill(PackRole role, Material material, InstanceType<?> type, boolean embedded,
                                    boolean indirect) {
        var parent = parent();
        return program(parent, depthFillKey(role, material, type, embedded, indirect));
    }

    /**
     * The pack's shadow program drawing {@code material}'s captured static casters; null when no pack program resolves.
     */
    public static @Nullable Program staticShadow(Material material) {
        var parent = parent();
        var key = staticShadowKey(material);
        return available(parent, key.program()) ? program(parent, key) : null;
    }

    /**
     * Warm-up: {@link #staticShadow}.
     */
    public static void warmStaticShadow(Material material) {
        staticShadow(material);
    }

    public static Program terrain(boolean cutout, boolean translucent, boolean shadow) {
        return terrain(cutout, translucent, shadow, null);
    }

    public static Program terrain(boolean cutout, boolean translucent, boolean shadow, OitPass pass) {
        var parent = parent();
        var overlays = TerrainOverlayDraw.sources();
        if (overlays.size() > MAX_OVERLAYS && !overlayCapWarned) {
            overlayCapWarned = true;
            FlwBackend.LOGGER.warn("{} terrain overlays exceed the Iris guest's {}; terrain draws "
                    + "without them", overlays.size(), MAX_OVERLAYS);
        }
        return program(parent, terrainKey(cutout, translucent, shadow, pass, overlays));
    }

    /**
     * Warm-up: the program a draw of this request takes, and for a light-capturing one the shaders of the other depth
     * classes its variant may draw. Requests no pack program resolves would fail their draws too; they build nothing.
     */
    public static void warm(PackRole role, Material material, @Nullable InstanceType<?> type, boolean embedded,
                            boolean indirect, Phase phase, @Nullable OitPass pass) {
        var parent = parent();
        var key = key(role, material, type, embedded, indirect, phase, null, pass);
        var program = PROGRAMS.get(key);
        if (program == null) {
            if (!available(parent, key.program())) return;
            program = program(parent, key);
        }
        if (!program.shader.capturesLight) return;
        // One shader per depth class (GuestShaders.capture); their pipelines build at first draw.
        for (var state : GuestShaders.depthStates(material)) {
            shader(parent, key(role, state.apply(material), type, embedded, indirect, phase, null, pass));
        }
    }

    /**
     * Warm-up: {@link #depthFill}, as {@link #warm}.
     */
    public static void warmDepthFill(PackRole role, Material material, @Nullable InstanceType<?> type,
                                     boolean embedded, boolean indirect) {
        var parent = parent();
        var key = depthFillKey(role, material, type, embedded, indirect);
        var program = PROGRAMS.get(key);
        if (program == null) {
            if (!available(parent, key.program())) return;
            program = program(parent, key);
        }
        if (!program.shader.capturesLight) return;
        for (var state : GuestShaders.depthStates(material)) {
            shader(parent, depthFillKey(role, state.apply(material), type, embedded, indirect));
        }
    }

    /**
     * Warm-up: {@link #terrain} drawing {@code overlays}, which are unfused past {@link #MAX_OVERLAYS}.
     */
    public static void warmTerrain(boolean cutout, boolean translucent, boolean shadow, @Nullable OitPass pass,
                                   List<Identifier> overlays) {
        var parent = parent();
        program(parent, terrainKey(cutout, translucent, shadow, pass, overlays));
    }

    /**
     * The current pipeline's compute kernel {@code source}; {@code storage} names the engine blocks its dispatches
     * bind.
     */
    public static Compute compute(Identifier source, Set<String> storage) {
        return compute(new ComputeKey(source, null, false), storage);
    }

    /**
     * {@link #compute} after {@code type}'s instance struct and cull shader, and the frame uniforms, which end in
     * {@code vec4 _flw_guestPlanes[6]}. {@code blocks}: also {@code flw_heap} for instance blocks'
     * visibility words, otherwise declared only for the structs the type reads.
     */
    public static Compute cull(Identifier source, InstanceType<?> type, boolean blocks, Set<String> storage) {
        return compute(new ComputeKey(source, type, blocks), storage);
    }

    private static Compute compute(ComputeKey key, Set<String> storage) {
        var parent = parent();
        return COMPUTES.computeIfAbsent(key, _ -> new Compute(parent, key, storage));
    }

    /**
     * Makes the compute writes recorded so far visible to later draws' indirect commands, indirect counts and storage
     * reads. Iris's GL backend fences only ahead of each dispatch and never ahead of a draw; its Vulkan backend
     * synchronizes draws against earlier compute writes itself.
     */
    public static void computeToDraws() {
        if (!VkContext.isVulkanHost()) {
            IrisRenderSystem.memoryBarrier(GL43C.GL_COMMAND_BARRIER_BIT | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        }
    }

    /**
     * Whether the pack's deferred OIT captures terrain.
     */
    public static boolean deferredCapture(IrisRenderingPipeline pipeline) {
        return GuestProgramResolver.deferredCapture(((ProgramFallbackResolverAccessor) ((IrisRenderingPipelineAccessor)
                pipeline).flywheel$resolver()).flywheel$programs());
    }

    public static void release() {
        generation++;
        PROGRAMS.values().forEach(Program::close);
        PROGRAMS.clear();
        FRAMEBUFFERS.clear();
        SHADERS.values().forEach(Shader::close);
        SHADERS.clear();
        COMPUTES.values().forEach(Compute::close);
        COMPUTES.clear();
        GuestShaders.clearTransformMemos();
        owner = null;
        velocityDemanded = false;
    }

    public static void release(IrisRenderingPipeline pipeline) {
        if (owner == pipeline) release();
    }

    private static IrisRenderingPipeline parent() {
        var pipeline = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        if (owner != pipeline) {
            release();
            owner = pipeline;
        }
        return pipeline;
    }

    private static Program program(IrisRenderingPipeline parent, Key key) {
        var existing = PROGRAMS.get(key);
        if (existing != null) return existing;
        var program = new Program(parent, key);
        PROGRAMS.put(key, program);
        return program;
    }

    private static Shader shader(IrisRenderingPipeline parent, Key key) {
        var source = Source.of(parent, key);
        return SHADERS.computeIfAbsent(source.key(), _ -> new Shader(parent, source));
    }

    private static boolean available(IrisRenderingPipeline parent, ProgramKey key) {
        return GuestProgramResolver.contractSource(parent, key) != null || key.oit() == null
                && ((IrisRenderingPipelineAccessor) parent).flywheel$resolver()
                                                           .resolveNullable(key.role().programId) != null;
    }

    private static Key key(PackRole role, Material material, InstanceType<?> type, boolean embedded,
                           boolean indirect, Phase phase, Terrain terrain, OitPass pass) {
        var program = ProgramKey.of(role.forMaterial(material), indirect, indirect ? null : type, material, embedded,
                role == PackRole.DAMAGED,
                indirect ? InstanceTypeIds.generation() : 0);
        if (pass != null) program = program.withOit(pass);
        return new Key(program, material.transparency(), material.depthTest(),
                GuestProgramResolver.depthWrite(owner, program,
                        material.writeMask().depth()), material.writeMask().color(),
                !role.shadow && material.backfaceCulling(),
                !role.shadow && material.polygonOffset(), phase, terrain, false);
    }

    /**
     * The pack's emissive program fed retained far-layer emissive records ({@link FarLayerMainGuest}) in {@code phase}:
     * the colour pass, or the depth-only redraw ({@code depthFill}).
     */
    public static Program farLayerEmissive(Phase phase, boolean depthFill) {
        var parent = parent();
        var material = FarLayerMainGuest.EMISSIVE;
        var program = ProgramKey.of(PackRole.ADDITIVE.forMaterial(material), true, null, material, false, false, 0)
                                .withFarLayer();
        return program(parent, new Key(program, material.transparency(), material.depthTest(),
                depthFill || GuestProgramResolver.depthWrite(owner, program, material.writeMask().depth()),
                !depthFill && material.writeMask().color(), material.backfaceCulling(), material.polygonOffset(),
                phase, null, false));
    }

    private static Key depthFillKey(PackRole role, Material material, InstanceType<?> type, boolean embedded,
                                    boolean indirect) {
        var colour = key(role, material, type, embedded, indirect, Phase.TRANSLUCENT, null, null);
        return new Key(colour.program(), colour.transparency(), colour.depthTest(), true, false, colour.cull(),
                colour.offset(), colour.phase(), null, false);
    }

    private static Key staticShadowKey(Material material) {
        var key = key(PackRole.SHADOW, material, InstanceTypes.TRANSFORMED, false, false, Phase.SHADOW, null, null);
        return new Key(key.program(), key.transparency(), key.depthTest(), key.depthWrite(), key.colorWrite(),
                key.cull(), key.offset(), key.phase(), null, true);
    }

    private static Key terrainKey(boolean cutout, boolean translucent, boolean shadow, OitPass pass,
                                  List<Identifier> overlays) {
        var phase = shadow ? Phase.SHADOW : translucent ? Phase.TRANSLUCENT : Phase.OPAQUE;
        var role = shadow ? PackRole.SHADOW : translucent ? PackRole.TERRAIN_TRANSLUCENT : PackRole.TERRAIN;
        return key(role, TERRAIN_MATERIAL, null, false, false, phase, new Terrain(cutout, translucent,
                TerrainVertexFormat.current(), overlays.size() > MAX_OVERLAYS ? List.of() : overlays), pass);
    }

    private static ProgramId nativeId(Terrain terrain, boolean shadow) {
        return terrain.translucent() ? ProgramId.Water : shadow
                ? (terrain.cutout() ? ProgramId.ShadowCutout : ProgramId.ShadowSolid)
                : terrain.cutout() ? ProgramId.TerrainCutout : ProgramId.TerrainSolid;
    }

    private record Key(ProgramKey program, Transparency transparency,
                       DepthTest depthTest, boolean depthWrite,
                       boolean colorWrite,
                       boolean cull, boolean offset, Phase phase, Terrain terrain, boolean staticGeometry) {
        // Lookup runs once per selected draw. Hash the fields that separate common draw states.
        // Record equality still compares the entire shader and pipeline configuration.
        @Override
        public int hashCode() {
            int hash = 31 * program.role().ordinal() + program.materialVertex().hashCode();
            hash = 31 * hash + Objects.hashCode(program.materialFragment());
            hash = 31 * hash + Objects.hashCode(program.type());
            hash = 31 * hash + Objects.hashCode(program.cutout());
            hash = 31 * hash + Objects.hashCode(program.oit());
            hash = 31 * hash + transparency.ordinal();
            hash = 31 * hash + depthTest.ordinal();
            hash = 31 * hash + phase.ordinal();
            int flags = (program.embedded() ? 1 : 0) | (program.unlit() ? 2 : 0) | (cull ? 4 : 0)
                    | (depthWrite ? 8 : 0) | (colorWrite ? 16 : 0) | (offset ? 32 : 0);
            return 31 * hash + flags;
        }
    }

    private record Terrain(boolean cutout, boolean translucent, VertexFormat format, List<Identifier> overlays) {
    }

    // program: resolved, with the velocity input outside shadows; terrain keeps its own key.
    private record ShaderKey(ProgramKey program, @Nullable ContractProgram contract, GuestShaders.Capture capture,
                             Phase phase, @Nullable Terrain terrain, boolean staticGeometry) {
    }

    private record Source(ShaderKey key, ProgramSource source) {
        static Source of(IrisRenderingPipeline parent, Key key) {
            var terrain = key.terrain();
            if (terrain != null) {
                boolean shadow = key.program().role().shadow;
                var nativeSource = ((IrisRenderingPipelineAccessor) parent).flywheel$resolver()
                                                                           .resolve(nativeId(terrain, shadow))
                                                                           .orElseThrow();
                var forward = ForwardOit.get(parent);
                return new Source(new ShaderKey(key.program(), null, GuestShaders.Capture.EARLY, key.phase(), terrain,
                        false),
                        key.program().oit() != null && !shadow && forward != null ? forward.source(nativeSource)
                                : nativeSource);
            }
            var resolved = GuestProgramResolver.resolve(parent, key.program());
            var program = resolved.program();
            if (!program.role().shadow) program = program.withVelocity();
            var capture = key.staticGeometry() ? GuestShaders.Capture.EARLY : GuestShaders.capture(resolved.source(),
                    program, key.depthWrite(), key.depthTest().compareOp != CompareOp.ALWAYS_PASS,
                    "guest/" + program.cacheName());
            return new Source(new ShaderKey(program, resolved.contract(), capture, key.phase(), null,
                    key.staticGeometry()),
                    resolved.source());
        }
    }

    // The target list includes Iris's main/alternate choice for each attachment. Iris owns the
    // framebuffers, including reattaching their depth views on resize.
    private record Attachments(boolean shadow, List<ColorAttachmentPlan.Target> targets) {
    }

    private record ComputeKey(Identifier source, @Nullable InstanceType<?> type, boolean blocks) {
    }

    /**
     * One draw state of a resolved program's shader.
     */
    public static final class Program {
        private final Shader shader;
        private final BlendMode blend;
        private final GraphicsPipeline pipeline;

        private Program(IrisRenderingPipeline parent, Key key) {
            shader = shader(parent, key);
            var stateBuilder = (key.program().crumbling() ? CrumblingPipelines.stateBuilder(key.depthTest(), key.cull(),
                    false)
                    : InstancingPipeline.stateBuilder(key.transparency(), key.depthTest(),
                    shader.oit == null && key.depthWrite(), key.colorWrite(), key.cull(),
                    key.offset(), key.program().embedded())).withLocation(ResourceUtil.rl(shader.name))
                                                            .withVertexShader(ResourceUtil.rl("iris/guest"))
                                                            .withFragmentShader(ResourceUtil.rl("iris/guest"))
                                                            .withVertexBinding(0, shader.formats.getFirst());
            if (key.terrain() == null && !key.staticGeometry()) stateBuilder.withVertexBinding(1, EXTRAS);
            if (shader.oit != null) stateBuilder.withColorTargetState(PipelineOps.colorTarget(Optional.of(
                    shader.oitPass == OitPass.DEPTH_RANGE ? BlendFunction.MAX : BlendFunction.ADDITIVE),
                    GpuFormat.RGBA32_FLOAT, ColorTargetState.WRITE_ALL));
            RenderPipeline state = stateBuilder.build();
            // Records past the main far plane test the main depth at that plane (GL: around the draws).
            if (key.program().farLayer()) DepthClamps.add(state);
            BlendMode inheritedBlend = null;
            if (!state.getColorTargetStates().isEmpty() && state.getColorTargetStates().getFirst().blendFunction()
                                                                .isPresent()) {
                var function = state.getColorTargetStates().getFirst().blendFunction().get();
                inheritedBlend = new BlendMode(GlConst.toGl(function.color().sourceFactor()),
                        GlConst.toGl(function.color().destFactor()),
                        GlConst.toGl(function.alpha().sourceFactor()), GlConst.toGl(function.alpha().destFactor()));
            }
            blend = shader.blendOverride == null ? inheritedBlend : shader.blendOverride.blendMode();
            pipeline = shader.pipeline(state, blends(blend, shader.bufferBlends, shader.drawBuffers));
        }

        /** Adjacent guest draws can switch pipelines in one pass when no storage barrier is needed. */
        public boolean sharesPass(Program other) {
            return shader.framebuffer != null && shader.framebuffer == other.shader.framebuffer
                    && shader.clipDistances == other.shader.clipDistances
                    && !shader.storageWrites && !other.shader.storageWrites;
        }

        public IrisRenderPass open() {
            return shader.open();
        }

        public void bind(IrisRenderPass pass, Map<String, List<GpuBufferSlice>> buffers, Map<String, Long> texels,
                         GpuTextureView albedo, GpuSampler sampler) {
            shader.bind(pass, pipeline, blend, buffers, texels, albedo, sampler);
        }

        /**
         * Whether the shader samples retained material maps ({@link FarMaterialTextures}).
         */
        public boolean materialMaps() {
            return shader.materialMaps;
        }

        /**
         * Albedo from the draw command's slot: batches may mix textures.
         */
        public boolean bindless() {
            return shader.bindless;
        }

        public boolean velocity() {
            return shader.velocity;
        }

        /**
         * {@link GuestShaders.Stages#clipDistances}: OpenGL draws enable them ({@link GuestClipDistances}).
         */
        public int clipDistances() {
            return shader.clipDistances;
        }

        public void crumblingTexture(GpuTextureView texture) {
            shader.crumbling = texture;
        }

        /**
         * The render origin captured static vertices are placed relative to.
         */
        public void staticOrigin(Vec3i origin) {
            shader.staticOrigin.set(origin.getX(), origin.getY(), origin.getZ());
        }

        private void close() {
            Iris.getRenderBackend().retire(pipeline::close);
        }
    }

    private static final class Shader {
        private final IrisRenderingPipeline parent;
        private final String name;
        private final List<VertexFormat> formats;
        private final GraphicsShader shader;
        private final DrawUniforms uniforms;
        private final ColorAttachmentPlan.Program outputs;
        private final RenderFramebuffer framebuffer;
        private final FramebufferDescription description;
        private final Vector2i viewport = new Vector2i();
        private final boolean storageWrites;
        private final int[] drawBuffers;
        private final BlendModeOverride blendOverride;
        private final List<BufferBlendInformation> bufferBlends;
        private final AlphaTest alpha;
        private final List<PipelineState.Attribute> attributes;
        private final GpuBuffer zeroVertices;
        private final boolean shadow;
        private final boolean velocity;
        private final GuestOit oit;
        private final OitPass oitPass;
        private final boolean flatten;
        private final boolean bindless;
        private final int clipDistances;
        private final boolean capturesLight;
        private final boolean materialMaps;
        private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
        private Map<String, Long> texels = Map.of();
        private GpuTextureView albedo;
        private GpuSampler sampler;
        private GpuTextureView crumbling;
        private final Vector3i staticOrigin = new Vector3i();

        private Shader(IrisRenderingPipeline parent, Source source) {
            this.parent = parent;
            var access = parent;
            var key = source.key();
            var terrain = key.terrain();
            var programKey = terrain == null ? key.program() : key.program().forNative();
            shadow = key.program().role().shadow;
            oitPass = key.program().oit();
            oit = oitPass == null ? null : Objects.requireNonNull(GuestOit.get(parent, shadow));
            boolean frozen = key.staticGeometry();
            formats = terrain != null ? List.of(terrain.format()) : frozen ? List.of(STATIC_VERTICES) : FORMATS;
            var packSource = source.source();
            capturesLight = terrain == null && !frozen && GuestShaders.capturesLight(packSource);
            boolean authored = key.contract() != null;
            var packState = terrain == null ? GuestProgramResolver.state(parent, programKey, key.contract(),
                    packSource) : null;
            AlphaTest fallbackAlpha = terrain == null ? programKey.alphaTest()
                    // Iris (SHADOW_)SODIUM_TERRAIN_* alpha tests.
                    : terrain.translucent() ? (shadow ? AlphaTests.ONE_TENTH_ALPHA
                    : AlphaTests.NON_ZERO_ALPHA) : terrain.cutout() ? AlphaTests.HALF_ALPHA : AlphaTests.OFF;
            alpha = terrain != null && oit != null && !shadow
                    && oit.spec(oitPass).oit().forward() != null ? AlphaTests.OFF
                    : terrain == null ? packState.alpha() : packSource.getDirectives().getAlphaTestOverride()
                                                                      .orElse(fallbackAlpha);
            GuestShaders.OitSpec oitSpec = oit == null ? null : oit.spec(oitPass);
            boolean glyph = packState != null && packState.grayscale();
            // The texture table variant, else Iris's albedo binding.
            GuestShaders.Stages stages = terrain == null && !frozen && programKey.indirect() && !programKey.crumbling()
                    && !programKey.farLayer() && GuestBindless.available() ? GuestShaders.build(parent, packSource, alpha,
                    programKey.withBindless(), authored, oitSpec, glyph, key.capture()) : null;
            boolean table = stages != null;
            if (terrain != null) {
                var terrainStages = oit == null ? GuestTerrainShaders.build(parent, packSource, alpha,
                        shadow, terrain.overlays(), terrain.translucent())
                        : GuestTerrainShaders.buildOit(parent, packSource, alpha,
                        packSource.getDirectives().getDrawBuffers(), oitSpec, terrain.overlays());
                stages = new GuestShaders.Stages(terrainStages.vertex(), terrainStages.geometry(), null, null,
                        terrainStages.fragment());
            } else if (frozen) {
                stages = GuestShaders.buildStaticShadow(parent, packSource, alpha, programKey, authored);
            } else if (stages == null) {
                stages = Objects.requireNonNull(GuestShaders.build(parent, packSource, alpha, programKey, authored,
                        oitSpec, glyph, key.capture()));
            }

            name = "flywheel_" + programKey.cacheName() + (terrain == null ? "" : "_terrain_" + terrain.cutout() + "_" + terrain.translucent())
                    + (frozen ? "_far_static" : "");
            clipDistances = stages.clipDistances();
            if (clipDistances > 0 && VkContext.isVulkanHost() && !VkCaps.SHADER_CLIP_DISTANCE_NEGOTIATED) {
                throw new BackendUnavailableException(name + " writes clip distances; the device lacks "
                        + "shaderClipDistance");
            }
            var oitDescription = oit == null ? null : oit.description(oitPass);
            int[] drawBuffers = packSource.getDirectives().getDrawBuffers();
            if (oit != null) drawBuffers = IntStream.range(0, oitDescription.colorAttachmentCount()).toArray();
            this.drawBuffers = drawBuffers;
            var attachmentBuilder = new ColorAttachmentPlan.Builder();
            attachmentBuilder.program(name, drawBuffers, parent.getWorldTargets().getFlippedBuffers(key.phase()));
            var attachmentPlan = attachmentBuilder.buildGroups(GuestOit.maxColorAttachments())
                                                  .stream().filter(plan -> plan.programNames().contains(name))
                                                  .findFirst().orElseThrow();
            outputs = attachmentPlan.program(name);
            // The dump tells capture variants apart; they share the Iris shader name.
            String dumpName = key.capture() == GuestShaders.Capture.EARLY ? name
                    : name + "_" + key.capture().name().toLowerCase(Locale.ROOT);
            var prepared = prepare(parent, key, preprocessed(dumpName, stages), name, outputs);
            // Iris chooses normal and specular maps from the bound albedo once per draw. Geometry
            // programs using those samplers must keep separate bindings for different textures.
            boolean separateMaps = stages.geometry() != null && IrisSamplers.hasPBRSamplers(prepared.resources());
            if (table && (separateMaps || VkContext.isVulkanHost()
                    && !GuestBindless.admits(prepared.shader(), outputs.attachmentCount()))) {
                table = false;
                prepared.uniforms().close();
                prepared = prepare(parent, key, preprocessed(dumpName, Objects.requireNonNull(GuestShaders.build(parent,
                        packSource, alpha, programKey, authored, oitSpec, glyph, key.capture()))), name, outputs);
            }
            bindless = table;
            uniforms = prepared.uniforms();
            var resources = prepared.resources();
            var patched = prepared.shader();
            if (bindless && VkContext.isVulkanHost()) patched = GuestBindless.declareTable(patched);
            flatten = key.program().role() == PackRole.PARTICLES_FLATTEN;
            storageWrites = patched.layout().descriptors().stream().anyMatch(d -> d.access().writes());
            if (oit != null || flatten) {
                framebuffer = null;
            } else {
                var attachments = new Attachments(shadow, attachmentPlan.targets());
                framebuffer = FRAMEBUFFERS.computeIfAbsent(attachments, _ -> {
                    var targets = (IrisRenderingPipelineAccessor) access;
                    if (shadow) return targets.flywheel$shadowTargets().get().createMergedFramebuffer(attachmentPlan);
                    return targets.flywheel$renderTargets().createMergedFramebuffer(attachmentPlan, true);
                });
            }
            // Formats only: OIT and flatten targets are allocated by the passes that draw into them.
            description = flatten ? ParticleFlattenTargets.description(parent) : oit != null ? oitDescription
                    : new FramebufferDescription(framebuffer.getColorViews(), framebuffer.getDepthView() == null
                    ? null : framebuffer.getDepthView().texture().getFormat());
            if (oit != null) {
                blendOverride = null;
                bufferBlends = List.of();
            } else if (terrain == null) {
                blendOverride = packState.blend();
                bufferBlends = flatten ? GuestParticleFlatten.BUFFER_BLENDS : packState.bufferBlends();
            } else {
                blendOverride = packSource.getDirectives().getBlendModeOverride()
                                          .orElse(nativeId(terrain, shadow).getBlendModeOverride());
                bufferBlends = packSource.getDirectives().getBufferBlendOverrides();
            }
            GpuBuffer fallback = null;
            if (bindless) GuestBindless.prepareTable();
            shader = Iris.getRenderBackend().createGraphicsShader(name, patched, resources, uniforms);
            try {
                var layout = shader.getSource().layout();
                velocity = layout.descriptors().stream().anyMatch(d -> d.name().equals("_FlwGuestMotion"));
                materialMaps = layout.descriptors().stream().anyMatch(d -> d.name().equals(FarMaterialTextures.BLOCK));
                uniforms.resolveLayout(layout);
                attributes = WorldShaderTransformer.attributes(
                        shader.getSource().sources().get(PatchShaderType.VERTEX), formats);
                int fallbackBinding = WorldShaderTransformer.fallbackVertexBinding(formats);
                fallback = attributes.stream().anyMatch(attribute -> attribute.binding() == fallbackBinding)
                        ? RenderSystem.getDevice().createBuffer(() -> "flywheel guest zero vertex attributes",
                        GpuBuffer.USAGE_VERTEX, ByteBuffer.allocateDirect(32)) : null;
                zeroVertices = fallback;
                velocityDemanded |= velocity;
            } catch (RuntimeException failure) {
                if (fallback != null) fallback.close();
                shader.close();
                uniforms.close();
                throw failure;
            }
        }

        private static Map<PatchShaderType, String> preprocessed(String name, GuestShaders.Stages stages) {
            var sources = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            sources.put(PatchShaderType.VERTEX, stages.vertex());
            sources.put(PatchShaderType.FRAGMENT, stages.fragment());
            if (stages.geometry() != null) sources.put(PatchShaderType.GEOMETRY, stages.geometry());
            if (stages.tessControl() != null) sources.put(PatchShaderType.TESS_CONTROL, stages.tessControl());
            if (stages.tessEval() != null) sources.put(PatchShaderType.TESS_EVAL, stages.tessEval());
            sources.replaceAll((stage, text) -> NativeShaderPreprocessor.preprocessKind(text,
                    "flywheel:iris/guest/" + stage, switch (stage) {
                        case VERTEX -> Shaderc.shaderc_vertex_shader;
                        case FRAGMENT -> Shaderc.shaderc_fragment_shader;
                        case GEOMETRY -> Shaderc.shaderc_geometry_shader;
                        case TESS_CONTROL -> Shaderc.shaderc_tess_control_shader;
                        case TESS_EVAL -> Shaderc.shaderc_tess_evaluation_shader;
                        case COMPUTE -> Shaderc.shaderc_compute_shader;
                    }, Map.of()));
            if (Compilation.DUMP_SHADER_SOURCE) {
                GuestShaders.dump("flywheel:iris/" + name, new GuestShaders.Stages(sources.get(PatchShaderType.VERTEX),
                        sources.get(PatchShaderType.GEOMETRY), null, null, sources.get(PatchShaderType.FRAGMENT)));
            }
            return sources;
        }

        private GraphicsPipeline pipeline(RenderPipeline state, List<BlendMode> blends) {
            return shader.createPipeline(new PipelineState(description, outputs.remapBlends(blends), attributes, 0,
                    state, shadow, zeroVertices, formats));
        }

        private static void addOverlaySamplers(ProgramSamplers resources, int count) {
            var samplers = RenderSystem.getSamplerCache();
            resources.addDrawTextureSampler(new TextureBinding("flywheel/terrain_overlay/lightmap",
                    () -> Minecraft.getInstance().gameRenderer.lightmap(), () -> GlSampler.LINEAR,
                    () -> samplers.getClampToEdge(FilterMode.LINEAR)), false, "TerrainOverlayLightmap");
            for (int index = 0; index < count; index++) {
                int overlay = index;
                resources.addDrawTextureSampler(new TextureBinding("flywheel/terrain_overlay/texture/" + index,
                                () -> TerrainOverlayDraw.overlays().get(overlay).texture(), () -> GlSampler.NEAREST,
                                () -> TerrainOverlayDraw.overlays().get(overlay).sampler()), false,
                        "TerrainOverlayTexture" + index);
                resources.addDrawTextureSampler(new TextureBinding("flywheel/terrain_overlay/metadata/" + index,
                        () -> TerrainOverlayDraw.overlays().get(overlay).metadata(), () -> GlSampler.NEAREST,
                        () -> samplers.getClampToEdge(FilterMode.NEAREST)), false, "TerrainOverlayMetadata" + index);
            }
        }

        private PreparedShader prepare(IrisRenderingPipeline parent, ShaderKey key,
                                       Map<PatchShaderType, String> sources, String name,
                                       ColorAttachmentPlan.Program outputs) {
            var terrain = key.terrain();
            var matrices = WorldShaderTransformer.patchMatrices(sources, false);
            var preparedSources = key.program().farLayer() ? FarLayerMainGuest.UNIFORMS.hoist(matrices) : matrices;
            var layout = VulkanShaderPatcher.discover(preparedSources).layout();
            var uniforms = new DrawUniforms(layout);
            uniforms.useFrameUniforms(parent.getFrameUniforms());
            CommonUniforms.addDrawUniforms(uniforms);
            uniforms.setUniformBuffers(() -> buffers);
            if (key.staticGeometry()) {
                uniforms.uniform3i(UniformUpdateFrequency.CUSTOM, "_flw_staticCamera", () -> staticOrigin);
            }
            if (terrain != null) {
                uniforms.uniform3i(UniformUpdateFrequency.PER_FRAME, "_flw_sodiumCameraInt",
                        () -> new Vector3i(GuestTerrainGate.cameraIntX, GuestTerrainGate.cameraIntY,
                                GuestTerrainGate.cameraIntZ));
                uniforms.uniform3f(UniformUpdateFrequency.PER_FRAME, "_flw_sodiumCameraFrac",
                        () -> new Vector3f(GuestTerrainGate.cameraFracX, GuestTerrainGate.cameraFracY,
                                GuestTerrainGate.cameraFracZ));
            }
            var resources = new GuestProgramSamplers(parent.getPackSamplers(), layout, EXTERNAL_STORAGE);
            resources.setExternalBindings(unit -> switch (unit) {
                case 0 -> new TextureBinding("world/texture/0", () -> albedo, () -> GlSampler.NEAREST, () -> sampler);
                case 1 -> new TextureBinding("world/texture/1", () -> Minecraft.getInstance()
                        .gameRenderer.overlayTexture().getTextureView(), () -> GlSampler.NEAREST);
                case 2 -> new TextureBinding("world/texture/2", () -> Minecraft.getInstance()
                        .gameRenderer.lightmap(), () -> GlSampler.LINEAR);
                default -> throw new IllegalArgumentException("Unknown guest sampler " + unit);
            });
            resources.addDrawTextureSampler(new TextureBinding("flywheel/crumbling", () -> crumbling,
                    () -> GlSampler.NEAREST), false, "_flw_crumblingTex");
            resources.addDrawTextureSampler(new TextureBinding(GuestLodOcclusion.TERRAIN_DEPTH_KEY,
                    GuestLodOcclusion::terrainDepth, () -> GlSampler.NEAREST), false, GuestLodOcclusion.TERRAIN_DEPTH);
            if (key.program().role() == PackRole.PARTICLES_HANDOFF) {
                resources.addDrawTextureSampler(new TextureBinding(ParticleFlattenTargets.SAMPLER,
                        ParticleFlattenTargets::target, () -> GlSampler.NEAREST), false, GuestParticleFlatten.TARGET);
                resources.addDrawTextureSampler(new TextureBinding(ParticleFlattenTargets.IDS_SAMPLER,
                        ParticleFlattenTargets::ids, () -> GlSampler.NEAREST), false, GuestParticleFlatten.TARGET_IDS);
            }
            if (terrain != null && !terrain.overlays().isEmpty()) {
                addOverlaySamplers(resources, terrain.overlays().size());
            }
            for (var descriptor : layout.descriptors()) {
                if (descriptor.kind() == ShaderResourceLayout.Kind.SAMPLER && descriptor.type().endsWith("BUFFER")) {
                    var samplerName = descriptor.name();
                    resources.addTexelSampler(samplerName, "flywheel/" + samplerName, () -> texels.get(samplerName));
                }
            }
            boolean shadow = key.program().role().shadow;
            var flipped = ImmutableSet.copyOf(shadow ? parent.getFlippedBeforeShadow()
                    : parent.getWorldTargets().getFlippedBuffers(key.phase()));
            parent.addGbufferOrShadowSamplers(resources, resources, () -> flipped, shadow, true, true, true,
                    shadow ? Phase.SHADOW : key.phase());
            if (oit != null) {
                for (var descriptor : layout.descriptors())
                    if (descriptor.kind() == ShaderResourceLayout.Kind.SAMPLER
                            && (descriptor.name().equals("_flw_depthRange") || descriptor.name()
                                                                                         .equals("_flw_blueNoise")
                            || descriptor.name().startsWith("_flw_coefficients"))) {
                        String samplerName = descriptor.name();
                        resources.addDrawTextureSampler(new TextureBinding("flywheel/oit/" + samplerName, () ->
                                oitPass == OitPass.DEPTH_RANGE && samplerName.equals("_flw_depthRange")
                                        ? NoiseTextures.BLUE_NOISE.#if MC >= 26.4 textureView() #else getTextureView() #endif
                                        : oit.texture(samplerName),
                                () -> GlSampler.NEAREST), false, samplerName);
                    }
                var forward = oit.spec(oitPass).oit().forward();
                if (forward != null && oitPass == OitPass.EVALUATE) {
                    resources.addTextureImage(oit.image("_flw_forwardSurfaceClaim"), InternalTextureFormat.R32UI,
                            "_flw_forwardSurfaceClaim");
                    for (int slot = 0; slot < forward.waterBuffers().length; slot++) {
                        String imageName = "_flw_forwardWater" + slot;
                        resources.addTextureImage(oit.image(imageName), InternalTextureFormat.RGBA32UI,
                                imageName);
                    }
                }
            }
            resources.finish();
            var patched = resources.patch(name, preparedSources, uniforms, outputs);
            return new PreparedShader(resources, uniforms, patched);
        }

        IrisRenderPass open() {
            var colors = flatten ? ParticleFlattenTargets.colors(parent)
                    : oit == null ? framebuffer.getColorViews() : oit.colors(oitPass);
            var depth = flatten ? ParticleFlattenTargets.depth(parent)
                    : oit == null ? framebuffer.getDepthView() : oit.depth();
            var size = colors.isEmpty() ? depth.texture() : colors.getFirst().texture();
            return Iris.getRenderBackend()
                       .createRenderPass("flywheel:iris/guest", description, colors, depth,
                               viewport.set(size.getWidth(0), size.getHeight(0)));
        }

        void bind(IrisRenderPass pass, GraphicsPipeline pipeline, BlendMode blend,
                  Map<String, List<GpuBufferSlice>> buffers, Map<String, Long> texels, GpuTextureView albedo,
                  GpuSampler sampler) {
            for (var descriptor : shader.getSource().layout().descriptors()) {
                if (descriptor.kind() != ShaderResourceLayout.Kind.UNIFORM_BUFFER
                        && descriptor.kind() != ShaderResourceLayout.Kind.STORAGE_BUFFER) continue;
                var slices = buffers.get(descriptor.name());
                if (slices == null) this.buffers.remove(descriptor.name());
                else this.buffers.put(descriptor.name(), slices);
            }
            this.texels = texels;
            this.albedo = albedo;
            this.sampler = sampler;
            // Iris derives atlasSize and the PBR maps from frontend Sampler0 binds, which Iris render passes bypass.
            parent.onSetAlbedoTex(albedo);
            CapturedRenderingState.INSTANCE.setCurrentAlphaTest(alpha.reference());
            CapturedRenderingState.INSTANCE.setBlendMode(blend);
            var mc = Minecraft.getInstance();
            CommonUniforms.writeDrawUniforms(uniforms);
            uniforms.evaluateLocalValues(mc.level.getGameTime(), SystemTimeUniforms.COUNTER.getAsInt());
            // Iris resolves draw bindings and prepares storage-image access when binding the pipeline.
            pass.bindPipeline(pipeline);
            // Resource uploads can resume a packed pass at attachment size; restore its native viewport after binding.
            if (oit != null) oit.bindViewport(pass);
        }

        private void close() {
            if (zeroVertices != null) Iris.getRenderBackend().retire(zeroVertices::close);
            Iris.getRenderBackend().retire(shader::close);
            uniforms.close();
        }

        private record PreparedShader(ProgramSamplers resources, DrawUniforms uniforms,
                                      PatchedShader shader) {
        }
    }

    /**
     * A compute kernel; each dispatch binds its caller's blocks.
     */
    public static final class Compute {
        private final boolean concurrent;
        private final ComputePipeline pipeline;
        private final DrawUniforms uniforms;
        private Map<String, List<GpuBufferSlice>> buffers = Map.of();

        private Compute(IrisRenderingPipeline parent, ComputeKey key, Set<String> storage) {
            concurrent = parent.allowConcurrentCompute();
            var type = key.type();
            var kernel = FlwPrograms.SOURCES.get(key.source());
            var roots = new ArrayList<SourceComponent>();
            if (type != null) {
                roots.add(FlwPrograms.SOURCES.get(FRAME_UNIFORMS));
                if (key.blocks()) roots.add(HeapComponent.CULL);
                roots.addAll(StructComponent.of(type.structs(), HeapComponent.CULL));
                roots.add(new InstanceStructComponent(type));
                roots.add(new SsboInstanceComponent(type));
                roots.add(InstanceStructComponent.typeShader(type, FlwPrograms.SOURCES.get(type.cullShader())));
            }
            roots.add(kernel);
            String name = "flywheel_" + ResourceUtil.toDebugFileNameNoExtension(key.source())
                    + (type == null ? "" : "_" + ResourceUtil.toDebugFileNameNoExtension(type.vertexShader()))
                    + (key.blocks() ? "_blocks" : "");
            var sources = Map.of(PatchShaderType.COMPUTE, NativeShaderPreprocessor.preprocessKind(
                    ShaderAssembly.assemble(ctx -> {
                        if (type != null) ctx.define("_FLW_FRAME_UNIFORMS_TAIL", "vec4 _flw_guestPlanes[6];");
                        if (key.blocks()) ctx.define("_FLW_GUEST_BLOCKS");
                    }, roots), name, Shaderc.shaderc_compute_shader, Map.of()));
            var layout = VulkanShaderPatcher.discover(sources).layout();
            uniforms = new DrawUniforms(layout);
            uniforms.setUniformBuffers(() -> buffers);
            try {
                var resources = new GuestProgramSamplers(parent.getPackSamplers(), layout, storage);
                resources.finish();
                pipeline = Iris.getRenderBackend().createComputePipeline(name,
                        resources.patch(name, sources, uniforms, null), resources, uniforms);
            } catch (RuntimeException failure) {
                uniforms.close();
                throw failure;
            }
        }

        public void dispatch(Map<String, List<GpuBufferSlice>> buffers, Vector3i groups) {
            this.buffers = buffers;
            // Iris orders GL dispatches only for packs that do not allow concurrent compute.
            if (concurrent && !VkContext.isVulkanHost()) {
                IrisRenderSystem.memoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
            }
            pipeline.dispatch(groups, null);
        }

        private void close() {
            Iris.getRenderBackend().retire(pipeline::close);
            uniforms.close();
        }
    }
}
