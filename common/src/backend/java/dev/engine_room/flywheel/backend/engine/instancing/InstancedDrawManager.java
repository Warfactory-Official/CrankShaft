package dev.engine_room.flywheel.backend.engine.instancing;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.engine_room.flywheel.compat.backend.GameTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import com.mojang.renderpearl.backend.opengl.Uniform;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.backend.BackendDebugFlags;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.InstancingPrograms;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.component.InstanceAssemblerComponent;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.engine.embed.EmbeddedEnvironment;
import dev.engine_room.flywheel.backend.engine.embed.Environment;
import dev.engine_room.flywheel.backend.engine.embed.EnvironmentStorage;
import dev.engine_room.flywheel.backend.engine.indirect.GlInsertOitChain;
import dev.engine_room.flywheel.backend.engine.indirect.OitPipelines;
import dev.engine_room.flywheel.backend.engine.indirect.WaveletOitChain;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.material.StandardMaterialShaders;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryUtil;

import java.util.*;

public class InstancedDrawManager extends DrawManager<InstancedInstancer<?>> {
    private static final Comparator<InstancedDraw> DRAW_COMPARATOR = Comparator.comparingInt(InstancedDraw::bias)
                                                                               .thenComparingInt(
                                                                                       InstancedDraw::indexOfMeshInModel)
                                                                               .thenComparing(InstancedDraw::material,
                                                                                       MaterialRenderState.COMPARATOR);
    private final List<InstancedDraw> allDraws = new ArrayList<>();
    // A crumbling frame's pipelines, selected outside its pass.
    private final Map<InstancedDraw, @Nullable RenderPipeline> crumblingPipelines = new IdentityHashMap<>();
    protected final List<InstancedDraw> draws = new ArrayList<>();
    protected final List<InstancedDraw> oitDraws = new ArrayList<>();
    protected final List<InstancedDraw> oitAdditiveDraws = new ArrayList<>();
    private final InstancingPrograms programs;
    /**
     * A map of vertex types to their mesh pools.
     */
    private final MeshPool meshPool;
    private final InstancedLight light;
    private final RenderPassUniforms renderPassUniforms = new RenderPassUniforms();
    private final @Nullable InstancingDrawSelector drawSelector = GlCompat.USE_INSTANCING_SELECTOR
            ? new InstancingDrawSelector() : null;
    private final WaveletOitChain oitChain = new WaveletOitChain();
    private final GlInsertOitChain insertChain = new GlInsertOitChain();
    private final Runnable releaseOit = () -> {
        oitChain.release();
        insertChain.release();
    };
    protected final Matrix4f renderModelView = new Matrix4f();
    private boolean needSort = false;
    private boolean hasLineDraws;
    // InstancedInstancer#MOVED_TEXELS_NAME while an instancer has no moved instances: reads past its end see none.
    private @Nullable GpuBuffer noMoves;
    private int noMovesTexture;

    public InstancedDrawManager(InstancingPrograms programs) {
        programs.acquire();
        this.programs = programs;

        meshPool = new MeshPool();
        light = new InstancedLight();
        OitConfig.registerStorage(releaseOit);
    }

    private static boolean lineMaterial(Material material) {
        return material.shaders().vertexSource().equals(StandardMaterialShaders.LINE.vertexSource());
    }

    private static void bindUbo(Map<String, Uniform> uniforms, String name, GpuBufferSlice slice) {
        GL30C.glBindBufferRange(GL31C.GL_UNIFORM_BUFFER, ((Uniform.Ubo) uniforms.get(name)).blockBinding(),
                ((GlBuffer) slice.buffer()).handle(), slice.offset(), slice.length());
    }

    @Override
    public void render(LightStorage lightStorage, EnvironmentStorage environmentStorage, Matrix4fc modelViewMatrix,
                       Vec3i renderOrigin, boolean constantAmbientLight) {
        prepare(lightStorage, environmentStorage, modelViewMatrix, renderOrigin, constantAmbientLight);
        submitOpaque();
    }

    /**
     * Frame uploads before any render pass.
     */
    protected void prepare(LightStorage lightStorage, EnvironmentStorage environmentStorage,
                           Matrix4fc modelViewMatrix, Vec3i renderOrigin, boolean constantAmbientLight) {
        super.render(lightStorage, environmentStorage, modelViewMatrix, renderOrigin, constantAmbientLight);

        renderModelView.set(modelViewMatrix);
        renderPassUniforms.beginFrame(renderOrigin, constantAmbientLight);
        if (drawSelector != null) {
            drawSelector.beginFrame();
        }

        boolean history = keepsHistory();
        instancers.values()
                  .removeIf(instancer -> {
                      if (instancer.instanceCount() == 0) {
                          instancer.delete();
                          return true;
                      } else {
                          instancer.resetTexelsReady(history);
                          instancer.updateBuffer();
                          return false;
                      }
                  });

        // Remove the draw calls for any instancers we deleted.
        needSort |= allDraws.removeIf(InstancedDraw::deleted);

        if (needSort) {
            allDraws.sort(DRAW_COMPARATOR);

            draws.clear();
            oitDraws.clear();
            oitAdditiveDraws.clear();
            hasLineDraws = false;

            for (var draw : allDraws) {
                if (lineMaterial(draw.material())) hasLineDraws = true;
                if (drawnInAdditivePass(draw)) {
                    oitAdditiveDraws.add(draw);
                } else if (drawnInTranslucentPass(draw)) {
                    oitDraws.add(draw);
                } else {
                    draws.add(draw);
                }
            }

            needSort = false;
        }

        if (hasLineDraws) renderPassUniforms.lineFrameSlice();

        meshPool.flush();

        light.flush(lightStorage);
    }

    protected void submitOpaque() {
        if (draws.isEmpty()) {
            return;
        }

        GlCompat.pushDebugGroup("flywheel:gl/opaque");
        submitPass("flywheel:instanced/opaque", draws, renderModelView, this::pipelineFor);
        GlCompat.popDebugGroup();
    }

    protected boolean drawnInTranslucentPass(InstancedDraw draw) {
        return OitTransparency.orderIndependent(draw.material());
    }

    protected boolean drawnInAdditivePass(InstancedDraw draw) {
        return OitTransparency.additive(draw.material());
    }

    protected @Nullable RenderPipeline pipelineFor(Material material, InstanceType<?> type, boolean embedded) {
        return InstancingPipeline.pipelineFor(material, type, embedded, false);
    }

    /**
     * Whether instancers keep the previous frame's instances ({@link InstancedInstancer#historyTexels}); sampled
     * once per frame in {@link #prepare}.
     */
    protected boolean keepsHistory() {
        return false;
    }

    /**
     * Whether {@code pipeline} declares {@link InstanceAssemblerComponent#HISTORY_BUFFER_NAME} (and embedded draws
     * read {@code _FlwEmbed}'s previous pose).
     */
    protected boolean historyPipeline(RenderPipeline _) {
        return false;
    }

    /**
     * Outside any render pass.
     */
    protected @Nullable RenderPipeline crumblingPipelineFor(Material crumblingMaterial, InstanceType<?> type) {
        return CrumblingPipelines.pipeline(crumblingMaterial, type, false);
    }

    @Override
    public boolean hasTranslucentInstances() {
        return !oitDraws.isEmpty() || !oitAdditiveDraws.isEmpty();
    }

    @Override
    public boolean renderOit(LightStorage lightStorage, EnvironmentStorage environmentStorage,
                             @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                             #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                             @Nullable SodiumTerrainOitReplay terrain) {
        return renderOitFrame(lightStorage, environmentStorage, chunks, ber, #if MC < 26.3 fabulous, #endif terrain,
                null);
    }

    @Override
    public boolean renderNativeOit(LightStorage lightStorage, EnvironmentStorage environmentStorage,
                                   NativeOitReplay replay) {
        return renderOitFrame(lightStorage, environmentStorage, null, null, #if MC < 26.3 null, #endif null, replay);
    }

    private boolean renderOitFrame(LightStorage _, EnvironmentStorage _,
                                   @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                                   #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                                   @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay) {
        if (BackendDebugFlags.SKIP_OIT) {
            return false;
        }
        Runnable prePass = () -> {
            for (var drawCall : oitDraws) {
                drawCall.instancer()
                        .prepareInstanceTexels();
            }
            for (var drawCall : oitAdditiveDraws) {
                drawCall.instancer()
                        .prepareInstanceTexels();
            }
        };
        boolean hasOit = hasTranslucentInstances();
        OitInsertMode insertMode = OitConfig.resolveInsertMode();
        if (insertMode != null && (terrain == null || terrain.supportsInsert())
                && (nativeReplay == null || nativeReplay.supportsInsert())) {
            try {
                return insertChain.render(renderPassUniforms, renderModelView,
                        meshPool.vertexBuffer(), meshPool.indexBuffer(), hasOit,
                        !oitAdditiveDraws.isEmpty(), prePass, chunks, ber, #if MC < 26.3 fabulous, #endif terrain,
                        insertMode, nativeReplay, this::submitOitInsertInstances, null);
            } catch (ProgramAvailability.Failure failure) {
                throw failure;
            } catch (BackendUnavailableException failure) {
                throw new ProgramAvailability.Failure(ProgramAvailability.insert(insertMode), failure);
            }
        }
        return oitChain.render(renderPassUniforms, renderModelView,
                meshPool.vertexBuffer(), meshPool.indexBuffer(), hasOit,
                !oitAdditiveDraws.isEmpty(), prePass, chunks, ber, #if MC < 26.3 fabulous, #endif terrain,
                nativeReplay, this::submitOitInstances #if MC < 26.4 , null #endif);
    }

    protected void submitPass(String label, List<InstancedDraw> list, Matrix4fc modelView,
                              PipelineSelector pipelineFor) {
        GpuBuffer vertexBuffer = meshPool.vertexBuffer();
        GpuBuffer indexBuffer = meshPool.indexBuffer();
        if (vertexBuffer == null || indexBuffer == null) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return;
        }

        CommandEncoder encoder = RenderSystem.getDevice()
                                             .createCommandEncoder();
        var dynamicTransforms = renderPassUniforms.dynamicTransforms(modelView);

        for (var drawCall : list) {
            drawCall.instancer()
                    .prepareInstanceTexels();
        }

        TextureManager textureManager = mc.getTextureManager();
        GpuSampler lightOverlaySampler = RenderSystem.getSamplerCache()
                                                     .getClampToEdge(FilterMode.LINEAR);
        GpuTextureView overlayView = mc.gameRenderer.overlayTexture()
                                                    .getTextureView();
        GpuTextureView lightmapView = mc.gameRenderer.lightmap();

        try (RenderPass pass = encoder.createRenderPass(() -> label,
                colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", dynamicTransforms);
            pass.setVertexBuffer(0, vertexBuffer.slice());
            meshPool.bindExtras(pass);
            pass.setIndexBuffer(indexBuffer, IndexType.INT);
            pass.setUniform("Sampler1", overlayView, lightOverlaySampler);
            pass.setUniform("Sampler2", lightmapView, lightOverlaySampler);
            bindLight(pass);

            drawRuns(pass, list, pipelineFor, textureManager);
        }
    }

    private void drawRuns(RenderPass pass, List<InstancedDraw> list, PipelineSelector pipelineFor,
                          @Nullable TextureManager textureManager) {
        if (drawSelector != null) {
            drawRunsPortable(pass, list, pipelineFor, textureManager, drawSelector);
            return;
        }
        RenderPipeline lastPipeline = null;
        Identifier lastTexture = null;
        GpuSampler lastSampler = null;
        Map<String, Uniform> uniforms = Map.of();
        boolean history = false;
        int historyUnit = -1;
        int movedUnit = -1;
        for (var drawCall : list) {
            var mesh = drawCall.mesh();
            if (mesh.isInvalid()) {
                continue;
            }
            InstancedInstancer<?> instancer = drawCall.instancer();
            int live = instancer.instanceCount();
            GpuBuffer texels = instancer.instanceTexels();
            if (live == 0 || texels == null) {
                continue;
            }

            Material material = drawCall.material();
            var environment = drawCall.groupKey.environment();
            boolean embedded = environment instanceof EmbeddedEnvironment;
            RenderPipeline pipeline = pipelineFor.pipeline(material, drawCall.groupKey.instanceType(), embedded);
            if (pipeline == null) {
                ShaderWarmup.skipped(material, drawCall.groupKey.instanceType());
                continue;
            }
            GpuBufferSlice materialSlice = renderPassUniforms.material(MaterialEncoder.packProperties(material),
                    drawCall.tags());
            if (pipeline != lastPipeline) {
                history = historyPipeline(pipeline);
            }
            GpuBufferSlice embedSlice = null;
            if (embedded) {
                EmbeddedEnvironment env = (EmbeddedEnvironment) environment;
                embedSlice = history ? renderPassUniforms.embed(env.pose(), env.normal(), env.posePrevious())
                        : renderPassUniforms.embed(env.pose(), env.normal());
            }

            boolean prime = false;
            if (pipeline != lastPipeline) {
                pass.setRenderPipeline(pipeline);
                lastPipeline = pipeline;
                prime = true;
            }
            if (textureManager != null) {
                GpuSampler sampler = MaterialSamplers.get(material);
                if (!material.texture().equals(lastTexture) || sampler != lastSampler) {
                    lastTexture = material.texture();
                    lastSampler = sampler;
                    pass.setUniform("Sampler0", textureManager.getTexture(lastTexture).getTextureView(), sampler);
                    prime = true;
                }
            }
            if (prime) {
                pass.setUniform("_flw_instances", texels.slice());
                if (history) {
                    pass.setUniform(InstanceAssemblerComponent.HISTORY_BUFFER_NAME,
                            instancer.historyTexels().slice());
                    GpuBuffer moved = instancer.movedTexels();
                    pass.setUniform(InstancedInstancer.MOVED_TEXELS_NAME, (moved == null ? noMoves() : moved).slice());
                }
                pass.setUniform("_FlwInstanceDraw", materialSlice);
                if (lineMaterial(material))
                    pass.setUniform("_FlwLineFrameUniforms", renderPassUniforms.lineFrameSlice());
                if (embedSlice != null) {
                    pass.setUniform("_FlwEmbed", embedSlice);
                }
                pass.drawIndexed(0, 0, 0, 0, 0);
                uniforms = RenderPipelineCompiler.uniforms(pipeline);
                historyUnit = history ? ((Uniform.Utb) uniforms.get(InstanceAssemblerComponent.HISTORY_BUFFER_NAME))
                                        .samplerIndex() : -1;
                movedUnit = history ? ((Uniform.Utb) uniforms.get(InstancedInstancer.MOVED_TEXELS_NAME))
                                      .samplerIndex() : -1;
            }

            if (historyUnit >= 0) {
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + historyUnit);
                GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, instancer.historyTexture());
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + movedUnit);
                GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER,
                        instancer.movedTexels() == null ? noMovesTexture() : instancer.movedTexture());
            }
            GlStateOps._activeTexture(
                    GL13C.GL_TEXTURE0 + ((Uniform.Utb) uniforms.get("_flw_instances")).samplerIndex());
            GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, instancer.texelTexture());
            bindUbo(uniforms, "_FlwInstanceDraw", materialSlice);
            if (embedSlice != null) {
                bindUbo(uniforms, "_FlwEmbed", embedSlice);
            }
            GL32C.glDrawElementsInstancedBaseVertex(GL11C.GL_TRIANGLES, mesh.indexCount(), GL11C.GL_UNSIGNED_INT,
                    (long) mesh.firstIndex() * Integer.BYTES, live, mesh.baseVertex());
        }
    }

    private GpuBuffer noMoves() {
        if (noMoves == null) {
            var bytes = MemoryUtil.memCalloc(4, Integer.BYTES);
            try {
                noMoves = RenderSystem.getDevice()
                                      .createBuffer(() -> "flywheel no moved instances",
                                              GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, bytes);
            } finally {
                MemoryUtil.memFree(bytes);
            }
            noMovesTexture = GlStateOps._genTexture();
            GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, noMovesTexture);
            GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32UI, ((GlBuffer) noMoves).handle());
        }
        return noMoves;
    }

    private int noMovesTexture() {
        noMoves();
        return noMovesTexture;
    }

    private void drawRunsPortable(RenderPass pass, List<InstancedDraw> list, PipelineSelector pipelineFor,
                                  @Nullable TextureManager textureManager, InstancingDrawSelector selector) {
        RenderPipeline lastPipeline = null;
        Identifier lastTexture = null;
        GpuSampler lastSampler = null;
        Map<String, Uniform> uniforms = Map.of();
        boolean history = false;
        int historyUnit = -1;
        int movedUnit = -1;
        for (var drawCall : list) {
            var mesh = drawCall.mesh();
            if (mesh.isInvalid()) {
                continue;
            }
            BatchedInstancedInstancer<?> instancer = (BatchedInstancedInstancer<?>) drawCall.instancer();
            if (instancer.instanceCount() == 0) {
                continue;
            }
            Material material = drawCall.material();
            var environment = drawCall.groupKey.environment();
            boolean embedded = environment instanceof EmbeddedEnvironment;
            RenderPipeline pipeline = pipelineFor.pipeline(material, drawCall.groupKey.instanceType(), embedded);
            if (pipeline == null) {
                ShaderWarmup.skipped(material, drawCall.groupKey.instanceType());
                continue;
            }
            GpuBufferSlice materialSlice = renderPassUniforms.material(MaterialEncoder.packProperties(material),
                    drawCall.tags());
            if (pipeline != lastPipeline) {
                history = historyPipeline(pipeline);
            }
            GpuBufferSlice embedSlice = null;
            if (embedded) {
                EmbeddedEnvironment env = (EmbeddedEnvironment) environment;
                embedSlice = history ? renderPassUniforms.embed(env.pose(), env.normal(), env.posePrevious())
                        : renderPassUniforms.embed(env.pose(), env.normal());
            }
            boolean prime = false;
            if (pipeline != lastPipeline) {
                pass.setRenderPipeline(pipeline);
                lastPipeline = pipeline;
                prime = true;
            }
            if (textureManager != null) {
                GpuSampler sampler = MaterialSamplers.get(material);
                if (!material.texture().equals(lastTexture) || sampler != lastSampler) {
                    lastTexture = material.texture();
                    lastSampler = sampler;
                    pass.setUniform("Sampler0", textureManager.getTexture(lastTexture).getTextureView(), sampler);
                    prime = true;
                }
            }
            for (int batch = 0, count = instancer.batchCount(); batch < count; batch++) {
                GpuBufferSlice selectorSlice = selector.slice(0, instancer.batchStart(batch), mesh.baseVertex());
                if (prime) {
                    pass.setUniform("_flw_instances", instancer.instanceTexels(batch).slice());
                    if (history) {
                        pass.setUniform(InstanceAssemblerComponent.HISTORY_BUFFER_NAME,
                                instancer.historyTexels(batch).slice());
                        GpuBuffer moved = instancer.movedTexels(batch);
                        pass.setUniform(InstancedInstancer.MOVED_TEXELS_NAME,
                                (moved == null ? noMoves() : moved).slice());
                    }
                    pass.setUniform("_FlwInstanceDraw", materialSlice);
                    pass.setUniform(InstancingDrawSelector.NAME, selectorSlice);
                    if (lineMaterial(material)) {
                        pass.setUniform("_FlwLineFrameUniforms", renderPassUniforms.lineFrameSlice());
                    }
                    if (embedSlice != null) {
                        pass.setUniform("_FlwEmbed", embedSlice);
                    }
                    pass.drawIndexed(0, 0, 0, 0, 0);
                    uniforms = RenderPipelineCompiler.uniforms(pipeline);
                    historyUnit = history ? ((Uniform.Utb) uniforms.get(InstanceAssemblerComponent.HISTORY_BUFFER_NAME))
                                            .samplerIndex() : -1;
                    movedUnit = history ? ((Uniform.Utb) uniforms.get(InstancedInstancer.MOVED_TEXELS_NAME))
                                          .samplerIndex() : -1;
                    prime = false;
                }
                if (historyUnit >= 0) {
                    GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + historyUnit);
                    GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, instancer.historyTexture(batch));
                    GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + movedUnit);
                    GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER,
                            instancer.movedTexels(batch) == null ? noMovesTexture() : instancer.movedTexture(batch));
                }
                GlStateOps._activeTexture(
                        GL13C.GL_TEXTURE0 + ((Uniform.Utb) uniforms.get("_flw_instances")).samplerIndex());
                GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, instancer.texelTexture(batch));
                bindUbo(uniforms, "_FlwInstanceDraw", materialSlice);
                bindUbo(uniforms, InstancingDrawSelector.NAME, selectorSlice);
                if (embedSlice != null) {
                    bindUbo(uniforms, "_FlwEmbed", embedSlice);
                }
                GL32C.glDrawElementsInstancedBaseVertex(GL11C.GL_TRIANGLES, mesh.indexCount(), GL11C.GL_UNSIGNED_INT,
                        (long) mesh.firstIndex() * Integer.BYTES, instancer.batchSize(batch), mesh.baseVertex());
            }
        }
    }

    private void submitOitInstances(RenderPass pass, OitMode mode, OitFrame f, boolean additive) {
        boolean needsColor = mode != OitMode.DEPTH_RANGE;
        if (needsColor) {
            bindLight(pass);
        } else {
            pass.setUniform("_FlwRenderOrigin", renderPassUniforms.renderOriginSlice());
        }

        drawRuns(pass, additive ? oitAdditiveDraws : oitDraws,
                (material, type, embedded) -> OitPipelines.producer(material, type, mode, embedded, false),
                f.textureManager());
    }

    private void submitOitInsertInstances(RenderPass pass, OitInsertMode mode, OitFrame f, boolean additive) {
        light.bindStorage();
        pass.setUniform("_FlwRenderOrigin", renderPassUniforms.renderOriginSlice());
        drawRuns(pass, additive ? oitAdditiveDraws : oitDraws,
                (material, type, embedded) -> OitPipelines.instancedMlab(material, type, mode, embedded, false),
                f.textureManager());
    }

    private void bindLight(RenderPass pass) {
        pass.setUniform("_flw_lightLut", light.lutBuffer()
                                              .slice());
        pass.setUniform("_flw_lightSections", light.sectionsBuffer()
                                                   .slice());
        pass.setUniform("_FlwRenderOrigin", renderPassUniforms.renderOriginSlice());
    }

    @Override
    public void delete() {
        instancers.values()
                  .forEach(InstancedInstancer::delete);

        allDraws.forEach(InstancedDraw::delete);
        allDraws.clear();
        draws.clear();
        oitDraws.clear();
        oitAdditiveDraws.clear();

        meshPool.delete();
        programs.release();

        light.delete();
        renderPassUniforms.delete();
        if (drawSelector != null) {
            drawSelector.delete();
        }

        OitConfig.unregisterStorage(releaseOit);
        oitChain.delete();
        insertChain.delete();
        if (noMoves != null) {
            noMoves.close();
            GlStateOps._deleteTexture(noMovesTexture);
        }

        super.delete();
    }

    @Override
    protected <I extends Instance> InstancedInstancer<I> create(InstancerKey<I> key) {
        var recreate = new AbstractInstancer.Recreate<>(key, this);
        return drawSelector == null ? new InstancedInstancer<>(key, recreate)
                : new BatchedInstancedInstancer<>(key, recreate);
    }

    @Override
    protected <I extends Instance> void initialize(InstancerKey<I> key, InstancedInstancer<?> instancer) {
        instancer.init();

        var meshes = key.model()
                        .meshes();
        for (int i = 0; i < meshes.size(); i++) {
            var entry = meshes.get(i);
            #if MC >= 26.3
            // 26.3: first lookup may upload; instancer initialization runs before any render pass.
            Minecraft.getInstance().getTextureManager().getTexture(entry.material().texture());
            #endif
            var mesh = meshPool.alloc(entry.mesh());

            GroupKey<?> groupKey = new GroupKey<>(key.type(), key.environment());
            InstancedDraw instancedDraw = new InstancedDraw(instancer, mesh, groupKey, entry.material(), key.bias(), i,
                    drawTags(key.environment(), key.model(), entry.material(), entry.mesh()));

            allDraws.add(instancedDraw);
            needSort = true;
            instancer.addDrawCall(instancedDraw);
            warmUp(entry.material(), key.type(), key.environment() instanceof EmbeddedEnvironment);
        }
    }

    /**
     * New-draw guest tags; native = {@code null}.
     */
    protected @Nullable DrawTags drawTags(Environment _, Model _, Material _, Mesh _) {
        return null;
    }

    /**
     * Requests a new draw's pipelines ahead of its first frame, outside any render pass.
     */
    protected void warmUp(Material material, InstanceType<?> type, boolean embedded) {
        if (OitTransparency.orderIndependent(material)) {
            OitInsertMode mode = OitConfig.resolveInsertMode();
            if (mode == null) OitPipelines.producer(material, type, OitMode.EVALUATE, embedded, true);
            else OitPipelines.instancedMlab(material, type, mode, embedded, true);
        } else {
            InstancingPipeline.pipelineFor(material, type, embedded, true);
        }
    }

    @Override
    public void renderCrumbling(List<Engine.CrumblingBlock> crumblingBlocks) {
        var byType = doCrumblingSort(crumblingBlocks,
                handle -> handle instanceof InstancedInstancer<?> instancer ? instancer : null);

        if (byType.isEmpty()) {
            return;
        }

        GpuBuffer vertexBuffer = meshPool.vertexBuffer();
        GpuBuffer indexBuffer = meshPool.indexBuffer();
        if (vertexBuffer == null || indexBuffer == null) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return;
        }

        var crumblingMaterial = SimpleMaterial.builder();
        crumblingPipelines.clear();
        for (var groupEntry : byType.entrySet()) {
            for (var pairs : groupEntry.getValue().values()) {
                for (var pair : pairs) {
                    pair.getFirst()
                        .prepareInstanceTexels();
                    for (InstancedDraw draw : pair.getFirst().draws()) {
                        if (crumblingPipelines.containsKey(draw)) continue;
                        CommonCrumbling.applyCrumblingProperties(crumblingMaterial, draw.material());
                        crumblingPipelines.put(draw,
                                crumblingPipelineFor(crumblingMaterial, groupEntry.getKey().instanceType()));
                    }
                }
            }
        }

        CommandEncoder encoder = RenderSystem.getDevice()
                                             .createCommandEncoder();
        var dynamicTransforms = renderPassUniforms.dynamicTransforms(renderModelView);

        TextureManager textureManager = mc.getTextureManager();
        GpuSampler atlasSampler = RenderSystem.getSamplerCache()
                                              .getClampToEdge(FilterMode.LINEAR, true);
        GpuSampler lightOverlaySampler = RenderSystem.getSamplerCache()
                                                     .getClampToEdge(FilterMode.LINEAR);
        GpuSampler crackSampler = RenderSystem.getSamplerCache()
                                              .getRepeat(FilterMode.NEAREST);
        GpuTextureView overlayView = mc.gameRenderer.overlayTexture()
                                                    .getTextureView();
        GpuTextureView lightmapView = mc.gameRenderer.lightmap();

        GlCompat.pushDebugGroup("flywheel:gl/crumbling");
        try (RenderPass pass = encoder.createRenderPass(() -> "flywheel:instanced/crumbling",
                colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", dynamicTransforms);
            pass.setVertexBuffer(0, vertexBuffer.slice());
            meshPool.bindExtras(pass);
            pass.setIndexBuffer(indexBuffer, IndexType.INT);
            pass.setUniform("Sampler1", overlayView, lightOverlaySampler);
            pass.setUniform("Sampler2", lightmapView, lightOverlaySampler);
            bindLight(pass);

            for (var groupEntry : byType.entrySet()) {
                InstanceType<?> instanceType = groupEntry.getKey()
                                                         .instanceType();

                for (var progressEntry : groupEntry.getValue()
                                                   .int2ObjectEntrySet()) {
                    GpuTextureView crackView = textureManager.getTexture(
                                                                     ModelBakery.BREAKING_LOCATIONS.get(progressEntry.getIntKey()))
                                                             .getTextureView();
                    pass.setUniform("_flw_crumblingTex", crackView, crackSampler);

                    for (var pair : progressEntry.getValue()) {
                        InstancedInstancer<?> instancer = pair.getFirst();
                        int index = pair.getSecond().index;
                        BatchedInstancedInstancer<?> batched = drawSelector == null ? null
                                : (BatchedInstancedInstancer<?>) instancer;
                        int batch = batched == null ? 0 : batched.batchForInstance(index);
                        GpuBuffer texels = batched == null ? instancer.instanceTexels() : batched.instanceTexels(batch);
                        if (texels == null) {
                            continue;
                        }

                        for (InstancedDraw draw : instancer.draws()) {
                            var mesh = draw.mesh();
                            if (mesh.isInvalid()) {
                                continue;
                            }
                            CommonCrumbling.applyCrumblingProperties(crumblingMaterial, draw.material());
                            RenderPipeline pipeline = crumblingPipelines.get(draw);
                            if (pipeline == null) {
                                ShaderWarmup.skipped(draw.material(), instanceType);
                                continue;
                            }
                            pass.setRenderPipeline(pipeline);

                            GameTexture atlas = textureManager.getTexture(draw.material()
                                                                                  .texture());
                            pass.setUniform("Sampler0", atlas.getTextureView(), atlasSampler);
                            pass.setUniform("_flw_instances", texels.slice());
                            if (historyPipeline(pipeline)) {
                                GpuBuffer history = batched == null ? instancer.historyTexels()
                                        : batched.historyTexels(batch);
                                GpuBuffer moved = batched == null ? instancer.movedTexels()
                                        : batched.movedTexels(batch);
                                pass.setUniform(InstanceAssemblerComponent.HISTORY_BUFFER_NAME, history.slice());
                                pass.setUniform(InstancedInstancer.MOVED_TEXELS_NAME,
                                        (moved == null ? noMoves() : moved).slice());
                            }
                            pass.setUniform("_FlwInstanceDraw",
                                    renderPassUniforms.material(MaterialEncoder.packProperties(crumblingMaterial)));

                            if (drawSelector == null) {
                                pass.drawIndexed(mesh.indexCount(), 1, mesh.firstIndex(), mesh.baseVertex(), index);
                            } else {
                                int first = batched.batchStart(batch);
                                pass.setUniform(InstancingDrawSelector.NAME,
                                        drawSelector.slice(index - first, first, mesh.baseVertex()));
                                pass.drawIndexed(mesh.indexCount(), 1, mesh.firstIndex(), mesh.baseVertex(), 0);
                            }
                        }
                    }
                }
            }
        }
        GlCompat.popDebugGroup();
    }

    @Override
    public void triggerFallback() {
        InstancingPrograms.kill();
        Minecraft mc = Minecraft.getInstance();
        mc.levelExtractor.allChanged();
    }

    @Override
    public MeshPool meshPool() {
        return meshPool;
    }

    @FunctionalInterface
    public interface PipelineSelector {
        /**
         * Null skips the draw: not yet published.
         */
        @Nullable RenderPipeline pipeline(Material material, InstanceType<?> type, boolean embedded);
    }
}
