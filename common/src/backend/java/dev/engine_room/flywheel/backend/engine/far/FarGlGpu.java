package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
#if MC >= 26.4
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
#endif
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlConst;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.compile.FarPrograms;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.PipelineVersions;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.indirect.IndirectPipeline;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.gl.GlBindlessTable;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.backend.gl.GlTextureUnit;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.IntFunction;

/**
 * The GL far device: raw GL beside Blaze3D's GL backend, compute programs from {@link FarPrograms} and row
 * pipelines from the indirect engine, drawn through {@link FarGlDraw} inside a host's pass-free window.
 */
final class FarGlGpu implements FarGpu {
    private static final float[] CLEAR_ZERO = {0, 0, 0, 0};
    private static final int UBO_INSTANCE_DRAW = 11;
    private static final int UBO_EMBED_DRAW = 12;
    private static final int DRAW_BYTES = 48;
    private static final int UNIT_ATLAS_COLOR = 13;
    private static final int UNIT_ATLAS_AUX = 14;
    private static final int UNIT_ATLAS_NORMAL = 15;
    private static final int UNIT_ATLAS_MATERIAL = 16;

    private final Map<RenderPipeline, FarGlDraw> rawPipelines = new HashMap<>();
    // Vanilla's GL vertex arrays bind every slot of the array they take.
    private final GpuBufferSlice[] vertexSlices = new GpuBufferSlice[
            #if MC >= 26.4 CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS #else RenderPass.MAX_VERTEX_BUFFERS #endif];
    private InstanceTypeIds.@Nullable Snapshot snapshot;
    private int rawFramebuffer;
    private int emptyVertexArray;

    static boolean supported() {
        return FarPrograms.get() != null && IndirectPrograms.allLoaded();
    }

    @Override
    public boolean bindless() {
        return GlCompat.SUPPORTS_BINDLESS_TEXTURES;
    }

    @Override
    public long maxStorageBlock() {
        return GlCompat.MAX_SHADER_STORAGE_BLOCK_SIZE;
    }

    @Override
    public int computeGroups(int invocations) {
        return GlCompat.getComputeGroupCount(invocations);
    }

    @Override
    public Buffer buffer() {
        return new FarBuffer();
    }

    @Override
    public Buffer uniformBuffer() {
        return new FarBuffer();
    }

    @Override
    public Readback readback() {
        return new FarReadback();
    }

    @Override
    public Atlas atlas(GpuFormat[] formats, int size, int levels) {
        return new GlAtlas(formats, size, levels);
    }

    @Override
    public Scratch scratch(int size) {
        return new GlScratch(size);
    }

    @Override
    public InstanceTypeIds.@Nullable Snapshot preparePrograms() {
        snapshot = FarPrograms.get().prepare();
        return snapshot;
    }

    @Override
    public boolean prepareLayerPrograms() {
        return FarPrograms.get().prepareLayers();
    }

    @Override
    public Pipeline @Nullable [] rowPipelines(Material material, boolean surface) {
        var pipelines = IndirectPipeline.farPipelinesFor(material, surface);
        return pipelines == null ? null : new Pipeline[]{new GlPipeline(pipelines[0]), new GlPipeline(pipelines[1])};
    }

    @Override
    public @Nullable Pipeline capturePipeline(Material material) {
        var pipeline = FarLayerPipeline.get(material);
        return pipeline == null ? null : new GlPipeline(pipeline);
    }

    @Override
    public @Nullable Pipeline impostorPipeline(boolean surface) {
        var pipeline = FarImpostorPipeline.get(surface);
        return pipeline == null ? null : new GlPipeline(pipeline);
    }

    @Override
    public void prunePipelines() {
        rawPipelines.keySet().removeIf(pipeline -> !RenderPipelineCompiler.ready(pipeline));
    }

    @Override
    public void preparePipeline(Pipeline pipeline) {
        rawPipelines.computeIfAbsent(((GlPipeline) pipeline).info(), FarGlDraw::new);
    }

    /**
     * The prepared raw draw of a pipeline published this frame.
     */
    FarGlDraw rawPipeline(RenderPipeline pipeline) {
        return rawPipelines.get(pipeline);
    }

    /**
     * Slot 0 of the vertex buffers a raw draw binds; the remaining slots stay empty.
     */
    GpuBufferSlice[] vertexSlices(@Nullable GpuBufferSlice vertices) {
        vertexSlices[0] = vertices;
        return vertexSlices;
    }

    /**
     * A vertex array without attributes for draws that read no vertex input.
     */
    void bindEmptyVertexArray() {
        if (emptyVertexArray == 0) emptyVertexArray = GL45C.glCreateVertexArrays();
        GlStateManager._glBindVertexArray(emptyVertexArray);
    }

    @Override
    public void frameUniforms(RenderContext frame, Matrix4fc projection) {
        Uniforms.bindAll();
        FrameUniforms.bindView(frame, projection);
    }

    @Override
    public void mainFrameUniforms() {
        FrameUniforms.bind();
    }

    @Override
    public void refreshBindless() {
        GlBindlessTable.refresh(Minecraft.getInstance().getTextureManager());
    }

    @Override
    public Scope hostScope() {
        return FarGlState.capture();
    }

    @Override
    public Scope publicationScope() {
        return FarComputeState.captureLayerPublication();
    }

    @Override
    public void pushLabel(String label) {
        GlCompat.pushDebugGroup(label);
    }

    @Override
    public void popLabel() {
        GlCompat.popDebugGroup();
    }

    @Override
    public void storage(int binding, Buffer buffer) {
        ((FarBuffer) buffer).bindStorage(binding);
    }

    @Override
    public void uniform(int binding, Buffer buffer) {
        ((FarBuffer) buffer).bindUniform(binding);
    }

    @Override
    public void uniform(int binding, GpuBufferSlice slice) {
        GL30C.glBindBufferRange(GL31C.GL_UNIFORM_BUFFER, binding, ((GlBuffer) slice.buffer()).handle(),
                slice.offset(), slice.length());
    }

    @Override
    public void image(int unit, Image image, int level, int access) {
        var gl = (GlImage) image;
        GL42C.glBindImageTexture(unit, gl.id(), level, gl.layered(), 0, switch (access) {
            case ACCESS_READ -> GL15C.GL_READ_ONLY;
            case ACCESS_WRITE -> GL15C.GL_WRITE_ONLY;
            default -> GL15C.GL_READ_WRITE;
        }, GlConst.toGlInternalId(gl.format()));
    }

    @Override
    public void sampled(int unit, Image image) {
        var gl = (GlImage) image;
        if (!gl.layered()) {
            GlTextureUnit.bind2D(unit, gl.id());
            return;
        }
        if (GlTextureUnit.tracked(unit)) {
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, gl.id());
        } else GL45C.glBindTextureUnit(unit, gl.id());
        GL33C.glBindSampler(unit, 0);
    }

    @Override
    public void kernelUInt(FarKernel kernel, String name, int value) {
        var program = program(kernel);
        program.bind();
        program.setUInt(name, value);
    }

    @Override
    public void kernelBool(FarKernel kernel, String name, boolean value) {
        var program = program(kernel);
        program.bind();
        program.setBool(name, value);
    }

    @Override
    public void kernelUVec3(FarKernel kernel, String name, int x, int y, int z) {
        var program = program(kernel);
        program.bind();
        GL30C.glUniform3ui(program.getUniformLocation(name), x, y, z);
    }

    @Override
    public void dispatch(FarKernel kernel, int groups) {
        program(kernel).bind();
        GL43C.glDispatchCompute(groups, 1, 1);
    }

    @Override
    public void dispatchIndirect(FarKernel kernel, Buffer arguments, long offset) {
        program(kernel).bind();
        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, ((FarBuffer) arguments).handle());
        GL43C.glDispatchComputeIndirect(offset);
    }

    @Override
    public void barrier(int barriers) {
        int bits = 0;
        if ((barriers & BARRIER_STORAGE) != 0) bits |= GL43C.GL_SHADER_STORAGE_BARRIER_BIT;
        if ((barriers & BARRIER_COMMAND) != 0) bits |= GL42C.GL_COMMAND_BARRIER_BIT;
        if ((barriers & BARRIER_IMAGE) != 0) bits |= GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT;
        if ((barriers & BARRIER_TEXTURE_FETCH) != 0) bits |= GL42C.GL_TEXTURE_FETCH_BARRIER_BIT;
        if ((barriers & BARRIER_BUFFER_UPDATE) != 0) bits |= GL42C.GL_BUFFER_UPDATE_BARRIER_BIT;
        if ((barriers & BARRIER_FRAMEBUFFER) != 0) bits |= GL42C.GL_FRAMEBUFFER_BARRIER_BIT;
        GL42C.glMemoryBarrier(bits);
    }

    private GlProgram program(FarKernel kernel) {
        var programs = FarPrograms.get();
        return switch (kernel) {
            case ENTRIES -> programs.entries();
            case CULL -> programs.cull(snapshot);
            case APPLY -> IndirectPrograms.get().getApplyProgram();
            case PARTS -> programs.parts();
            case BOUNDS -> programs.bounds(snapshot);
            case BRICKS -> programs.bricks(snapshot);
            case BAKE_FINISH -> programs.bakeFinish();
            case BAKE_MIP -> programs.bakeMip();
            case BAKE_COMPARE -> programs.bakeCompare();
            case LAYER_SORT -> programs.layerSort();
            case LAYER_MIP -> programs.layerMip();
            case LAYER_COPY -> programs.layerCopy();
            case LAYER_COMPARE -> programs.layerCompare();
        };
    }

    @Override
    public TargetPass targets(GpuTextureView color, GpuTextureView depth, @Nullable Surfaces surfaces,
                              Buffer commands, RowInputs inputs) {
        return new GlTargetPass(color, depth, surfaces, (FarBuffer) commands, inputs);
    }

    @Override
    public RowPass bake(Scratch scratch, Buffer commands, RowInputs inputs) {
        return new GlBakePass((GlScratch) scratch, (FarBuffer) commands, inputs);
    }

    @Override
    public CapturePass capture(Scratch scratch, Buffer commands, RowInputs inputs) {
        return new GlCapturePass((GlScratch) scratch, (FarBuffer) commands, inputs);
    }

    @Override
    public void delete() {
        if (rawFramebuffer != 0) GL30C.glDeleteFramebuffers(rawFramebuffer);
        rawFramebuffer = 0;
        if (emptyVertexArray != 0) GL30C.glDeleteVertexArrays(emptyVertexArray);
        emptyVertexArray = 0;
    }

    private FarGlDraw bindRawPipeline(RenderPipeline pipeline, RowInputs inputs) {
        var draw = rawPipelines.get(pipeline);
        draw.bind();
        draw.uniform("Projection", inputs.projection());
        draw.uniform("Fog", inputs.fog());
        draw.uniform("Lighting", inputs.lighting());
        draw.uniform("DynamicTransforms", inputs.transform());
        draw.uniform("_FlwRenderOrigin", inputs.renderOrigin());
        var mc = Minecraft.getInstance();
        var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        draw.texture("Sampler1", mc.gameRenderer.overlayTexture().getTextureView(), sampler);
        draw.texture("Sampler2", mc.gameRenderer.lightmap(), sampler);
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        GlStateOps._disableScissorTest();
        return draw;
    }

    private static void submitRaw(int start, int end, GpuBufferSlice instanceDraw, GpuBufferSlice embedDraw) {
        bindUniform(UBO_INSTANCE_DRAW, instanceDraw);
        bindUniform(UBO_EMBED_DRAW, embedDraw);
        GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, (long) start * DRAW_BYTES,
                end - start, DRAW_BYTES);
    }

    private static void bindUniform(int binding, GpuBufferSlice slice) {
        GL30C.glBindBufferRange(GL31C.GL_UNIFORM_BUFFER, binding, ((GlBuffer) slice.buffer()).handle(),
                slice.offset(), slice.length());
    }

    private static int id(GpuTexture texture) {
        return ((GlTexture) texture).glId();
    }

    private static int id(GpuTextureView view) {
        return ((GlTextureView) view).glId();
    }

    private abstract class GlRowPass implements RowPass {
        final FarBuffer commands;
        final RowInputs inputs;
        @Nullable FarGlDraw draw;
        private boolean rowsBound;

        GlRowPass(FarBuffer commands, RowInputs inputs) {
            this.commands = commands;
            this.inputs = inputs;
        }

        void bindRows(boolean refresh) {
            if (rowsBound) return;
            rowsBound = true;
            if (GlCompat.SUPPORTS_BINDLESS_TEXTURES) {
                if (refresh) GlBindlessTable.refresh(Minecraft.getInstance().getTextureManager());
                GlBindlessTable.bind();
            }
            GlBufferType.DRAW_INDIRECT_BUFFER.bind(commands.handle());
        }

        void rawRows(Pipeline pipeline) {
            bindRows(false);
            draw = bindRawPipeline(((GlPipeline) pipeline).info(), inputs);
            draw.vertices(vertexSlices(inputs.meshes().vertexBuffer().slice()));
            draw.indices(inputs.meshes().indexBuffer());
        }

        @Override
        public void texture(Material material) {
            draw.texture("Sampler0", Minecraft.getInstance().getTextureManager().getTexture(material.texture())
                                              .getTextureView(), MaterialSamplers.get(material));
        }
    }

    private final class GlTargetPass extends GlRowPass implements TargetPass {
        private final @Nullable Surfaces surfaces;

        GlTargetPass(GpuTextureView color, GpuTextureView depth, @Nullable Surfaces surfaces, FarBuffer commands,
                     RowInputs inputs) {
            super(commands, inputs);
            this.surfaces = surfaces;
            GlStateTracker.invalidateEncoderProgramCache();
            if (rawFramebuffer == 0) rawFramebuffer = GL45C.glCreateFramebuffers();
            GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_COLOR_ATTACHMENT0, id(color), 0);
            GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_DEPTH_ATTACHMENT, id(depth), 0);
            GL45C.glNamedFramebufferDrawBuffer(rawFramebuffer, GL30C.GL_COLOR_ATTACHMENT0);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, rawFramebuffer);
            GL11C.glViewport(0, 0, color.texture().getWidth(0), color.texture().getHeight(0));
            GlStateOps._disableScissorTest();
            GlStateOps._colorMask(0, 15);
            GlStateOps._depthMask(true);
            GL45C.glClearNamedFramebufferfv(rawFramebuffer, GL11C.GL_COLOR, 0, CLEAR_ZERO);
            GL45C.glClearNamedFramebufferfv(rawFramebuffer, GL11C.GL_DEPTH, 0, CLEAR_ZERO);
        }

        @Override
        public void pipeline(Pipeline pipeline) {
            rawRows(pipeline);
        }

        @Override
        public void submit(int start, int end, GpuBufferSlice instanceDraw, IntFunction<GpuBufferSlice> embedDraw) {
            if (surfaces == null) {
                submitRaw(start, end, instanceDraw, embedDraw.apply(start));
            } else {
                try (var _ = FarMrt.attach(id(surfaces.normal()), id(surfaces.light()), id(surfaces.material()))) {
                    submitRaw(start, end, instanceDraw, embedDraw.apply(start));
                }
            }
        }

        @Override
        public void impostors(Pipeline pipeline, Atlas atlas, Buffer arguments) {
            var draw = bindRawPipeline(((GlPipeline) pipeline).info(), inputs);
            draw.vertices(vertexSlices(null));
            var images = (GlAtlas) atlas;
            GL45C.glBindTextureUnit(UNIT_ATLAS_COLOR, images.id(FarAtlas.COLOR));
            GL45C.glBindTextureUnit(UNIT_ATLAS_AUX, images.id(FarAtlas.AUX));
            GL45C.glBindTextureUnit(UNIT_ATLAS_NORMAL, images.id(FarAtlas.NORMAL));
            // The atlas filters by its own parameters; frontend draws leave sampler objects on these units.
            GL33C.glBindSampler(UNIT_ATLAS_COLOR, 0);
            GL33C.glBindSampler(UNIT_ATLAS_AUX, 0);
            GL33C.glBindSampler(UNIT_ATLAS_NORMAL, 0);
            if (surfaces != null) {
                GL45C.glBindTextureUnit(UNIT_ATLAS_MATERIAL, images.id(FarAtlas.MATERIAL));
            }
            GlBufferType.DRAW_INDIRECT_BUFFER.bind(((FarBuffer) arguments).handle());
            if (surfaces == null) {
                GL40C.glDrawArraysIndirect(GL11C.GL_TRIANGLES, 0);
            } else {
                try (var _ = FarMrt.attach(rawFramebuffer, id(surfaces.normal()), id(surfaces.light()),
                        id(surfaces.material()))) {
                    GL40C.glDrawArraysIndirect(GL11C.GL_TRIANGLES, 0);
                }
            }
        }

        @Override
        public void close() {
        }
    }

    private final class GlBakePass extends GlRowPass {
        // A brick's face rects clip its part's rows (gl_ClipDistance 0-3); rows in front of a face clamp onto it
        // (depth 1), capping what the brick cuts, and those behind to 0, uncovered. State Blaze3D does not track.
        private static final int[] CAPABILITIES = {GL30C.GL_CLIP_DISTANCE0, GL30C.GL_CLIP_DISTANCE0 + 1,
                GL30C.GL_CLIP_DISTANCE0 + 2, GL30C.GL_CLIP_DISTANCE0 + 3, GL32C.GL_DEPTH_CLAMP};
        private final GlScratch scratch;
        private final RenderPass pass;
        private final int enabled;
        private @Nullable RenderPipeline lastPipeline;
        private @Nullable Identifier lastTexture;
        private @Nullable GpuSampler lastSampler;
        private boolean prime;

        GlBakePass(GlScratch scratch, FarBuffer commands, RowInputs inputs) {
            super(commands, inputs);
            this.scratch = scratch;
            GlStateTracker.invalidateEncoderProgramCache();
            pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "flywheel:far_bake",
                    scratch.colorView, Optional.empty(), scratch.depthView, OptionalDouble.empty());
            Minecraft mc = Minecraft.getInstance();
            GpuSampler lightOverlaySampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f()));
            pass.setVertexBuffer(0, inputs.meshes().vertexBuffer().slice());
            inputs.meshes().bindExtras(pass);
            pass.setIndexBuffer(inputs.meshes().indexBuffer(), IndexType.INT);
            pass.setUniform("Sampler1", mc.gameRenderer.overlayTexture().getTextureView(), lightOverlaySampler);
            pass.setUniform("Sampler2", mc.gameRenderer.lightmap(), lightOverlaySampler);
            pass.setUniform("_FlwRenderOrigin", inputs.renderOrigin());
            int mask = 0;
            for (int i = 0; i < CAPABILITIES.length; i++) {
                if (GL11C.glIsEnabled(CAPABILITIES[i])) mask |= 1 << i;
                GL11C.glEnable(CAPABILITIES[i]);
            }
            enabled = mask;
        }

        @Override
        public void pipeline(Pipeline pipeline) {
            bindRows(true);
            var info = ((GlPipeline) pipeline).info();
            if (info != lastPipeline) {
                lastPipeline = info;
                pass.setRenderPipeline(info);
                prime = true;
            }
        }

        @Override
        public void texture(Material material) {
            GpuSampler sampler = MaterialSamplers.get(material);
            if (!material.texture().equals(lastTexture) || sampler != lastSampler) {
                lastTexture = material.texture();
                lastSampler = sampler;
                pass.setUniform("Sampler0", Minecraft.getInstance().getTextureManager().getTexture(lastTexture)
                                                     .getTextureView(), sampler);
                prime = true;
            }
        }

        @Override
        public void submit(int start, int end, GpuBufferSlice instanceDraw, IntFunction<GpuBufferSlice> embedDraw) {
            if (prime) {
                pass.drawIndexed(0, 0, 0, 0, 0);
                prime = false;
            }
            try (var _ = FarMrt.attach(id(scratch.normal), 0, id(scratch.material))) {
                submitRaw(start, end, instanceDraw, embedDraw.apply(start));
            }
        }

        @Override
        public void close() {
            for (int i = 0; i < CAPABILITIES.length; i++) {
                if ((enabled & (1 << i)) == 0) {
                    GL11C.glDisable(CAPABILITIES[i]);
                }
            }
            pass.close();
        }
    }

    private final class GlCapturePass extends GlRowPass implements CapturePass {
        private final FarGlState saved;

        GlCapturePass(GlScratch scratch, FarBuffer commands, RowInputs inputs) {
            super(commands, inputs);
            GlStateTracker.invalidateEncoderProgramCache();
            saved = FarGlState.capture();
            // The scratch framebuffer provides dimensions only; capture writes storage, never its attachments.
            if (rawFramebuffer == 0) rawFramebuffer = GL45C.glCreateFramebuffers();
            GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_DEPTH_ATTACHMENT, 0, 0);
            GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_STENCIL_ATTACHMENT, 0, 0);
            GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_COLOR_ATTACHMENT0, id(scratch.color), 0);
            for (int attachment = 1; attachment < 4; attachment++)
                GL45C.glNamedFramebufferTexture(rawFramebuffer, GL30C.GL_COLOR_ATTACHMENT0 + attachment, 0, 0);
            GL45C.glNamedFramebufferDrawBuffer(rawFramebuffer, GL30C.GL_COLOR_ATTACHMENT0);
            GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, rawFramebuffer);
            GlStateManager._viewport(0, 0, scratch.size, scratch.size);
            GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
            for (int i = 0; i < 4; i++) GL11C.glEnable(GL30C.GL_CLIP_DISTANCE0 + i);
        }

        @Override
        public void pipeline(Pipeline pipeline) {
            rawRows(pipeline);
        }

        @Override
        public void window(int capacity, float density, int[] extent) {
            int program = draw.program();
            GL41C.glProgramUniform1ui(program, draw.uniformLocation("_flw_farLayerNodeCapacity"), capacity);
            GL41C.glProgramUniform1f(program, draw.uniformLocation("_flw_farLayerDensity"), density);
            GL41C.glProgramUniform3f(program, draw.uniformLocation("_flw_farLayerExtent"), extent[0], extent[1],
                    extent[2]);
        }

        @Override
        public void submit(int start, int end, GpuBufferSlice instanceDraw, IntFunction<GpuBufferSlice> embedDraw) {
            submitRaw(start, end, instanceDraw, embedDraw.apply(start));
        }

        @Override
        public void close() {
            saved.close();
        }
    }

    private record GlImage(int id, GpuFormat format, boolean layered) implements Image {
    }

    record GlPipeline(RenderPipeline info) implements Pipeline {
        @Override
        public ProgramGeneration generation() {
            return PipelineVersions.generation(info);
        }
    }

    private static final class GlAtlas implements Atlas {
        private final GpuFormat[] formats;
        private final int size;
        private final int levels;
        private final GlImage[] planes;

        GlAtlas(GpuFormat[] formats, int size, int levels) {
            this.formats = formats;
            this.size = size;
            this.levels = levels;
            planes = new GlImage[formats.length];
            // Name 0 until the first growth: binding an empty atlas unbinds its units.
            for (int i = 0; i < formats.length; i++) planes[i] = new GlImage(0, formats[i], true);
        }

        int id(int plane) {
            return planes[plane].id();
        }

        @Override
        public void grow(int layers, int kept) {
            var next = new GlImage[formats.length];
            for (int i = 0; i < formats.length; i++) next[i] = new GlImage(texture(formats[i], layers), formats[i], true);
            if (kept > 0) {
                for (int level = 0; level < levels; level++) {
                    int levelSize = size >> level;
                    for (int i = 0; i < formats.length; i++) {
                        GL43C.glCopyImageSubData(planes[i].id(), GL30C.GL_TEXTURE_2D_ARRAY, level, 0, 0, 0,
                                next[i].id(), GL30C.GL_TEXTURE_2D_ARRAY, level, 0, 0, 0, levelSize, levelSize, kept);
                    }
                }
                delete();
            }
            System.arraycopy(next, 0, planes, 0, planes.length);
        }

        private int texture(GpuFormat format, int layers) {
            int texture = GL45C.glCreateTextures(GL30C.GL_TEXTURE_2D_ARRAY);
            GL45C.glTextureStorage3D(texture, levels, GlConst.toGlInternalId(format), size, size, layers);
            boolean integer = format == GpuFormat.RGBA32_UINT || format == GpuFormat.R32_UINT;
            GL45C.glTextureParameteri(texture, GL11C.GL_TEXTURE_MIN_FILTER,
                    integer ? GL11C.GL_NEAREST_MIPMAP_NEAREST : GL11C.GL_LINEAR_MIPMAP_NEAREST);
            GL45C.glTextureParameteri(texture, GL11C.GL_TEXTURE_MAG_FILTER, integer ? GL11C.GL_NEAREST : GL11C.GL_LINEAR);
            GL45C.glTextureParameteri(texture, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
            GL45C.glTextureParameteri(texture, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
            GL45C.glTextureParameteri(texture, GL12C.GL_TEXTURE_MAX_LEVEL, levels - 1);
            return texture;
        }

        @Override
        public Image plane(int index) {
            return planes[index];
        }

        @Override
        public void delete() {
            for (var plane : planes) GL11C.glDeleteTextures(plane.id());
        }
    }

    private static final class GlScratch implements Scratch {
        private final int size;
        private final GpuTexture color;
        private final GpuTexture depth;
        private final GpuTexture normal;
        private final GpuTexture material;
        private final GpuTextureView colorView;
        private final GpuTextureView depthView;

        GlScratch(int size) {
            this.size = size;
            var device = RenderSystem.getDevice();
            int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST;
            color = device.createTexture("flywheel:far_bake_color", usage, GpuFormat.RGBA8_UNORM, size, size, 1, 1);
            depth = device.createTexture("flywheel:far_bake_depth", usage, GpuFormat.D32_FLOAT, size, size, 1, 1);
            normal = device.createTexture("flywheel:far_bake_normal", usage, GpuFormat.RGBA8_UNORM, size, size, 1, 1);
            material = device.createTexture("flywheel:far_bake_material", usage, GpuFormat.RGBA32_UINT, size, size,
                    1, 1);
            colorView = device.createTextureView(color);
            depthView = device.createTextureView(depth);
        }

        @Override
        public Image color() {
            return new GlImage(id(color), GpuFormat.RGBA8_UNORM, false);
        }

        @Override
        public Image depth() {
            return new GlImage(id(depth), GpuFormat.D32_FLOAT, false);
        }

        @Override
        public Image normal() {
            return new GlImage(id(normal), GpuFormat.RGBA8_UNORM, false);
        }

        @Override
        public Image material() {
            return new GlImage(id(material), GpuFormat.RGBA32_UINT, false);
        }

        @Override
        public void clear() {
            RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(color, new Vector4f(0), depth,
                    0.0);
        }

        @Override
        public void delete() {
            colorView.close();
            depthView.close();
            color.close();
            depth.close();
            normal.close();
            material.close();
        }
    }
}
