package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.far.FarSurface;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import dev.engine_room.flywheel.iris.mixin.IrisDhProgramAccessor;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector2i;
import org.joml.Vector3i;
import org.jspecify.annotations.Nullable;
import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The pack's opaque DH program shading this frame's retained surfaces: one pixel quad per covered surface pixel,
 * compacted on the GPU into one indirect draw. The LoD pass draws into DH's terrain targets and depth before Iris
 * copies that depth for {@code dhDepthTex1}; the main pass draws within vanilla's radius into the gbuffers with main
 * depth. Built with Iris's DH programs, released with its terrain program. Render thread.
 */
public final class FarDhProgram {
    /**
     * Engine storage blocks of the variant and its compaction.
     */
    private static final Set<String> STORAGE = Set.of("_FlwFarCommand", "_FlwFarPixels");
    private static final String NAME = "flywheel_far_dh";
    private static final String COMPACT_NAME = "flywheel_far_dh_compact";
    private static final String COMPACT = """
            layout(local_size_x = 256) in;
            uniform sampler2D _flw_farDepth;
            layout(std430) buffer _FlwFarCommand {
                uint count; uint instanceCount; uint firstIndex; int baseVertex; uint baseInstance;
            };
            layout(std430) writeonly buffer _FlwFarPixels { uint _flw_farPixels[]; };
            shared uint groupCount;
            shared uint groupBase;
            void main() {
                if (gl_LocalInvocationID.x == 0u) groupCount = 0u;
                barrier();
                ivec2 size = textureSize(_flw_farDepth, 0);
                uint pixel = gl_GlobalInvocationID.x;
                bool kept = false;
                if (pixel < uint(size.x * size.y)) {
                    ivec2 at = ivec2(int(pixel) % size.x, int(pixel) / size.x);
                    kept = texelFetch(_flw_farDepth, at, 0).r != 0.0;
                }
                uint localIndex = 0u;
                if (kept) localIndex = atomicAdd(groupCount, 1u);
                barrier();
                if (gl_LocalInvocationID.x == 0u && groupCount != 0u) {
                    groupBase = atomicAdd(instanceCount, groupCount);
                }
                barrier();
                if (kept) _flw_farPixels[groupBase + localIndex] = pixel;
            }
            """;
    // Six indices per pixel quad, no instances yet.
    private static final ByteBuffer RESET = ByteBuffer.allocateDirect(20).order(ByteOrder.nativeOrder())
                                                      .putInt(6).putInt(0).putInt(0).putInt(0).putInt(0).flip();
    private final IrisDhProgram terrain;
    private final IrisDhProgram variant;
    private @Nullable FarStaticDhProgram staticProgram;
    private final IrisRenderingPipeline parent;
    private final ProgramSource source;
    private final State state;
    private final Vector2i viewport = new Vector2i();
    private @Nullable GraphicsShader shader;
    private GraphicsPipeline lodPipeline;
    private GraphicsPipeline mainPipeline;
    private RenderFramebuffer mainFramebuffer;
    private ComputePipeline compact;
    private DrawUniforms compactUniforms;
    private GpuBuffer indices;
    private GpuBuffer command;
    private @Nullable GpuBuffer pixels;
    private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
    private @Nullable FarSurface compacted;

    private FarDhProgram(IrisDhProgram terrain, IrisDhProgram variant,
                              @Nullable FarStaticDhProgram staticProgram, IrisRenderingPipeline parent,
                              ProgramSource source, State state) {
        this.terrain = terrain;
        this.variant = variant;
        this.staticProgram = staticProgram;
        this.parent = parent;
        this.source = source;
        this.state = state;
    }

    /**
     * The variant of {@code terrain}, Iris's opaque DH program, from its constructor; {@code null} for a program it
     * cannot take, which keeps far visuals off under that pack.
     */
    public static @Nullable FarDhProgram create(IrisDhProgram terrain, DHCompatInternal compat,
                                                     IrisRenderingPipeline parent, ProgramSource source) {
        if (!FarVisuals.available()) return null;
        if (source.getTessControlSource().isPresent() || source.getTessEvalSource().isPresent()
                || source.getGeometrySource().isPresent() || source.getDirectives().getDrawBuffers().length == 0) {
            FlwBackend.LOGGER.warn("Far visuals are off under this pack: {} needs only vertex and fragment stages "
                    + "and draw buffers", source.getName());
            return null;
        }
        var state = new State();
        var variant = state.build(compat, parent, source);
        return new FarDhProgram(terrain, variant, FarStaticDhProgram.create(compat, parent, source), parent,
                source, state);
    }

    /**
     * Whether the current pipeline's DH terrain program hosts retained surfaces. Any thread.
     */
    public static boolean hosts() {
        return current() != null;
    }

    /**
     * The current pipeline's DH depth, while Iris's render definition draws DH terrain.
     */
    public static GpuTextureView lodDepth() {
        return DHCompatInternal.current().getDepthTexture(false);
    }

    /**
     * After the retained renderer's opaque-depth cull, before Iris copies DH's opaque depth.
     */
    public static void afterOpaque() {
        var far = current();
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        var visuals = manager == null ? null : manager.farVisuals();
        var surface = visuals == null ? null : visuals.surface();
        if (far != null && surface != null) far.drawLod(surface);
    }

    /**
     * After opaque visualization: retained geometry within vanilla's radius also writes main scene depth.
     */
    public static void drawMain(FarSurface surface, RenderContext context) {
        var far = current();
        if (far != null) far.drawMain(surface, context.projection());
    }

    /**
     * The current pipeline's static container program, once built.
     */
    static @Nullable FarStaticDhProgram currentStatic() {
        var far = current();
        return far == null ? null : far.staticProgram;
    }

    private static @Nullable FarDhProgram current() {
        var compat = DHCompatInternal.current();
        return compat == null ? null : compat.flywheel$far();
    }

    public boolean prepared() {
        return shader != null;
    }

    /**
     * Builds the shader, its pipelines for both passes and the compaction kernel, with Iris's DH programs.
     */
    public void prepare() {
        if (shader != null) return;
        var backend = Iris.getRenderBackend();
        var access = (IrisDhProgramAccessor) variant;
        var resources = (GuestProgramSamplers) access.flywheel$resources();
        var uniforms = access.flywheel$uniforms();
        ColorAttachmentPlan.Program outputs = access.flywheel$outputs();
        uniforms.setUniformBuffers(() -> buffers);
        shader = backend.createGraphicsShader(NAME, resources.patch(NAME, access.flywheel$sources(), uniforms, outputs),
                resources, uniforms);
        uniforms.resolveLayout(shader.getSource().layout());
        var fixed = RenderPipeline.builder().withLocation(ResourceUtil.rl("iris/far_dh"))
                                  .withVertexShader(ResourceUtil.rl("iris/far_dh"))
                                  .withFragmentShader(ResourceUtil.rl("iris/far_dh"))
                                  .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
                                  .withColorTargetState(ColorTargetState.DEFAULT)
                                  .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                                  .build();
        var blends = outputs.blends(source.getDirectives(), null);
        lodPipeline = shader.createPipeline(new PipelineState(description(terrain.getFramebuffer()), blends, List.of(),
                0, fixed, false, null, List.of()));
        // Iris's DH framebuffers take the draw buffers sorted; the variant's outputs map onto that order.
        mainFramebuffer = ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets().createGbufferFramebuffer(
                parent.getFlippedAfterPrepare(), Arrays.stream(source.getDirectives().getDrawBuffers()).sorted()
                                                       .toArray());
        mainPipeline = shader.createPipeline(new PipelineState(description(mainFramebuffer), blends, List.of(), 0,
                fixed, false, null, List.of()));
        var sources = Map.of(PatchShaderType.COMPUTE, NativeShaderPreprocessor.preprocessKind(
                ShaderAssembly.assemble(ShaderAssembly.NO_EXTRA, List.of(new ShaderAssembly.RawSource(COMPACT_NAME,
                        COMPACT))), COMPACT_NAME, Shaderc.shaderc_compute_shader, Map.of()));
        var layout = VulkanShaderPatcher.discover(sources).layout();
        compactUniforms = new DrawUniforms(layout);
        compactUniforms.setUniformBuffers(() -> buffers);
        var compactResources = new GuestProgramSamplers(parent.getPackSamplers(), layout, STORAGE);
        state.sampler(compactResources, "_flw_farDepth", FarSurface::depth);
        compactResources.finish();
        compact = backend.createComputePipeline(COMPACT_NAME, compactResources.patch(COMPACT_NAME, sources,
                compactUniforms, null), compactResources, compactUniforms);
        var quad = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder());
        quad.putInt(0).putInt(1).putInt(2).putInt(0).putInt(2).putInt(3).flip();
        indices = RenderSystem.getDevice().createBuffer(() -> "flywheel far dh quad", GpuBuffer.USAGE_INDEX, quad);
        command = backend.createStorageBuffer("flywheel far dh command", RESET.capacity(), null);
        if (staticProgram != null && !staticProgram.prepare(terrain.getFramebuffer(), mainFramebuffer)) {
            FlwBackend.LOGGER.warn("Static far containers draw as retained surfaces under this pack: its heap cannot "
                    + "take the material map table");
            staticProgram.close();
            staticProgram = null;
        }
    }

    private static FramebufferDescription description(RenderFramebuffer framebuffer) {
        return new FramebufferDescription(framebuffer.getColorViews(),
                framebuffer.getDepthView().texture().getFormat());
    }

    private void drawLod(FarSurface surface) {
        compact(surface);
        state.mainRadius = 0;
        state.projection(NativeDepth.active() ? NativeDhProjection.uniform() : DHCompat.getProjection());
        var framebuffer = terrain.getFramebuffer();
        draw("flywheel:iris/far_dh/lod", lodPipeline, framebuffer.getColorViews(), framebuffer.getDepthView());
    }

    private void drawMain(FarSurface surface, Matrix4fc projection) {
        compact(surface);
        state.mainRadius = LodCompat.vanillaRadius();
        state.projection(NativeDepth.active() ? projection : MatrixUtils.undoRevZ(new Matrix4f(projection)));
        draw("flywheel:iris/far_dh/main", mainPipeline, mainFramebuffer.getColorViews(),
                mainFramebuffer.getDepthView());
    }

    private void compact(FarSurface surface) {
        if (compacted == surface) return;
        state.surface = surface;
        long bytes = (long) surface.width() * surface.height() * Integer.BYTES;
        var backend = Iris.getRenderBackend();
        if (pixels == null || pixels.size() < bytes) {
            if (pixels != null) backend.retire(pixels::close);
            pixels = backend.createStorageBuffer("flywheel far dh pixels", bytes, null);
            buffers.put("_FlwFarCommand", List.of(command.slice()));
            buffers.put("_FlwFarPixels", List.of(pixels.slice()));
        }
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(command.slice(), RESET.duplicate());
        compact.dispatch(new Vector3i((surface.width() * surface.height() + 255) / 256, 1, 1), null);
        GuestPipelines.computeToDraws();
        compacted = surface;
    }

    private void draw(String label, GraphicsPipeline pipeline, List<GpuTextureView> colors, GpuTextureView depth) {
        var uniforms = ((IrisDhProgramAccessor) variant).flywheel$uniforms();
        CommonUniforms.writeDrawUniforms(uniforms);
        uniforms.set3f("modelOffset", 0, 0, 0);
        uniforms.evaluateLocalValues(0, 0);
        buffers.put(state.host.block(), List.of(state.host.write()));
        boolean ignore = ImmediateState.temporarilyIgnorePass;
        ImmediateState.temporarilyIgnorePass = true;
        try (var pass = Iris.getRenderBackend().createRenderPass(label, pipeline.framebuffer(), colors, depth,
                viewport.set(depth.getWidth(0), depth.getHeight(0)))) {
            pass.setIndexBuffer(indices, IndexType.INT);
            pass.bindPipeline(pipeline);
            pass.drawIndexedIndirect(command.slice(), 1);
        } finally {
            ImmediateState.temporarilyIgnorePass = ignore;
        }
    }

    /**
     * With Iris's terrain program; the main pass framebuffer belongs to the pipeline's render targets.
     */
    public void close() {
        variant.close();
        state.host.close();
        if (staticProgram != null) staticProgram.close();
        if (shader == null) return;
        var backend = Iris.getRenderBackend();
        backend.retire(lodPipeline::close);
        backend.retire(mainPipeline::close);
        backend.retire(shader::close);
        backend.retire(compact::close);
        compactUniforms.close();
        ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets().destroyFramebuffer(mainFramebuffer);
        backend.retire(indices::close);
        backend.retire(command::close);
        if (pixels != null) backend.retire(pixels::close);
        shader = null;
    }

    /**
     * The variant's owner: Iris's opaque DH program, and through it the pipeline's DH state, which answers only once
     * the variant is built.
     */
    public interface Owner {
        @Nullable FarDhProgram flywheel$far();
    }

    /**
     * Per-draw inputs of the variant's samplers and draw uniforms, registered while its program builds.
     */
    private static final class State extends DhProgramVariant {
        private @Nullable FarSurface surface;
        private float mainRadius;
        private final Matrix4f projection = new Matrix4f();
        private final Matrix4f projectionInverse = new Matrix4f();

        private State() {
            super("_FlwFarDh");
            host.uniformMatrix("_flw_farInverseProjection", () -> surface.inverseProjection())
                .uniformMatrix("_flw_farViewToWorld", () -> surface.viewToWorld())
                .uniform1f("_flw_farMainRadius", () -> mainRadius)
                .uniformMatrix(FarDhShaders.DH_PROJECTION, () -> projection)
                .uniformMatrix(FarDhShaders.DH_PROJECTION_INVERSE, () -> projectionInverse);
        }

        private void projection(Matrix4fc dhProjection) {
            projection.set(dhProjection);
            projection.invert(projectionInverse);
        }

        @Override
        public Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed) {
            var far = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            far.putAll(transformed);
            far.put(PatchShaderType.VERTEX, FarDhShaders.vertex(transformed.get(PatchShaderType.VERTEX)));
            far.put(PatchShaderType.FRAGMENT, FarDhShaders.fragment(transformed.get(PatchShaderType.FRAGMENT)));
            return far;
        }

        @Override
        protected Set<String> storage() {
            return STORAGE;
        }

        @Override
        public void register(DrawUniforms uniforms) {
        }

        @Override
        public void register(ProgramSamplers resources) {
            sampler(resources, "_flw_farColor", FarSurface::color);
            sampler(resources, "_flw_farNormal", FarSurface::normal);
            sampler(resources, "_flw_farLight", FarSurface::light);
            sampler(resources, "_flw_farDepth", FarSurface::depth);
            sampler(resources, "_flw_farMaterial", FarSurface::material);
        }

        private void sampler(ProgramSamplers resources, String name, Function<FarSurface, GpuTextureView> target) {
            resources.addDrawTextureSampler(new TextureBinding("flywheel/far/" + name, () -> target.apply(surface),
                    () -> GlSampler.NEAREST), false, name);
        }
    }
}
