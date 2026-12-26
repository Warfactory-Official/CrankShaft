package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.opengl.GlConst;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import dev.engine_room.flywheel.iris.mixin.IrisDhProgramAccessor;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.WorldRenderTargets.Phase;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import org.joml.Vector2i;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * DH's transparent terrain as {@link GuestOit.Slot#DH} producers, or as a deferred profile's {@link FarHostOit} passes:
 * Iris records its transparent batch instead of drawing it, and a variant of the program Iris draws it with redraws
 * that batch in every pass. Built and prepared with Iris's DH programs, closed with them. Render thread.
 */
public final class FarDhOit {
    public static final GuestOit.Producer PRODUCER = new GuestOit.Producer() {
        @Override
        public boolean active() {
            var water = current();
            return water != null && !water.draws.isEmpty();
        }

        @Override
        public void draw(GuestOit oit, OitPass pass) {
            current().draw(oit, pass);
        }
    };
    private static final SingleASTTransformer<JobParameters> VIEW_DEPTH = GuestShaders.versionedTransformer();
    private static @Nullable FarDhOit recording;
    private final IrisRenderingPipeline parent;
    private final Map<OitPass, Pass> passes = new EnumMap<>(OitPass.class);
    private final List<Pass> host = new ArrayList<>(FarHostOit.PASSES);
    private final @Nullable FarHostOit graph;
    private final List<IrisDhProgram.Draw> draws = new ArrayList<>();
    private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
    private @Nullable GpuTextureView front;

    static {
        VIEW_DEPTH.setTransformation((tree, root) -> {
            root.rename("main", "_flw_dhMain");
            tree.parseAndInjectNode(VIEW_DEPTH, ASTInjectionPoint.BEFORE_DECLARATIONS, "out float _flw_oitViewZ;");
            // The later passes test the depth range pass's depth for equality.
            tree.parseAndInjectNode(VIEW_DEPTH, ASTInjectionPoint.BEFORE_DECLARATIONS, "invariant gl_Position;");
            // clip.w == -viewZ for DH's perspective projection, so the OIT library's linear depth needs no inverse.
            tree.parseAndInjectNode(VIEW_DEPTH, ASTInjectionPoint.END,
                    "void main() { _flw_dhMain(); _flw_oitViewZ = -gl_Position.w; }");
        });
    }

    private FarDhOit(IrisRenderingPipeline parent, @Nullable FarHostOit graph) {
        this.parent = parent;
        this.graph = graph;
    }

    /**
     * A DH slot producer's vertex stage: Iris's DH stage with the wavelet's view depth.
     */
    static String viewDepth(String vertex) {
        return VIEW_DEPTH.transform(vertex);
    }

    /**
     * A DH slot producer's fragment stage for {@code spec}'s pass: the pack's {@code fragment} of {@code source},
     * demoted, with the producer tail.
     */
    static String producerFragment(ProgramSource source, GuestShaders.OitSpec spec, String fragment) {
        var demoted = GuestShaders.demoteForOit(fragment);
        int[] targets = source.getDirectives().getDrawBuffers();
        // Iris's uniform patch reprints the stages without directives: the library resolves its own first.
        return NativeShaderPreprocessor.preprocessKind(GuestShaders.stage(ShaderAssembly.NO_EXTRA, List.of(),
                        source.getName(), demoted.source(), GuestOitCodegen.producerLibrary(spec,
                                GuestTerrainShaders.remapOutputs(source.getName(), targets, spec.drawBuffers(),
                                        demoted.outputs()))), "flywheel:iris/far_dh_oit/" + source.getName(),
                Shaderc.shaderc_fragment_shader, Map.of());
    }

    /**
     * A DH slot producer's outputs onto {@code description}'s wavelet attachments.
     */
    static ColorAttachmentPlan.Program outputs(IrisRenderingPipeline parent, FramebufferDescription description,
                                               String name) {
        return new ColorAttachmentPlan.Builder().program(name,
                IntStream.range(0, description.colorAttachmentCount()).toArray(),
                parent.getWorldTargets().getFlippedBuffers(Phase.TRANSLUCENT)).build(GuestOit.maxColorAttachments())
                                                .program(name);
    }

    /**
     * MAX for the depth range, else additive.
     */
    static BlendFunction blend(OitPass pass) {
        return pass == OitPass.DEPTH_RANGE ? BlendFunction.MAX : BlendFunction.ADDITIVE;
    }

    static List<BlendMode> blends(ColorAttachmentPlan.Program outputs, FramebufferDescription description,
                                  OitPass pass) {
        var function = blend(pass);
        var blend = new BlendMode(GlConst.toGl(function.color().sourceFactor()),
                GlConst.toGl(function.color().destFactor()), GlConst.toGl(function.alpha().sourceFactor()),
                GlConst.toGl(function.alpha().destFactor()));
        return outputs.remapBlends(Collections.nCopies(description.colorAttachmentCount(), blend));
    }

    /**
     * Binds the wavelet textures a DH slot producer's {@code pass} samples.
     */
    static void registerSamplers(ProgramSamplers resources, ShaderResourceLayout layout,
                                 IrisRenderingPipeline parent, OitPass pass) {
        for (var descriptor : layout.descriptors()) {
            String name = descriptor.name();
            if (descriptor.kind() != ShaderResourceLayout.Kind.SAMPLER || !(name.equals("_flw_depthRange")
                    || name.equals("_flw_blueNoise") || name.startsWith("_flw_coefficients"))) continue;
            boolean noise = pass == OitPass.DEPTH_RANGE && name.equals("_flw_depthRange");
            resources.addDrawTextureSampler(new TextureBinding("flywheel/oit/" + name, () -> noise
                    ? NoiseTextures.BLUE_NOISE.#if MC >= 26.4 textureView() #else getTextureView() #endif
                    : GuestOit.get(parent, GuestOit.Slot.DH).texture(name), () -> GlSampler.NEAREST), false, name);
        }
    }

    /**
     * The producers for {@code source}, the program Iris draws DH's transparent pass with ({@code translucent}: its
     * transparent program); {@code null} where far visuals cannot draw or the pack's DH slot is absent.
     */
    public static @Nullable FarDhOit create(DHCompatInternal compat, IrisRenderingPipeline parent,
                                            ProgramSource source, boolean translucent) {
        if (!FarVisuals.available()) return null;
        var oit = GuestOit.get(parent, GuestOit.Slot.DH);
        if (oit == null) return null;
        var water = new FarDhOit(parent, null);
        for (var pass : OitPass.VALUES) {
            if (pass == OitPass.COEFFICIENTS && !oit.hasCoefficients()) continue;
            var variant = new Variant(parent, source, oit.spec(pass));
            water.passes.put(pass, new Pass(variant.build(compat, parent, source, translucent), variant.host));
        }
        return water;
    }

    /**
     * {@code graph}'s passes for {@code source}, as {@link #create}.
     */
    static FarDhOit host(FarHostOit graph, DHCompatInternal compat, IrisRenderingPipeline parent, ProgramSource source,
                         boolean translucent) {
        var water = new FarDhOit(parent, graph);
        for (int pass = 0; pass < FarHostOit.PASSES; pass++) {
            var variant = new HostVariant(graph, pass);
            water.host.add(new Pass(variant.build(compat, parent, source, translucent), variant.host));
        }
        return water;
    }

    /**
     * The current pipeline's producers, once prepared.
     */
    public static @Nullable FarDhOit current() {
        var compat = DHCompatInternal.current();
        return compat == null ? null : compat.flywheel$water();
    }

    /**
     * Runs DH's transparent pass ({@code transparent}) recording Iris's batch for the passes. Render thread.
     */
    public void record(Runnable transparent) {
        draws.clear();
        recording = this;
        transparent.run();
        recording = null;
    }

    /**
     * Takes Iris's transparent batch while {@link #record} runs; {@code false} lets Iris draw it.
     */
    public static boolean take(List<IrisDhProgram.Draw> batch) {
        if (recording == null) return false;
        var draws = recording.draws;
        for (int i = 0, count = batch.size(); i < count; i++) {
            draws.add(batch.get(i));
        }
        return true;
    }

    public void prepare() {
        if (graph != null) {
            for (int pass = 0; pass < host.size(); pass++)
                host.get(pass).prepare(graph.target(pass, "flywheel_far_dh_host_" + pass), buffers);
            return;
        }
        var oit = GuestOit.get(parent, GuestOit.Slot.DH);
        // The pass's wavelet attachments: MAX for the depth range, else additive. As under Iris's depth-writing draw,
        // only the nearest water surface contributes: the depth range pass writes the water's own depth, which the
        // later passes test for equality.
        passes.forEach((oitPass, pass) -> {
            var description = oit.description(oitPass);
            String name = "flywheel_far_dh_oit_" + oitPass.name().toLowerCase(Locale.ROOT);
            var outputs = outputs(parent, description, name);
            pass.prepare(new Target(name, description, outputs, blends(outputs, description, oitPass),
                    PipelineOps.colorTarget(Optional.of(blend(oitPass)), GpuFormat.RGBA32_FLOAT,
                            ColorTargetState.WRITE_ALL), oitPass == OitPass.DEPTH_RANGE
                    ? new DepthStencilState(CompareOp.GREATER_THAN, true)
                    : new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)), buffers);
        });
    }

    private void draw(GuestOit oit, OitPass oitPass) {
        if (oitPass == OitPass.DEPTH_RANGE) snapshotFront(oit.depth());
        draw(passes.get(oitPass), oit.colors(oitPass), front);
    }

    /**
     * The recorded batch through {@link FarHostOit} pass {@code pass} into {@code colors} and {@code depth}.
     */
    void drawHost(int pass, List<GpuTextureView> colors, GpuTextureView depth) {
        if (!draws.isEmpty()) draw(host.get(pass), colors, depth);
    }

    private void draw(Pass pass, List<GpuTextureView> colors, GpuTextureView depth) {
        var uniforms = ((IrisDhProgramAccessor) pass.program).flywheel$uniforms();
        CommonUniforms.writeDrawUniforms(uniforms);
        // Host passes read the host's view from their block.
        if (graph != null) buffers.put(pass.host.block(), List.of(pass.host.write()));
        boolean ignore = ImmediateState.temporarilyIgnorePass;
        ImmediateState.temporarilyIgnorePass = true;
        try (var renderPass = Iris.getRenderBackend().createRenderPass("flywheel:iris/far_dh_oit", pass.pipeline.framebuffer(),
                colors, depth, new Vector2i(depth.getWidth(0), depth.getHeight(0)))) {
            for (var draw : draws) {
                uniforms.set3f("modelOffset", draw.offsetX(), draw.offsetY(), draw.offsetZ());
                uniforms.set1i("uSkyLight", draw.skyLight());
                uniforms.set1i("uBlockLight", draw.blockLight());
                renderPass.setVertexBuffer(0, draw.vertices().slice());
                renderPass.setIndexBuffer(draw.indices(), draw.indexType());
                renderPass.bindPipeline(pass.pipeline);
                renderPass.drawIndexed(draw.count(), 1, 0, 0, 0);
            }
        } finally {
            ImmediateState.temporarilyIgnorePass = ignore;
        }
    }

    // At the window's first pass: the water's own depth starts from DH's opaque depth, apart from the slot's.
    private void snapshotFront(GpuTextureView opaque) {
        int width = opaque.getWidth(0), height = opaque.getHeight(0);
        var device = RenderSystem.getDevice();
        if (front == null || front.getWidth(0) != width || front.getHeight(0) != height) {
            releaseFront();
            front = device.createTextureView(device.createTexture("flywheel far dh water front",
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, opaque.texture().getFormat(),
                    width, height, 1, 1));
        }
        device.createCommandEncoder().copyTextureToTexture(opaque.texture(), front.texture(), 0, 0, 0, 0, 0, width,
                height);
    }

    private void releaseFront() {
        if (front == null) return;
        var view = front;
        Iris.getRenderBackend().retire(() -> {
            view.close();
            view.texture().close();
        });
        front = null;
    }

    public void close() {
        passes.values().forEach(Pass::close);
        passes.clear();
        host.forEach(Pass::close);
        host.clear();
        draws.clear();
        releaseFront();
    }

    /**
     * The producers' owner: Iris's DH state.
     */
    public interface Owner {
        @Nullable FarDhOit flywheel$water();
    }

    /**
     * A variant pass's pipeline: {@code outputs} maps its outputs onto {@code description}'s attachments.
     */
    record Target(String name, FramebufferDescription description, ColorAttachmentPlan.Program outputs,
                  List<BlendMode> blends, ColorTargetState color, DepthStencilState depth) {
    }

    private static final class Pass {
        private final IrisDhProgram program;
        private final HostUniforms host;
        private @Nullable GraphicsShader shader;
        private GraphicsPipeline pipeline;
        private @Nullable GpuBuffer zeroVertices;

        private Pass(IrisDhProgram program, HostUniforms host) {
            this.program = program;
            this.host = host;
        }

        // As Iris's DH program prepares, into the target's attachments.
        private void prepare(Target target, Map<String, List<GpuBufferSlice>> buffers) {
            if (shader != null) return;
            var access = (IrisDhProgramAccessor) program;
            var resources = (GuestProgramSamplers) access.flywheel$resources();
            var uniforms = access.flywheel$uniforms();
            String name = target.name();
            uniforms.setUniformBuffers(() -> buffers);
            shader = Iris.getRenderBackend().createGraphicsShader(name,
                    resources.patch(name, access.flywheel$sources(), uniforms, target.outputs()), resources, uniforms);
            uniforms.resolveLayout(shader.getSource().layout());
            VertexFormat format = access.flywheel$vertexFormat();
            var fixed = RenderPipeline.builder().withLocation(ResourceUtil.rl("iris/far_dh_oit"))
                                      .withVertexShader(ResourceUtil.rl("iris/far_dh_oit"))
                                      .withFragmentShader(ResourceUtil.rl("iris/far_dh_oit"))
                                      .withVertexBinding(0, format).withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                      .withCull(false).withColorTargetState(target.color())
                                      .withDepthStencilState(target.depth()).build();
            var attributes = WorldShaderTransformer.attributes(shader.getSource().sources().get(PatchShaderType.VERTEX),
                    List.of(format));
            if (attributes.stream().anyMatch(attribute -> attribute.binding() == 1)) {
                var data = MemoryUtil.memCalloc(32);
                try {
                    zeroVertices = RenderSystem.getDevice()
                                               .createBuffer(() -> "flywheel far dh oit zero vertex attributes",
                                                       GpuBuffer.USAGE_VERTEX, data);
                } finally {
                    MemoryUtil.memFree(data);
                }
            }
            pipeline = shader.createPipeline(new PipelineState(target.description(), target.blends(), attributes,
                    format.getVertexSize(), fixed, false, zeroVertices));
        }

        private void close() {
            program.close();
            host.close();
            if (shader == null) return;
            var backend = Iris.getRenderBackend();
            backend.retire(pipeline::close);
            backend.retire(shader::close);
            if (zeroVertices != null) backend.retire(zeroVertices::close);
            shader = null;
        }
    }

    /**
     * The pack's transparent DH stages as one wavelet pass's producer, with the pack's own fragment shading.
     */
    private static final class Variant extends DhProgramVariant {
        private final IrisRenderingPipeline parent;
        private final ProgramSource source;
        private final GuestShaders.OitSpec spec;
        private @Nullable ShaderResourceLayout layout;

        private Variant(IrisRenderingPipeline parent, ProgramSource source, GuestShaders.OitSpec spec) {
            super("_FlwFarDhOit");
            this.parent = parent;
            this.source = source;
            this.spec = spec;
        }

        @Override
        public Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed) {
            var stages = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            stages.putAll(transformed);
            stages.put(PatchShaderType.VERTEX, viewDepth(transformed.get(PatchShaderType.VERTEX)));
            stages.put(PatchShaderType.FRAGMENT,
                    producerFragment(source, spec, transformed.get(PatchShaderType.FRAGMENT)));
            return stages;
        }

        // DH's projection stays the frame uniform: the producers draw DH's own view.
        @Override
        public Map<PatchShaderType, String> uniforms(Map<PatchShaderType, String> patched) {
            return patched;
        }

        @Override
        public ProgramSamplers resources(PackSamplers pack, ShaderResourceLayout layout) {
            this.layout = layout;
            return super.resources(pack, layout);
        }

        @Override
        protected Set<String> storage() {
            return Set.of();
        }

        @Override
        public void register(DrawUniforms uniforms) {
        }

        @Override
        public void register(ProgramSamplers resources) {
            registerSamplers(resources, layout, parent, spec.pass());
        }
    }

    /**
     * The pack's transparent DH stages as {@link FarHostOit} pass {@code pass}.
     */
    private static final class HostVariant extends DhProgramVariant {
        private final FarHostOit graph;
        private final int pass;

        private HostVariant(FarHostOit graph, int pass) {
            super("_FlwFarDhHost");
            this.graph = graph;
            this.pass = pass;
            graph.register(host);
        }

        @Override
        public Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed) {
            var stages = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            stages.putAll(transformed);
            stages.put(PatchShaderType.FRAGMENT, graph.fragment(transformed.get(PatchShaderType.FRAGMENT), pass, false));
            return stages;
        }

        // DH's projection stays the frame uniform: the passes draw DH's own view.
        @Override
        public Map<PatchShaderType, String> uniforms(Map<PatchShaderType, String> patched) {
            return host.hoist(patched);
        }

        @Override
        protected Set<String> storage() {
            return Set.of();
        }

        @Override
        public void register(DrawUniforms uniforms) {
        }

        @Override
        public void register(ProgramSamplers resources) {
            graph.register(resources);
        }
    }
}
