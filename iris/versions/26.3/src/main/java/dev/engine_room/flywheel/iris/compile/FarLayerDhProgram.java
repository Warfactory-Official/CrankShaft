package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.far.FarLayerCapture;
import dev.engine_room.flywheel.backend.engine.far.FarLayerPixels;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import dev.engine_room.flywheel.iris.mixin.IrisDhProgramAccessor;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.Iris;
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
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.joml.Vector2i;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The far store's layered records as {@link GuestOit.Slot#DH} producers: every wavelet pass reconstructs them from
 * {@link FarLayerCapture} windows, in DH's view beyond vanilla's radius and in the main view within it, and shades
 * them through a variant of the program Iris draws DH's transparent pass with. Records behind DH's or the main view's
 * opaque depth discard in the shader; the slot's depth is not tested. A deferred profile's {@link FarHostOit} form
 * draws them through its passes, and the shadow form draws the casting records into DH's shadow pass. Built and
 * prepared with Iris's DH programs, closed with them. Render thread.
 */
public final class FarLayerDhProgram {
    public static final GuestOit.Producer PRODUCER = new GuestOit.Producer() {
        @Override
        public boolean active() {
            return current() != null;
        }

        @Override
        public void draw(GuestOit oit, OitPass pass) {
            current().draw(oit, pass);
        }
    };
    private static final Set<String> STORAGE = Set.of("_FlwFarHits", "_FlwFarHitMapping", FarMaterialTextures.BLOCK);
    /**
     * The opaque snapshot samplers' resource keys, which Iris's sampler discovery takes before these programs build.
     */
    public static final String HOST_OPAQUE = "flywheel/far_layer/host_opaque";
    public static final String MAIN_OPAQUE = "flywheel/far_layer/main_opaque";
    private final IrisRenderingPipeline parent;
    private final Map<OitPass, Pass> passes = new EnumMap<>(OitPass.class);
    private final List<Pass> host = new ArrayList<>(FarHostOit.PASSES);
    private final @Nullable FarHostOit graph;
    private final @Nullable Shadow shadow;
    private final FarLayerPixels pixels = FarLayerPixels.create();
    private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
    private final Matrix4f inverseProjection = new Matrix4f();
    private final Matrix4f viewToWorld = new Matrix4f();
    private final Matrix4f worldToView = new Matrix4f();
    private final Matrix4f hostClip = new Matrix4f();
    private final Matrix4f mainClip = new Matrix4f();
    private final Matrix4f projection = new Matrix4f();
    private final Matrix4f projectionInverse = new Matrix4f();
    private final Matrix4f raster = new Matrix4f();
    private final Vector2f hitSize = new Vector2f();
    private float mainRadius;
    private boolean main;
    private boolean hostZeroToOne;
    private @Nullable GpuTextureView hostOpaque;
    private @Nullable GpuTextureView mainOpaque;
    private boolean materialMaps;

    private FarLayerDhProgram(IrisRenderingPipeline parent, @Nullable FarHostOit graph, @Nullable Shadow shadow) {
        this.parent = parent;
        this.graph = graph;
        this.shadow = shadow;
    }

    /**
     * The producers for {@code source}, the program Iris draws DH's transparent pass with ({@code translucent}: its
     * transparent program); {@code null} where far visuals cannot draw, without draw parameters, or where the pack's
     * DH slot is absent.
     */
    public static @Nullable FarLayerDhProgram create(DHCompatInternal compat, IrisRenderingPipeline parent,
                                                     ProgramSource source, boolean translucent) {
        if (!FarVisuals.available() || !drawParameters()) return null;
        var oit = GuestOit.get(parent, GuestOit.Slot.DH);
        if (oit == null) return null;
        var layers = new FarLayerDhProgram(parent, null, null);
        for (var pass : OitPass.values()) {
            if (pass == OitPass.COEFFICIENTS && !oit.hasCoefficients()) continue;
            var variant = layers.new Variant(source, oit.spec(pass), -1);
            layers.passes.put(pass, new Pass(variant.build(compat, parent, source, translucent), variant.host,
                    variant.materialMaps));
            layers.materialMaps |= variant.materialMaps;
        }
        return layers;
    }

    /**
     * {@code graph}'s passes for {@code source}, as {@link #create}.
     */
    static FarLayerDhProgram host(FarHostOit graph, DHCompatInternal compat, IrisRenderingPipeline parent,
                                  ProgramSource source, boolean translucent) {
        var layers = new FarLayerDhProgram(parent, graph, null);
        for (int pass = 0; pass < FarHostOit.PASSES; pass++) {
            var variant = layers.new Variant(source, null, pass);
            layers.host.add(new Pass(variant.build(compat, parent, source, translucent), variant.host,
                    variant.materialMaps));
            layers.materialMaps |= variant.materialMaps;
        }
        return layers;
    }

    /**
     * The shadow form for {@code source}, Iris's DH shadow program; {@code null} where far visuals cannot draw or
     * without draw parameters.
     */
    public static @Nullable FarLayerDhProgram createShadow(DHCompatInternal compat, IrisRenderingPipeline parent,
                                                           ProgramSource source) {
        if (!FarVisuals.available() || !drawParameters() || FarLayerIrisBridge.hostless(parent)) return null;
        var shadow = new Shadow(source);
        var layers = new FarLayerDhProgram(parent, null, shadow);
        var variant = layers.new Variant(source, null, -1);
        shadow.program = variant.buildShadow(compat, parent, source);
        shadow.host = variant.host;
        shadow.tableMaps = tableMaps(variant.materialMaps);
        layers.materialMaps = variant.materialMaps;
        return layers;
    }

    static boolean drawParameters() {
        return RenderSystem.getDevice().getDeviceInfo().features().shaderDrawParameters();
    }

    // Vulkan reads material maps through flywheel's descriptor table.
    private static boolean tableMaps(boolean materialMaps) {
        return materialMaps && VkContext.isVulkanHost();
    }

    /**
     * The current pipeline's shadow form, once prepared; {@code null} without DH shadows.
     */
    public static @Nullable FarLayerDhProgram currentShadow() {
        var compat = DHCompatInternal.current();
        return compat == null ? null : compat.flywheel$shadowLayers();
    }

    /**
     * The current pipeline's producers, once prepared.
     */
    public static @Nullable FarLayerDhProgram current() {
        var compat = DHCompatInternal.current();
        return compat == null ? null : compat.flywheel$layers();
    }

    public boolean ready() {
        return pixels.ready();
    }

    public void prepare() {
        if (shadow != null) {
            shadow.prepare(buffers);
            return;
        }
        if (graph != null) {
            for (int pass = 0; pass < host.size(); pass++)
                host.get(pass).prepare(graph.target(pass, "flywheel_far_layer_dh_host_" + pass), buffers);
            return;
        }
        // As the water producers, without depth test.
        var oit = GuestOit.get(parent, GuestOit.Slot.DH);
        passes.forEach((oitPass, pass) -> {
            var description = oit.description(oitPass);
            String name = "flywheel_far_layer_dh_" + oitPass.name().toLowerCase(Locale.ROOT);
            var outputs = FarDhOit.outputs(parent, description, name);
            pass.prepare(new FarDhOit.Target(name, description, outputs,
                    FarDhOit.blends(outputs, description, oitPass), PipelineOps.colorTarget(
                    Optional.of(FarDhOit.blend(oitPass)), GpuFormat.RGBA32_FLOAT, ColorTargetState.WRITE_ALL),
                    new DepthStencilState(CompareOp.ALWAYS_PASS, false)), buffers);
        });
    }

    /**
     * The shadow form's casting records in the shadow pass's light view ({@code modelView}, {@code projection}).
     */
    void drawShadow(Matrix4fc modelView, Matrix4fc projection) {
        if (materialMaps) FarMaterialTextures.refresh(parent);
        var depth = shadow.program.getFramebuffer().getDepthView();
        int width = depth.getWidth(0), height = depth.getHeight(0);
        main = false;
        mainRadius = 0;
        // Bound for the shader's declarations; the shadow form skips the opaque test.
        hostOpaque = DHCompatInternal.current().getDepthTexture(true);
        mainOpaque = ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets().getDepthTextureView(1);
        projection.invert(inverseProjection);
        worldToView.set(modelView);
        modelView.invert(viewToWorld);
        hitSize.set(width, height);
        this.projection.set(projection);
        projection.invert(projectionInverse);
        // Iris's generic shadow pass is forward; a native-depth pack's is reversed like the main pass.
        boolean reversed = NativeDepth.active();
        boolean hardware = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        var bridge = FarLayerIrisBridge.INSTANCE;
        bridge.draw(bridge.view(projection, modelView, width, height, reversed && hardware, reversed),
                window -> shadeShadow(window, width, height));
    }

    private void shadeShadow(FarLayerCapture.Window window, int width, int height) {
        pixels.prepare(window.hits(), window.maximumHits());
        int materials = pixels.materials();
        if (materials == 0) return;
        buffers.put("_FlwFarHits", List.of(window.hits().slice()));
        buffers.put("_FlwFarHitMapping", List.of(pixels.mapping().slice()));
        if (materialMaps) FarMaterialTextures.buffers(buffers);
        var uniforms = ((IrisDhProgramAccessor) shadow.program).flywheel$uniforms();
        CommonUniforms.writeDrawUniforms(uniforms);
        uniforms.set3f("modelOffset", 0, 0, 0);
        uniforms.evaluateLocalValues(0, 0);
        buffers.put(shadow.host.block(), List.of(shadow.host.write()));
        var framebuffer = shadow.program.getFramebuffer();
        boolean ignore = ImmediateState.temporarilyIgnorePass;
        ImmediateState.temporarilyIgnorePass = true;
        try (var renderPass = Iris.getRenderBackend().createRenderPass("flywheel:iris/far_layer_dh_shadow",
                shadow.pipeline.framebuffer(), framebuffer.getColorViews(), framebuffer.getDepthView(),
                new Vector2i(width, height))) {
            renderPass.bindPipeline(shadow.pipeline);
            renderPass.drawIndirect(pixels.commands().slice(0, (long) materials * FarLayerPixels.COMMAND_BYTES),
                    materials);
        } finally {
            ImmediateState.temporarilyIgnorePass = ignore;
        }
    }

    private void draw(GuestOit oit, OitPass oitPass) {
        draw(passes.get(oitPass), oit.colors(oitPass), oit.depth(), oitPass == OitPass.DEPTH_RANGE);
    }

    /**
     * The records through {@link FarHostOit} pass {@code pass} into {@code colors} and {@code depth}.
     */
    void drawHost(int pass, List<GpuTextureView> colors, GpuTextureView depth) {
        draw(host.get(pass), colors, depth, pass == 0);
    }

    // {@code first}: the frame's first pass.
    private void draw(Pass pass, List<GpuTextureView> colors, GpuTextureView depth, boolean first) {
        var bridge = FarLayerIrisBridge.INSTANCE;
        var frame = bridge.frame();
        var host = bridge.host();
        if (materialMaps && first) FarMaterialTextures.refresh(parent);
        hostClip.set(host.viewToHostClip()).mul(frame.modelView());
        mainClip.set(frame.projection()).mul(frame.modelView());
        hostZeroToOne = host.zeroToOne();
        hostOpaque = DHCompatInternal.current().getDepthTexture(true);
        mainOpaque = ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets().getDepthTextureView(1);
        view(pass, colors, depth, host.viewToHostClip(), frame.modelView(),
                NativeDepth.active() ? NativeDhProjection.uniform() : DHCompat.getProjection(), false,
                host.zeroToOne(), host.reverseZ());
        view(pass, colors, depth, frame.projection(), frame.modelView(), NativeDepth.active() ? frame.projection()
                : MatrixUtils.undoRevZ(new Matrix4f(frame.projection())), true, true, true);
    }

    // {@code dhProjection}: the pack's DH projection for this view; {@code main}: the view within vanilla's radius.
    private void view(Pass pass, List<GpuTextureView> colors, GpuTextureView depth, Matrix4fc viewProjection,
                      Matrix4fc modelView, Matrix4fc dhProjection, boolean main, boolean zeroToOne, boolean reverseZ) {
        int width = depth.getWidth(0), height = depth.getHeight(0);
        this.main = main;
        mainRadius = main ? LodCompat.vanillaRadius() : 0;
        var raster = graph == null ? viewProjection : graph.raster(viewProjection, this.raster);
        raster.invert(inverseProjection);
        worldToView.set(modelView);
        modelView.invert(viewToWorld);
        hitSize.set(width, height);
        projection.set(dhProjection);
        dhProjection.invert(projectionInverse);
        var bridge = FarLayerIrisBridge.INSTANCE;
        bridge.draw(bridge.view(raster, modelView, width, height, zeroToOne, reverseZ),
                window -> shade(pass, colors, depth, window));
    }

    private void shade(Pass pass, List<GpuTextureView> colors, GpuTextureView depth, FarLayerCapture.Window window) {
        pixels.prepare(window.hits(), window.maximumHits());
        int materials = pixels.materials();
        if (materials == 0) return;
        buffers.put("_FlwFarHits", List.of(window.hits().slice()));
        buffers.put("_FlwFarHitMapping", List.of(pixels.mapping().slice()));
        if (materialMaps) FarMaterialTextures.buffers(buffers);
        var uniforms = ((IrisDhProgramAccessor) pass.program).flywheel$uniforms();
        CommonUniforms.writeDrawUniforms(uniforms);
        uniforms.set3f("modelOffset", 0, 0, 0);
        uniforms.evaluateLocalValues(0, 0);
        buffers.put(pass.host.block(), List.of(pass.host.write()));
        boolean ignore = ImmediateState.temporarilyIgnorePass;
        ImmediateState.temporarilyIgnorePass = true;
        try (var renderPass = Iris.getRenderBackend().createRenderPass("flywheel:iris/far_layer_dh",
                pass.pipeline.framebuffer(), colors, depth, new Vector2i(depth.getWidth(0), depth.getHeight(0)))) {
            renderPass.bindPipeline(pass.pipeline);
            renderPass.drawIndirect(pixels.commands().slice(0, (long) materials * FarLayerPixels.COMMAND_BYTES),
                    materials);
        } finally {
            ImmediateState.temporarilyIgnorePass = ignore;
        }
    }

    public void close() {
        passes.values().forEach(Pass::close);
        passes.clear();
        host.forEach(Pass::close);
        host.clear();
        if (shadow != null) shadow.close();
        pixels.close();
    }

    /**
     * The producers' owner: Iris's DH state.
     */
    public interface Owner {
        @Nullable FarLayerDhProgram flywheel$layers();

        @Nullable FarLayerDhProgram flywheel$shadowLayers();
    }

    // The shadow form's program and pipeline into DH's shadow targets.
    private static final class Shadow {
        private final ProgramSource source;
        private IrisDhProgram program;
        private HostUniforms host;
        private boolean tableMaps;
        private @Nullable GraphicsShader shader;
        private GraphicsPipeline pipeline;

        private Shadow(ProgramSource source) {
            this.source = source;
        }

        // As Iris's DH shadow program prepares, without vertex inputs.
        private void prepare(Map<String, List<GpuBufferSlice>> buffers) {
            if (shader != null) return;
            var access = (IrisDhProgramAccessor) program;
            var resources = (GuestProgramSamplers) access.flywheel$resources();
            var uniforms = access.flywheel$uniforms();
            var outputs = access.flywheel$outputs();
            String name = "flywheel_far_layer_dh_shadow";
            uniforms.setUniformBuffers(() -> buffers);
            var patched = resources.patch(name, access.flywheel$sources(), uniforms, outputs);
            if (tableMaps) {
                patched = GuestBindless.declareTable(patched);
                GuestBindless.prepareTable();
            }
            shader = Iris.getRenderBackend().createGraphicsShader(name, patched, resources, uniforms);
            uniforms.resolveLayout(shader.getSource().layout());
            var framebuffer = program.getFramebuffer();
            var fixed = RenderPipeline.builder().withLocation(ResourceUtil.rl("iris/far_layer_dh_shadow"))
                                      .withVertexShader(ResourceUtil.rl("iris/far_layer_dh_shadow"))
                                      .withFragmentShader(ResourceUtil.rl("iris/far_layer_dh_shadow"))
                                      .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
                                      .withColorTargetState(ColorTargetState.DEFAULT)
                                      .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true))
                                      .build();
            pipeline = shader.createPipeline(new PipelineState(new FramebufferDescription(framebuffer.getColorViews(),
                    framebuffer.getDepthView().texture().getFormat()), outputs.blends(source.getDirectives(), null),
                    List.of(), 0, fixed, true, null, List.of()));
        }

        private void close() {
            program.close();
            host.close();
            if (shader == null) return;
            var backend = Iris.getRenderBackend();
            backend.retire(pipeline::close);
            backend.retire(shader::close);
            shader = null;
        }
    }

    private static final class Pass {
        private final IrisDhProgram program;
        private final HostUniforms host;
        private final boolean tableMaps;
        private @Nullable GraphicsShader shader;
        private GraphicsPipeline pipeline;

        private Pass(IrisDhProgram program, HostUniforms host, boolean materialMaps) {
            this.program = program;
            this.host = host;
            tableMaps = tableMaps(materialMaps);
        }

        // As the water producers, without vertex inputs.
        private void prepare(FarDhOit.Target target, Map<String, List<GpuBufferSlice>> buffers) {
            if (shader != null) return;
            var access = (IrisDhProgramAccessor) program;
            var resources = (GuestProgramSamplers) access.flywheel$resources();
            var uniforms = access.flywheel$uniforms();
            String name = target.name();
            uniforms.setUniformBuffers(() -> buffers);
            var patched = resources.patch(name, access.flywheel$sources(), uniforms, target.outputs());
            if (tableMaps) {
                patched = GuestBindless.declareTable(patched);
                GuestBindless.prepareTable();
            }
            shader = Iris.getRenderBackend().createGraphicsShader(name, patched, resources, uniforms);
            uniforms.resolveLayout(shader.getSource().layout());
            var fixed = RenderPipeline.builder().withLocation(ResourceUtil.rl("iris/far_layer_dh"))
                                      .withVertexShader(ResourceUtil.rl("iris/far_layer_dh"))
                                      .withFragmentShader(ResourceUtil.rl("iris/far_layer_dh"))
                                      .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
                                      .withColorTargetState(target.color()).withDepthStencilState(target.depth())
                                      .build();
            pipeline = shader.createPipeline(new PipelineState(target.description(), target.blends(), List.of(), 0,
                    fixed, false, null, List.of()));
        }

        private void close() {
            program.close();
            host.close();
            if (shader == null) return;
            var backend = Iris.getRenderBackend();
            backend.retire(pipeline::close);
            backend.retire(shader::close);
            shader = null;
        }
    }

    /**
     * The pack's transparent DH stages, fed one reconstructed record per pixel quad: as one wavelet pass's producer
     * ({@code spec}) or as {@link #graph}'s pass {@code hostPass}; without either, its shadow stages as they are.
     */
    private final class Variant extends DhProgramVariant {
        private final ProgramSource source;
        private final GuestShaders.@Nullable OitSpec spec;
        private final int hostPass;
        private @Nullable ShaderResourceLayout layout;
        private boolean materialMaps;

        private Variant(ProgramSource source, GuestShaders.@Nullable OitSpec spec, int hostPass) {
            super("_FlwFarLayerDh");
            this.source = source;
            this.spec = spec;
            this.hostPass = hostPass;
            host.uniformMatrix("_flw_farLayerInverseProjection", () -> inverseProjection)
                .uniformMatrix("_flw_farLayerViewToWorld", () -> viewToWorld)
                .uniformMatrix("_flw_farLayerWorldToView", () -> worldToView)
                .uniform2f("_flw_farHitSize", () -> hitSize)
                .uniform1f("_flw_farMainRadius", () -> mainRadius)
                .uniform1f("_flw_farLayerRadius", LodCompat::vanillaRadius)
                .uniform1b("_flw_farLayerMain", () -> main)
                .uniform1b("_flw_farLayerShadow", this::shadow)
                .uniform1b("_flw_farLayerOpaqueTest", () -> !shadow())
                .uniformMatrix("_flw_farLayerHostClip", () -> hostClip)
                .uniformMatrix("_flw_farLayerMainClip", () -> mainClip)
                .uniform1b("_flw_farLayerHostZeroToOne", () -> hostZeroToOne)
                .uniform1f("_flw_farLayerRasterScale", () -> graph == null ? 1 : graph.rasterScale())
                .uniformMatrix(FarDhShaders.DH_PROJECTION, () -> projection)
                .uniformMatrix(FarDhShaders.DH_PROJECTION_INVERSE, () -> projectionInverse);
            if (graph != null) graph.register(host);
        }

        private boolean shadow() {
            return spec == null && graph == null;
        }

        @Override
        public Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed) {
            var patched = FarLayerDhShaders.patch(transformed.get(PatchShaderType.VERTEX),
                    transformed.get(PatchShaderType.FRAGMENT));
            materialMaps = patched.materialMaps();
            var stages = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            stages.putAll(transformed);
            if (spec == null) {
                stages.put(PatchShaderType.VERTEX, patched.vertex());
                stages.put(PatchShaderType.FRAGMENT, graph == null ? patched.fragment()
                        : graph.fragment(patched.fragment(), hostPass, true));
            } else {
                stages.put(PatchShaderType.VERTEX, FarDhOit.viewDepth(patched.vertex()));
                stages.put(PatchShaderType.FRAGMENT, FarDhOit.producerFragment(source, spec, patched.fragment()));
            }
            return stages;
        }

        @Override
        public ProgramSamplers resources(PackSamplers pack, ShaderResourceLayout layout) {
            this.layout = layout;
            return super.resources(pack, layout);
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
            if (spec != null) FarDhOit.registerSamplers(resources, layout, parent, spec.pass());
            if (graph != null) graph.register(resources);
            resources.addDrawTextureSampler(new TextureBinding(HOST_OPAQUE, () -> hostOpaque, () -> GlSampler.NEAREST),
                    false, "_flw_farLayerHostOpaque");
            resources.addDrawTextureSampler(new TextureBinding(MAIN_OPAQUE, () -> mainOpaque, () -> GlSampler.NEAREST),
                    false, "_flw_farLayerMainOpaque");
        }
    }
}
