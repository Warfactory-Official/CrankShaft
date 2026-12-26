package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.compat.backend.GlStateOps;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTexture;
#if MC < 26.3
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.opengl.GlSampler;
#endif
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.engine.far.FarGlState;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
#endif
#if MC >= 26.4
import dev.engine_room.flywheel.backend.compile.NativeOitScope;
import net.minecraft.client.renderer.oit.OitStage;
#endif
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainReceiverBuffers;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;

import java.util.List;

import static org.lwjgl.opengl.GL45.*;

public final class GlInsertOitChain {
    /** The A-buffer's nodes per pixel of the view, a pool all pixels share. */
    static final int ABUF_DEPTH = 8;
    /** {@code mlab.glsl}'s {@code _FlwAbufNode}. */
    static final long ABUF_NODE_BYTES = 3L * Integer.BYTES;
    private static final int COUNT_OR_HEAD_BINDING = 24;
    private static final int DATA_BINDING = 25;
    private static final int COUNTER_BINDING = 27;
    private static final Vector4fc NEAREST_CLEAR = new Vector4f(-1.0f);
    private static final List<String> CHUNK_SECTION_UNIFORM = List.of("ChunkSection");
    private final OitFramebuffer framebuffer = new OitFramebuffer();
    private final RenderTargetPass producerPass = new RenderTargetPass(() -> "flywheel:oit/mlab/producers");
    private final RenderTargetPass resolvePass = new RenderTargetPass(() -> "flywheel:oit/mlab/resolve");
    private final RenderTargetPass nearestDepthPass = new RenderTargetPass(() -> "flywheel:oit/mlab/nearest_depth");
    private final RawOitChain mainProducers = RawOitChain.borrowed(framebuffer, this);
    @Nullable
    private ResizableStorageBuffer countOrHead; // per-pixel uint: sample count (k-buffer/MLAB) or list head (A-buffer)
    @Nullable
    private ResizableStorageBuffer data;        // K*8B packed samples, or the A-buffer node pool
    @Nullable
    private ResizableStorageBuffer counter;     // A-buffer global node allocator (null for the packed modes)
    private int ubo;                            // host-writable _FlwMlabUniforms (raw GL name; bound at 26)
    private int uniformWidth = -1;
    private int uniformHeight;
    private int uniformMaxNodes;
    private int uniformLayers;
    private int uniformLayerMask;
    private boolean uniformFront;
    @Nullable
    private OitInsertMode allocatedMode;

    public GlInsertOitChain() {
    }

    /**
     * Whether the host accepts {@code mlab.glsl}'s storage bindings; Intel Windows GL caps them at 16.
     */
    public static boolean isSupported() {
        return GlCompat.MAX_SHADER_STORAGE_BUFFER_BINDINGS > COUNTER_BINDING;
    }

    private static void clearWord(int handle, long sizeBytes, int value) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var v = stack.mallocInt(1);
            v.put(0, value);
            glClearNamedBufferSubData(handle, GL30.GL_R32UI, 0L, sizeBytes, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT,
                    v);
        }
    }

    public OitFramebuffer framebuffer() {
        return framebuffer;
    }

    /**
     * {@code sorted}: blocks sorted by view depth, which {@code producer} leaves out while they blend; null: none.
     */
    public boolean render(RenderPassUniforms uniforms, Matrix4fc renderModelView,
                          @Nullable GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer,
                          boolean hasInstanceOit, boolean hasAdditive, @Nullable Runnable prePass,
                          @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                          #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                          @Nullable SodiumTerrainOitReplay terrain, OitInsertMode mode,
                          @Nullable NativeOitReplay nativeReplay, InsertProducerGeometry producer,
                          @Nullable GlSortedLayer sorted) {
        var mainProducer = MainOitHooks.select(mode);
        if (mainProducer != null && !mainProducers.borrowedReady()) mainProducer = null;
        boolean hasBer = ber != null && !ber.isEmpty();
        boolean idle = !hasInstanceOit && chunks == null && !hasBer && terrain == null && nativeReplay == null
                && mainProducer == null;
        #if MC < 26.3
        idle &= fabulous == null || !fabulous.hasAny();
        #endif
        if (idle) {
            return false;
        }
        if (hasInstanceOit && (vertexBuffer == null || indexBuffer == null)) {
            return false;
        }

        Minecraft mc = Minecraft.getInstance();
        #if MC >= 26.3
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        #else
        RenderTarget translucentTarget = mc.levelRenderer.translucentTarget();
        RenderTarget target = translucentTarget != null ? translucentTarget : mc.gameRenderer.mainRenderTarget();
        #endif
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return false;
        }
        int width = target.width;
        int height = target.height;
        if (width <= 0 || height <= 0) {
            return false; // 0-sized target (a transient resize frame): a 0-byte storage alloc/clear is a GL error
        }

        if (prePass != null) {
            prePass.run();
        }
        #if MC >= 26.4
        // 26.4: the native replay leaves engine terrain to the insert passes.
        if (nativeReplay != null) terrain = nativeReplay.terrain();
        #endif
        if (terrain != null) {
            terrain.prepareCull(depthView, width, height, true);
        }

        int layerMask = #if MC < 26.3 fabulous != null ? fabulous.layerMask(!OitConfig.exactFabulous()) : #endif 0;
        boolean blends = sorted != null && sorted.begin(mode, #if MC < 26.3 fabulous != null #else false #endif,
                hasAdditive, nativeReplay != null || mainProducer != null && mainProducer.hasEmission());
        boolean front = blends && sorted.front();
        beginStorage(mode, width, height, layerMask, front);

        framebuffer.prepareSize(); // no wavelet chain targets
        OitFrame frame = OitFrame.capture(uniforms.dynamicTransforms(renderModelView),
                hasInstanceOit ? vertexBuffer : null,
                hasInstanceOit ? indexBuffer : null, null);
        CommandEncoder encoder = frame.encoder();
        if (nativeReplay != null) nativeReplay.prepareInsert(framebuffer, frame #if MC < 26.4 , false #endif);
        #if MC < 26.3
        if (fabulous != null) {
            LayerOitReplay.prepass(encoder, fabulous, framebuffer);
        }
        #else
        if (hasInstanceOit && ClassicSky.active()) {
            ClassicSky.prepare(encoder, framebuffer);
        }
        #endif

        RawOitTarget mainTarget = mainProducer == null ? null
                : mainProducer.begin(colorView, depthView, width, height);
        if (mainProducer != null) mainProducers.beginBorrowed(mainTarget);
        var producerDesc = producerPass.descriptor(colorView, depthView, width, height);
        GlCompat.pushDebugGroup("flywheel:gl/oit/mlab/producers");
        try (RenderPass pass = encoder.createRenderPass(producerDesc)) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", frame.dynamicTransforms());
            if (hasInstanceOit) {
                bindStorage(mode);
                #if MC >= 26.3
                // Draw the fullscreen layers while the pass has no instance or terrain vertex buffers bound.
                if (ClassicSky.clouds()) {
                    insertLayer(pass, mode, frame.oitSampler(), framebuffer.cloudsColorView(), framebuffer.cloudsDepthView());
                }
                if (ClassicSky.weather()) {
                    insertLayer(pass, mode, frame.oitSampler(), framebuffer.weatherColorView(), framebuffer.weatherDepthView());
                }
                #endif
                pass.setVertexBuffer(0, frame.vertexBuffer().slice());
                pass.setIndexBuffer(frame.indexBuffer(), IndexType.INT);
                pass.setUniform("Sampler1", frame.overlayView(), frame.loSampler());
                pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
                producer.submit(pass, mode, frame, false);
            }
            if (chunks != null) {
                replayChunks(pass, chunks, mode, frame);
            }
            if (hasBer) {
                replayBer(pass, ber, mode, frame);
            }
            if (terrain != null) {
                bindStorage(mode);
                terrain.replayInsert(pass, mode, frame.lightmapView(), frame.loSampler());
            }
            #if MC < 26.3
            if (fabulous != null && OitConfig.exactFabulous() && fabulous.hasWeather()) {
                WeatherOitReplay.replayInsert(pass, fabulous, mode, frame, () -> bindStorage(mode));
            }
            #endif
        } finally {
            GlCompat.popDebugGroup();
        }

        if (nativeReplay != null) {
            bindStorage(mode);
            nativeReplay.replayInsert(producerDesc, mode, false, null, frame);
        }
        if (mainProducer != null) {
            try (var state = FarGlState.capture()) {
                var window = mainProducers.borrowedPass(mainTarget, null, mode);
                window.bind();
                mainProducer.draw(window);
            }
        }
        GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);

        if (blends) {
            sorted.render(frame, depthView, width, height, pass -> {
                #if MC < 26.3
                bindLayers(fabulous, pass, frame);
                #endif
                bindStorage(mode);
            });
            if (front) sorted.storeFront(countOrHead.handle());
        }

        boolean nativeAdditive = nativeReplay != null && nativeReplay.hasAdditive();
        boolean mainEmission = mainProducer != null && mainProducer.hasEmission();
        boolean emission = hasAdditive || nativeAdditive || mainEmission;
        if (emission) {
            framebuffer.prepareEmission();
            RenderPassDescriptor emissionDesc = framebuffer.emissionDescriptor(depthView);
            GlCompat.pushDebugGroup("flywheel:gl/oit/mlab/emission");
            // Clears the emission target for the native replay too.
            try (RenderPass pass = encoder.createRenderPass(emissionDesc)) {
                if (hasAdditive) {
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform("DynamicTransforms", frame.dynamicTransforms());
                    pass.setVertexBuffer(0, frame.vertexBuffer().slice());
                    pass.setIndexBuffer(frame.indexBuffer(), IndexType.INT);
                    pass.setUniform("Sampler1", frame.overlayView(), frame.loSampler());
                    pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
                    #if MC < 26.3
                    bindLayers(fabulous, pass, frame);
                    #endif
                    bindStorage(mode);
                    producer.submit(pass, mode, frame, true);
                }
            } finally {
                GlCompat.popDebugGroup();
            }
            if (nativeAdditive) {
                bindStorage(mode);
                nativeReplay.replayInsert(emissionDesc, mode, true, null, frame);
            }
            if (mainEmission) {
                try (var state = FarGlState.capture()) {
                    var window = mainProducers.borrowedEmission(mainTarget, mode,
                            #if MC < 26.3 () -> bindRawLayers(fabulous) #else () -> {
                            } #endif);
                    window.bind();
                    mainProducer.draw(window);
                }
            }
        }

        framebuffer.prepareNearestDepth();
        resolve(frame, #if MC < 26.3 fabulous, #endif colorView, depthView, width, height, mode, emission,
                blends ? sorted : null);
        var depthDesc = nearestDepthPass.descriptor(colorView, depthView, width, height);
        GlCompat.pushDebugGroup("flywheel:gl/oit/mlab/nearest_depth");
        try (RenderPass pass = frame.encoder().createRenderPass(depthDesc)) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", frame.dynamicTransforms());
            pass.setRenderPipeline(OitPipelines.mlabNearestDepth());
            pass.setUniform("_flw_mlabNearest", framebuffer.nearestDepthView(), frame.oitSampler());
            pass.draw(3, 1, 0, 0);
        } finally {
            GlCompat.popDebugGroup();
        }
        return true;
    }

    private void resolve(OitFrame frame, #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                         GpuTextureView colorView, GpuTextureView depthView, int width, int height,
                         OitInsertMode mode, boolean emission, @Nullable GlSortedLayer sorted) {
        // Discarded resolve pixels need the negative R32F sentinel. Clear the image directly
        // without binding a temporary framebuffer or changing the current pass's color mask.
        var nearest = framebuffer.nearestDepthView().texture();
        boolean clearsImage = GlCompat.CAPABILITIES.OpenGL44 || GlCompat.CAPABILITIES.GL_ARB_clear_texture;
        if (!clearsImage) frame.encoder().clearColorTexture(nearest, NEAREST_CLEAR);
        var resolveDesc = resolvePass.descriptor(colorView, depthView, width, height, framebuffer.nearestDepthView());
        GlCompat.pushDebugGroup("flywheel:gl/oit/mlab/resolve");
        try (RenderPass pass = frame.encoder().createRenderPass(resolveDesc)) {
            // Once attached, as GlSortedLayer's targets.
            if (clearsImage) {
                try (var stack = MemoryStack.stackPush()) {
                    GL44C.glClearTexImage(((GlTexture) nearest).glId(), 0, GL_RED, GL_FLOAT, stack.floats(-1.0f));
                }
            }
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", frame.dynamicTransforms());
            pass.setRenderPipeline(OitPipelines.mlabResolve(mode, emission, sorted == null ? 0 : sorted.resolveFlags()));
            bindStorage(mode);
            if (sorted != null) sorted.bindReads();
            #if MC < 26.3
            bindLayers(fabulous, pass, frame);
            #endif
            if (emission) {
                pass.setUniform("_flw_emission", framebuffer.emissionView(), frame.oitSampler());
            }
            pass.draw(3, 1, 0, 0);
        } finally {
            GlCompat.popDebugGroup();
        }
    }

    #if MC < 26.3
    private void bindLayers(@Nullable FabulousCaptures fabulous, RenderPass pass, OitFrame frame) {
        GpuTextureView ph = frame.lightmapView();
        GpuSampler s = frame.oitSampler();
        boolean clouds = fabulous != null && fabulous.hasClouds();
        boolean item = fabulous != null && fabulous.hasItemLayer();
        boolean particle = fabulous != null && fabulous.hasParticleLayer();
        boolean weather = fabulous != null && fabulous.hasWeather() && !OitConfig.exactFabulous();
        pass.setUniform("_flw_layerColor", clouds ? framebuffer.cloudsColorView() : ph, s);
        pass.setUniform("_flw_layerDepth", clouds ? framebuffer.cloudsDepthView() : ph, s);
        pass.setUniform("_flw_layerColor1", item ? fabulous.itemLayerColor : ph, s);
        pass.setUniform("_flw_layerDepth1", item ? fabulous.itemLayerDepth : ph, s);
        pass.setUniform("_flw_layerColor2", particle ? fabulous.particleLayerColor : ph, s);
        pass.setUniform("_flw_layerDepth2", particle ? fabulous.particleLayerDepth : ph, s);
        pass.setUniform("_flw_layerColor3", weather ? framebuffer.weatherColorView() : ph, s);
        pass.setUniform("_flw_layerDepth3", weather ? framebuffer.weatherDepthView() : ph, s);
    }
    #endif

    #if MC < 26.3
    // bindLayers for raw emission readers, at RawOitShaders.LAYER_UNIT; absent layers stay out of the layer mask.
    private void bindRawLayers(@Nullable FabulousCaptures fabulous) {
        if (fabulous == null) return;
        int sampler = ((GlSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)).getId();
        if (fabulous.hasClouds()) {
            RawOitChain.bindLayer(0, framebuffer.cloudsColorView(), framebuffer.cloudsDepthView(), sampler);
        }
        if (fabulous.hasItemLayer()) {
            RawOitChain.bindLayer(1, fabulous.itemLayerColor, fabulous.itemLayerDepth, sampler);
        }
        if (fabulous.hasParticleLayer()) {
            RawOitChain.bindLayer(2, fabulous.particleLayerColor, fabulous.particleLayerDepth, sampler);
        }
        if (fabulous.hasWeather() && !OitConfig.exactFabulous()) {
            RawOitChain.bindLayer(3, framebuffer.weatherColorView(), framebuffer.weatherDepthView(), sampler);
        }
    }
    #endif

    #if MC >= 26.3
    private static void insertLayer(RenderPass pass, OitInsertMode mode, GpuSampler sampler,
                                    GpuTextureView color, GpuTextureView depth) {
        pass.setRenderPipeline(OitPipelines.skyMlab(mode));
        pass.setUniform("_flw_layerColor", color, sampler);
        pass.setUniform("_flw_layerDepth", depth, sampler);
        pass.draw(3, 1, 0, 0);
    }
    #endif

    private void replayChunks(RenderPass pass, ChunkSectionsToRender sections, OitInsertMode mode, OitFrame frame) {
        #if MC >= 26.4
        // 26.4: vanilla's accumulate producers, adapted to insert; vertex pulling leaves no engine chunk producer.
        bindStorage(mode);
        NativeOitScope.runInsert(mode, false, null, () -> ChunkReplayData.replay(pass, sections, OitStage.ACCUMULATE));
        #elif MC >= 26.3
        var separate = OitPipelines.chunkMlab(mode, false);
        var indirect = OitPipelines.chunkMlab(mode, true);
        pass.setUniform("Sampler0", ChunkReplayData.textureView(), TerrainAtlasFilter.sampler());
        pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
        bindStorage(mode);
        ChunkReplayData.replay(pass, sections, separate, indirect);
        #else
        var drawGroup = sections.drawGroupsPerLayer().get(ChunkSectionLayer.TRANSLUCENT);
        if (drawGroup == null || drawGroup.isEmpty()) {
            return;
        }
        int maxIndices = sections.maxIndicesRequired();
        RenderSystem.AutoStorageIndexBuffer autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer indexBuffer = maxIndices == 0 ? null : autoIndices.getBuffer(maxIndices);
        IndexType indexType = maxIndices == 0 ? null : autoIndices.type();
        pass.setRenderPipeline(OitPipelines.chunkMlab(mode));
        pass.setUniform("Sampler0", sections.textureView(), TerrainAtlasFilter.sampler());
        pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
        bindStorage(mode); // re-bind after the pipeline prime, defensive against RHI state churn

        GpuBufferSlice[] chunkInfos = sections.chunkSectionInfos();
        for (var draws : drawGroup.values()) {
            if (!draws.isEmpty()) {
                var reversed = draws.reversed();
                if (TerrainOverlayDraw.isEmpty()) {
                    pass.drawMultipleIndexed(reversed, indexBuffer, indexType, CHUNK_SECTION_UNIFORM, chunkInfos);
                } else {
                    TerrainReceiverBuffers.forEachRun(reversed, (receivers, run) -> {
                        pass.setUniform("TerrainReceiverIds", receivers);
                        pass.drawMultipleIndexed(run, indexBuffer, indexType, CHUNK_SECTION_UNIFORM, chunkInfos);
                    });
                }
            }
        }
        #endif
    }

    private void replayBer(RenderPass pass, BerTranslucentCapture ber, OitInsertMode mode, OitFrame frame) {
        for (BerFamily family : BerFamily.VALUES) {
            var draws = ber.draws(family);
            if (draws.isEmpty()) {
                continue;
            }
            pass.setRenderPipeline(OitPipelines.berMlab(family, mode));
            if (family.overlay) {
                pass.setUniform("Sampler1", frame.overlayView(), frame.loSampler());
            }
            if (family.lightmap) {
                pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
            }
            bindStorage(mode);
            for (int i = 0; i < draws.size(); i++) {
                var draw = draws.get(i);
                var renderType = draw.renderType();
                var info = draw.info();
                pass.setUniform("DynamicTransforms", renderType.dynamicTransforms());
                var textures = renderType.textures();
                for (int t = 0; t < textures.size(); t++) {
                    var texture = textures.get(t);
                    String name = texture.name();
                    if ((!family.overlay && "Sampler1".equals(name)) || (!family.lightmap && "Sampler2".equals(name))) {
                        continue;
                    }
                    pass.setUniform(name, texture.textureView(), texture.sampler());
                }
                pass.setVertexBuffer(0, info.vertexBuffer().slice());
                pass.setIndexBuffer(info.indexBuffer(), info.indexType());
                pass.drawIndexed(info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
            }
        }
    }

    /**
     * Clears the selected algorithm's storage for an explicit viewport; render thread, before any producer.
     */
    public void beginStorage(OitInsertMode mode, int width, int height, int layerMask) {
        beginStorage(mode, width, height, layerMask, false);
    }

    // front: with room for GlSortedLayer.storeFront past the counts or list heads.
    private void beginStorage(OitInsertMode mode, int width, int height, int layerMask, boolean front) {
        long pixels = (long) width * height;
        int layers = OitConfig.layersFor(mode);
        int maxNodes = mode == OitInsertMode.ABUFFER ? (int) Math.min(pixels * ABUF_DEPTH,
                Math.min(GlCompat.MAX_SHADER_STORAGE_BLOCK_SIZE / ABUF_NODE_BYTES, Integer.MAX_VALUE)) : 0;
        ensureStorage(mode, pixels, front ? 3 : 1, layers, maxNodes);
        GL42.glMemoryBarrier(GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
        clearWord(countOrHead.handle(), pixels * Integer.BYTES, mode == OitInsertMode.ABUFFER ? 0xFFFFFFFF : 0);
        if (counter != null) clearWord(counter.handle(), Integer.BYTES, 0);
        writeUniforms(width, height, maxNodes, layers, layerMask, front);
    }

    /**
     * Rebinds this chain's storage after a producer has installed its own bindings.
     */
    public void bindStorage(OitInsertMode mode) {
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, COUNT_OR_HEAD_BINDING, countOrHead.handle());
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, DATA_BINDING, data.handle());
        if (mode == OitInsertMode.ABUFFER) {
            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, COUNTER_BINDING, counter.handle());
        }
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 26, ubo);
    }

    private void ensureStorage(OitInsertMode mode, long pixels, int pixelWords, int layers, int maxNodes) {
        if (ubo == 0) {
            ubo = glCreateBuffers();
            glNamedBufferStorage(ubo, 32L,
                    GL_DYNAMIC_STORAGE_BIT); // std140 _FlwMlabUniforms (24B used)
        }
        if (countOrHead == null) {
            countOrHead = new ResizableStorageBuffer();
        }
        if (countOrHead.capacity() < pixels * pixelWords * Integer.BYTES) {
            countOrHead.ensureCapacity(pixels * pixelWords * Integer.BYTES);
        }
        if (mode != allocatedMode) {
            if (data != null) {
                data.delete();
                data = null;
            }
            if (counter != null) {
                counter.delete();
                counter = null;
            }
            allocatedMode = mode;
        }
        long dataBytes = mode == OitInsertMode.ABUFFER ? maxNodes * ABUF_NODE_BYTES
                : pixels * (layers + (mode == OitInsertMode.MLAB ? 1L : 0L)) * 8L;
        if (data == null) {
            data = new ResizableStorageBuffer();
        }
        if (data.capacity() < dataBytes) {
            data.ensureCapacity(dataBytes);
        }
        if (mode == OitInsertMode.ABUFFER) {
            if (counter == null) {
                counter = new ResizableStorageBuffer();
            }
            if (counter.capacity() < Integer.BYTES) {
                counter.ensureCapacity(Integer.BYTES);
            }
        }
    }

    private void writeUniforms(int width, int height, int maxNodes, int layers, int layerMask, boolean front) {
        if (width == uniformWidth && height == uniformHeight && maxNodes == uniformMaxNodes
                && layers == uniformLayers && layerMask == uniformLayerMask && front == uniformFront) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var buf = stack.mallocInt(6); // uvec2 size, uint maxNodes, uint K, uint layerMask, uint front
            buf.put(0, width).put(1, height).put(2, maxNodes).put(3, layers).put(4, layerMask).put(5, front ? 1 : 0);
            glNamedBufferSubData(ubo, 0L, buf);
        }
        uniformWidth = width;
        uniformHeight = height;
        uniformMaxNodes = maxNodes;
        uniformLayers = layers;
        uniformLayerMask = layerMask;
        uniformFront = front;
    }

    public void delete() {
        mainProducers.close();
        release();
    }

    /**
     * Frees the targets and buffers and keeps the programs; the next frame allocates them again.
     */
    public void release() {
        mainProducers.release();
        framebuffer.delete();
        if (countOrHead != null) {
            countOrHead.delete();
            countOrHead = null;
        }
        if (data != null) {
            data.delete();
            data = null;
        }
        if (counter != null) {
            counter.delete();
            counter = null;
        }
        if (ubo != 0) {
            glDeleteBuffers(ubo);
            ubo = 0;
            uniformWidth = -1;
        }
        allocatedMode = null;
    }

    public interface InsertProducerGeometry {
        /**
         * {@code additive}: submit only {@code ORDER_INDEPENDENT_ADDITIVE} draws, which read the finished samples into
         * the emission target; otherwise only the occluding ones, which insert.
         */
        void submit(RenderPass pass, OitInsertMode mode, OitFrame f, boolean additive);
    }
}
