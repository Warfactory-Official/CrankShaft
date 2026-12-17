package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.far.FarStaticDraw;
import dev.engine_room.flywheel.backend.engine.far.FarStaticMeshes;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.DhStaticVisuals;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import dev.engine_room.flywheel.iris.IndirectCommands;
import dev.engine_room.flywheel.iris.mixin.IrisDhProgramAccessor;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector2i;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The pack's opaque DH program shading captured static meshes in DH's selected sections: the LoD pass into DH's
 * terrain targets and depth, and within vanilla's radius a main pass into the gbuffers with main depth, tested against
 * DH's opaque terrain depth. Built and released with Iris's DH programs. Render thread.
 */
public final class FarStaticDhProgram {
    private static final String NAME = "flywheel_far_static_dh";
    private static final VertexFormat FORMAT = GuestPipelines.STATIC_VERTICES;

    private final IrisDhProgram variant;
    private final IrisRenderingPipeline parent;
    private final Variant state;
    private final Vector2i viewport = new Vector2i();
    private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
    private @Nullable GraphicsShader shader;
    private GraphicsPipeline lodCulled;
    private GraphicsPipeline lodUnculled;
    private GraphicsPipeline mainCulled;
    private GraphicsPipeline mainUnculled;
    private RenderFramebuffer lodFramebuffer;
    private RenderFramebuffer mainFramebuffer;
    private @Nullable GpuTexture terrainDepth;
    private @Nullable GpuTextureView terrainDepthView;

    private FarStaticDhProgram(IrisDhProgram variant, IrisRenderingPipeline parent, Variant state) {
        this.variant = variant;
        this.parent = parent;
        this.state = state;
        state.owner = this;
    }

    /**
     * The static variant of Iris's opaque DH program, beside its retained-surface variant; {@code null} without draw
     * parameters, or with material maps the device cannot take from retained materials: static containers then stay
     * retained surfaces.
     */
    static @Nullable FarStaticDhProgram create(DHCompatInternal compat, IrisRenderingPipeline parent,
                                               ProgramSource source) {
        if (!RenderSystem.getDevice().getDeviceInfo().features().shaderDrawParameters()) return null;
        var state = new Variant();
        var variant = state.build(compat, parent, source);
        if (state.unredirected || state.materialMaps && !FarMaterialTextures.available()) {
            FlwBackend.LOGGER.warn("Static far containers draw as retained surfaces under this pack: {} samples "
                    + "material maps the device cannot take from retained materials", source.getName());
            variant.close();
            return null;
        }
        return new FarStaticDhProgram(variant, parent, state);
    }

    /**
     * Builds the shader and its pipelines into DH's terrain targets and the gbuffers, with Iris's DH programs; false
     * where its material maps need flywheel's descriptor table and the pipeline's heap cannot take it.
     */
    boolean prepare(RenderFramebuffer lodFramebuffer, RenderFramebuffer mainFramebuffer) {
        if (tableMaps() && !GuestBindless.available(parent)) return false;
        this.lodFramebuffer = lodFramebuffer;
        this.mainFramebuffer = mainFramebuffer;
        var backend = Iris.getRenderBackend();
        var access = (IrisDhProgramAccessor) variant;
        var resources = (GuestProgramSamplers) access.flywheel$resources();
        var uniforms = access.flywheel$uniforms();
        var outputs = access.flywheel$outputs();
        uniforms.setUniformBuffers(() -> buffers);
        var patched = resources.patch(NAME, access.flywheel$sources(), uniforms, outputs);
        if (tableMaps()) {
            patched = GuestBindless.declareTable(patched);
            GuestBindless.prepareTable();
        }
        shader = backend.createGraphicsShader(NAME, patched, resources, uniforms);
        uniforms.resolveLayout(shader.getSource().layout());
        var attributes = WorldShaderTransformer.attributes(shader.getSource().sources().get(PatchShaderType.VERTEX),
                List.of(FORMAT));
        var blends = Collections.<BlendMode>nCopies(outputs.attachmentCount(), null);
        var lod = description(lodFramebuffer);
        var main = description(mainFramebuffer);
        lodCulled = pipeline(lod, blends, attributes, true);
        lodUnculled = pipeline(lod, blends, attributes, false);
        mainCulled = pipeline(main, blends, attributes, true);
        mainUnculled = pipeline(main, blends, attributes, false);
        var depth = lodFramebuffer.getDepthView();
        terrainDepth(depth.getWidth(0), depth.getHeight(0));
        return true;
    }

    private GraphicsPipeline pipeline(FramebufferDescription description, List<BlendMode> blends,
                                      List<PipelineState.Attribute> attributes, boolean cull) {
        var fixed = RenderPipeline.builder().withLocation(ResourceUtil.rl("iris/far_static_dh"))
                                  .withVertexShader(ResourceUtil.rl("iris/far_static_dh"))
                                  .withFragmentShader(ResourceUtil.rl("iris/far_static_dh"))
                                  .withVertexBinding(0, FORMAT).withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                  .withCull(cull).withColorTargetState(ColorTargetState.DEFAULT)
                                  .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                                  .build();
        return shader.createPipeline(new PipelineState(description, blends, attributes,
                FarStaticMeshes.VERTEX_STRIDE, fixed, false, null, List.of(FORMAT)));
    }

    // Vulkan reads material maps through flywheel's descriptor table.
    private boolean tableMaps() {
        return state.materialMaps && VkContext.isVulkanHost();
    }

    private static FramebufferDescription description(RenderFramebuffer framebuffer) {
        return new FramebufferDescription(framebuffer.getColorViews(),
                framebuffer.getDepthView().texture().getFormat());
    }

    private void terrainDepth(int width, int height) {
        if (terrainDepth != null && terrainDepth.getWidth(0) == width && terrainDepth.getHeight(0) == height) return;
        close(terrainDepthView, terrainDepth);
        var device = RenderSystem.getDevice();
        terrainDepth = device.createTexture("flywheel:far_static_terrain_depth",
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.D32_FLOAT, width, height, 1, 1);
        terrainDepthView = device.createTextureView(terrainDepth);
    }

    // DH's opaque terrain before static and retained surfaces join its depth, in DH's clip space.
    private void prepareMain(FarHost host, RenderContext context) {
        var source = FarDhProgram.lodDepth().texture();
        terrainDepth(source.getWidth(0), source.getHeight(0));
        RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(source, terrainDepth, 0, 0, 0, 0, 0,
                source.getWidth(0), source.getHeight(0));
        state.terrainProjection.set(host.viewToHostClip()).mul(context.modelView());
        state.terrainZeroToOne = host.zeroToOne();
        state.terrainReverseZ = host.reverseZ();
    }

    private void draw(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches, @Nullable RenderContext main) {
        if (state.materialMaps) {
            FarMaterialTextures.refresh(parent);
            FarMaterialTextures.buffers(buffers);
        }
        var mc = Minecraft.getInstance();
        Vec3 camera = main == null ? VisualizationManagerImpl.getOrThrow(mc.level).currentFrameContext().camera()
                                                             .position() : main.camera().position();
        state.camera(camera);
        state.radius = main == null ? 0 : LodCompat.vanillaRadius();
        state.terrainEnabled = main != null;
        state.projection(main == null ? NativeDepth.active() ? NativeDhProjection.uniform() : DHCompat.getProjection()
                : NativeDepth.active() ? main.projection() : MatrixUtils.undoRevZ(new Matrix4f(main.projection())));
        var framebuffer = main == null ? lodFramebuffer : mainFramebuffer;
        var depth = framebuffer.getDepthView();
        buffers.put("_FlwStaticInstances", List.of(meshes.instanceBuffer().slice()));
        var uniforms = ((IrisDhProgramAccessor) variant).flywheel$uniforms();
        CommonUniforms.writeDrawUniforms(uniforms);
        uniforms.set3f("modelOffset", 0, 0, 0);
        boolean ignore = ImmediateState.temporarilyIgnorePass;
        ImmediateState.temporarilyIgnorePass = true;
        try (var pass = Iris.getRenderBackend().createRenderPass(main == null ? "flywheel:iris/far_static_dh/lod"
                        : "flywheel:iris/far_static_dh/main", (main == null ? lodCulled : mainCulled).framebuffer(),
                framebuffer.getColorViews(), depth, viewport.set(depth.getWidth(0), depth.getHeight(0)))) {
            for (var batch : batches) {
                var material = batch.template().material();
                state.flags = FarStaticMeshes.flags(material);
                state.textureSlot = batch.template().textureSlot();
                state.albedo = mc.getTextureManager().getTexture(material.texture()).getTextureView();
                state.albedoSampler = MaterialSamplers.get(material);
                buffers.put("_FlwStaticMapping", List.of(batch.mappingBuffer().slice()));
                buffers.put("_FlwStaticClips", List.of(batch.clipBuffer().slice()));
                buffers.put(state.host.block(), List.of(state.host.write()));
                uniforms.evaluateLocalValues(0, 0);
                pass.setVertexBuffer(0, meshes.vertexBuffer().slice());
                pass.setIndexBuffer(meshes.indexBuffer(), IndexType.INT);
                boolean cull = material.backfaceCulling();
                pass.bindPipeline(main == null ? cull ? lodCulled : lodUnculled : cull ? mainCulled : mainUnculled);
                var commands = batch.commands();
                ((IndirectCommands) pass).flywheel$drawIndexedIndirect(commands.commandBuffer().slice(
                                commands.commandOffset(), (long) commands.maxDrawCount() * FarStaticDraw.COMMAND_BYTES),
                        commands.maxDrawCount(), FarStaticDraw.COMMAND_BYTES);
            }
        } finally {
            ImmediateState.temporarilyIgnorePass = ignore;
        }
    }

    void close() {
        variant.close();
        state.host.close();
        close(terrainDepthView, terrainDepth);
        if (shader == null) return;
        var backend = Iris.getRenderBackend();
        backend.retire(lodCulled::close);
        backend.retire(lodUnculled::close);
        backend.retire(mainCulled::close);
        backend.retire(mainUnculled::close);
        backend.retire(shader::close);
        shader = null;
    }

    private static void close(@Nullable GpuTextureView view, @Nullable GpuTexture texture) {
        if (view != null) view.close();
        if (texture != null) texture.close();
    }

    /**
     * Static containers under the current pipeline, once its DH programs are built.
     */
    public static final class Provider implements DhStaticVisuals.DrawProvider {
        @Override
        public boolean available() {
            return FarDhProgram.currentStatic() != null;
        }

        @Override
        public void prepareMain(FarHost host, RenderContext context) {
            FarDhProgram.currentStatic().prepareMain(host, context);
        }

        @Override
        public void draw(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches, DhApiRenderParam params) {
            FarDhProgram.currentStatic().draw(meshes, batches, null);
        }

        @Override
        public void drawMain(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches, RenderContext context) {
            FarDhProgram.currentStatic().draw(meshes, batches, context);
        }
    }

    // Per-draw inputs of the variant's samplers and draw uniforms, registered while its program builds.
    private static final class Variant extends DhProgramVariant {
        private boolean materialMaps;
        private boolean unredirected;
        private final Vector3i camera = new Vector3i();
        private final Vector3f cameraFraction = new Vector3f();
        private int flags;
        private int textureSlot;
        private float radius;
        private boolean terrainEnabled;
        private boolean terrainZeroToOne;
        private boolean terrainReverseZ;
        private final Matrix4f terrainProjection = new Matrix4f();
        private final Matrix4f projection = new Matrix4f();
        private final Matrix4f projectionInverse = new Matrix4f();
        private @Nullable GpuTextureView albedo;
        private @Nullable GpuSampler albedoSampler;
        private @Nullable FarStaticDhProgram owner;

        private Variant() {
            super("_FlwFarStaticDh");
            host.uniform3i("_flw_staticCamera", () -> camera)
                .uniform3f("_flw_staticCameraFraction", () -> cameraFraction)
                .uniform1ui("_flw_staticFlags", () -> flags)
                .uniform1ui("_flw_staticTextureSlot", () -> textureSlot)
                .uniform1f("_flw_staticMainRadius", () -> radius)
                .uniform1f("_flw_farMainRadius", () -> radius)
                .uniform1b("_flw_staticTerrainDepthEnabled", () -> terrainEnabled)
                .uniform1b("_flw_staticTerrainZeroToOne", () -> terrainZeroToOne)
                .uniform1b("_flw_staticTerrainReverseZ", () -> terrainReverseZ)
                .uniformMatrix("_flw_staticTerrainProjection", () -> terrainProjection)
                .uniformMatrix(FarDhShaders.DH_PROJECTION, () -> projection)
                .uniformMatrix(FarDhShaders.DH_PROJECTION_INVERSE, () -> projectionInverse);
        }

        private void camera(Vec3 position) {
            camera.set((int) Math.floor(position.x), (int) Math.floor(position.y), (int) Math.floor(position.z));
            cameraFraction.set((float) (position.x - camera.x), (float) (position.y - camera.y),
                    (float) (position.z - camera.z));
        }

        private void projection(Matrix4fc dhProjection) {
            projection.set(dhProjection);
            projection.invert(projectionInverse);
        }

        @Override
        public Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed) {
            var stages = FarStaticDhShaders.patch(transformed.get(PatchShaderType.VERTEX),
                    transformed.get(PatchShaderType.FRAGMENT));
            materialMaps = stages.materialMaps();
            unredirected = stages.unredirected();
            var result = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
            result.putAll(transformed);
            result.put(PatchShaderType.VERTEX, stages.vertex());
            result.put(PatchShaderType.FRAGMENT, stages.fragment());
            return result;
        }

        @Override
        public List<VertexFormat> formats(List<VertexFormat> dh) {
            return List.of(FORMAT);
        }

        @Override
        protected Set<String> storage() {
            return Set.of("_FlwStaticInstances", "_FlwStaticMapping", "_FlwStaticClips", FarMaterialTextures.BLOCK);
        }

        @Override
        public void register(DrawUniforms uniforms) {
        }

        @Override
        public void register(ProgramSamplers resources) {
            var samplers = RenderSystem.getSamplerCache();
            resources.addDrawTextureSampler(new TextureBinding("flywheel/far_static/albedo", () -> albedo,
                    () -> GlSampler.NEAREST, () -> albedoSampler), false, "_flw_staticAlbedo");
            resources.addDrawTextureSampler(new TextureBinding("flywheel/far_static/overlay",
                    () -> Minecraft.getInstance().gameRenderer.overlayTexture().getTextureView(),
                    () -> GlSampler.LINEAR, () -> samplers.getClampToEdge(FilterMode.LINEAR)), false,
                    "_flw_staticOverlayTexture");
            resources.addDrawTextureSampler(new TextureBinding("flywheel/far_static/terrain_depth",
                    () -> owner.terrainDepthView, () -> GlSampler.NEAREST,
                    () -> samplers.getClampToEdge(FilterMode.NEAREST)), false, "_flw_staticTerrainDepth");
        }
    }
}
