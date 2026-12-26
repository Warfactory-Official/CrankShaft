package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.BackendDebugFlags;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
#if MC < 26.4
import dev.engine_room.flywheel.backend.compile.OitMode;
#endif
import dev.engine_room.flywheel.backend.engine.OitFrame;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry.SortedBlock;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.*;

import java.util.Arrays;
import java.util.OptionalDouble;
import java.util.function.Consumer;

/**
 * {@link SortedLayer} on OpenGL.
 */
public final class GlSortedLayer extends SortedLayer {
    static final boolean SUPPORTED = GlCompat.CAPABILITIES.GL_ARB_draw_buffers_blend
            && GlCompat.CAPABILITIES.GL_ARB_clear_texture;
    // sorted_batches.comp's.
    private static final int MERGED_BINDING = 16;
    private static final int BATCH_BINDING = 17;
    private static final int TILE_BINDING = 18;
    private static final int LIST_BINDING = 19;
    private static final int FRONT_BINDING = 20;
    // sorted_textures.glsl's.
    static final int TEXTURE_UNIT = 40;

    private final IndirectDrawManager m;
    private @Nullable ResizableStorageBuffer indices;
    private @Nullable ResizableStorageBuffer list;
    private @Nullable ResizableStorageBuffer batchBuffer;
    private @Nullable ResizableStorageBuffer tileBuffer;
    private int tileTexture;
    // This frame's.
    private int flags;
    private @Nullable RenderPipeline pipeline;
    private boolean front;

    GlSortedLayer(IndirectDrawManager manager) {
        m = manager;
    }

    /**
     * Starts building what blends a registered block, in frames with and without additive draws. {@code mode}: null among
     * wavelet producers; {@code layers}: 0 or {@link #LAYERS}. Outside any render pass.
     */
    public static void request(IndirectPrograms programs, SortedBlock block, @Nullable OitInsertMode mode, int layers) {
        if (!SUPPORTED) return;
        int flags = ACTIVE | layers;
        OitPipelines.uberMlab(block.material(), mode, false, flags, true);
        OitPipelines.uberMlab(block.material(), mode, false, flags | ADDITIVE, true);
        OitPipelines.sortedResolvesReady(mode, flags);
        programs.sortedMergeProgram(block.type());
        programs.sortedBatchesProgram();
        for (Material additive : block.additive()) {
            OitPipelines.additiveRange(additive, false, true);
            if (mode != null) OitPipelines.uberMlab(additive, mode, false, ACTIVE, true);
        }
        #if MC < 26.4
        if (mode != null) return;
        OitPipelines.behindBlock(true);
        try {
            for (Material additive : block.additive()) {
                OitPipelines.uberProducer(additive, OitMode.EVALUATE, false, true);
            }
        } finally {
            OitPipelines.behindBlock(false);
        }
        #endif
    }

    /** Before a frame's first producer: its blocks are inserted unless {@link #begin} says otherwise. */
    void reset() {
        pipeline = null;
    }

    /**
     * Once per frame, before any producer: whether the frame's blocks blend and the producers leave them out. Until
     * their programs are built they are inserted. {@code mode}: null among wavelet producers; {@code otherEmission}:
     * producers besides the engine's instances may emit.
     */
    boolean begin(@Nullable OitInsertMode mode, boolean layers, boolean additive, boolean otherEmission) {
        if (BackendDebugFlags.INSERT_SORTED_BLOCKS) return false;
        boolean slices = additive && m.additiveSlicesReady(mode);
        flags = ACTIVE | (layers ? LAYERS : 0) | (slices ? ADDITIVE : 0);
        // Built ahead of the next change of the frame's additive draws.
        m.sortedPipeline(mode, flags ^ ADDITIVE);
        var producer = m.sortedPipeline(mode, flags);
        boolean ready = producer != null & m.sortedMergeProgram() != null & m.sortedBatchesProgram() != null
                & OitPipelines.sortedResolvesReady(mode, flags & ~ADDITIVE);
        #if MC < 26.4
        // The wavelets' evaluate producers read the block at their own depth or not at all.
        if (mode == null) ready &= m.behindReady() & slices == additive;
        #endif
        if (!ready) return false;
        pipeline = producer;
        front = mode != null && (otherEmission || additive && !slices);
        return true;
    }

    /** Whether the frame's blocks blend instead of being inserted. */
    boolean blends() {
        return pipeline != null;
    }

    /** Whether the engine's additive draws read the block's transmittance at their own depth. */
    boolean slices() {
        return pipeline != null && (flags & ADDITIVE) != 0;
    }

    /** Whether other emission takes the block for one layer, which {@link #storeFront} leaves for it. */
    boolean front() {
        return front;
    }

    /** The resolve's key. */
    int resolveFlags() {
        return blends() ? flags & ~ADDITIVE : 0;
    }

    /**
     * After every other occluding producer. {@code reads} binds what the block's producer reads of them.
     */
    void render(OitFrame frame, GpuTextureView depth, int width, int height, Consumer<RenderPass> reads) {
        prepare(width, height, flags);
        GlCompat.pushDebugGroup("flywheel:gl/oit/sorted");
        if (slices()) {
            try (RenderPass pass = open(frame, depth, RANGE)) {
                float far = -FrameUniforms.getDepthFar();
                clear(glId(RANGE), GL11C.GL_RGBA, far, far, 0, 0);
                m.submitAdditiveRange(pass, frame);
            }
        }
        int batches = listInstances();
        GlCompat.pushDebugGroup("flywheel:gl/oit/sorted/blend");
        try (RenderPass pass = open(frame, depth, targets(flags))) {
            clearTargets();
            pass.setUniform("Sampler1", frame.overlayView(), frame.loSampler());
            pass.setUniform("Sampler2", frame.lightmapView(), frame.loSampler());
            reads.accept(pass);
            bindReads();
            m.bindSorted(pass, pipeline, frame);
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BufferBindings.DRAW_INSTANCE_INDEX, indices.handle());
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BufferBindings.DRAW, batchBuffer.handle());
            GlBufferType.DRAW_INDIRECT_BUFFER.bind(batchBuffer.handle());
            draw(batches);
        } finally {
            GlCompat.popDebugGroup();
            GlCompat.popDebugGroup();
        }
    }

    private RenderPass open(OitFrame frame, GpuTextureView depth, int... targets) {
        var builder = RenderPassOps.builder(() -> "flywheel:oit/sorted");
        for (int target : targets) builder.withColorAttachment(view(target));
        RenderPassDescriptor descriptor = builder.withDepthAttachment(depth, OptionalDouble.empty())
                                                 .withRenderArea(new RenderPass.RenderArea(0, 0, width, height))
                                                 .build();
        RenderPass pass = frame.encoder().createRenderPass(descriptor);
        RenderSystem.bindDefaultUniforms(pass);
        pass.setUniform("DynamicTransforms", frame.dynamicTransforms());
        pass.setVertexBuffer(0, frame.vertexBuffer().slice());
        pass.setIndexBuffer(frame.indexBuffer(), IndexType.INT);
        return pass;
    }

    // Inside the block's open pass.
    private void clearTargets() {
        for (int target : targets(flags)) {
            clear(glId(target), GL11C.GL_RGBA, cleared(target, 0), cleared(target, 1), cleared(target, 2),
                    cleared(target, 3));
        }
        if (tileTexture == 0) {
            tileTexture = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
            GL45C.glTextureStorage2D(tileTexture, 1, GL30C.GL_R32F, tilesWide(), tilesHigh());
        }
        // Every tile lets something through before the first batch.
        clear(tileTexture, GL11C.GL_RED, 1);
    }

    // glClearTexImage: Blaze3D's GL backend defers the clears of attachments past the first. Only once attached: on
    // NVIDIA the first attachment of a block's targets takes 66 ms at 4K if they were cleared before, 5 ms if not.
    private static void clear(int texture, int format, float... value) {
        GL44C.glClearTexImage(texture, 0, format, GL11C.GL_FLOAT, value);
    }

    // Merges the blocks and splits their draw; how many batches there are.
    private int listInstances() {
        int[] slots = m.sortedBlocks.slots();
        int capacity = Arrays.stream(slots).sum();
        indices = sized(indices, indexBytes(capacity));
        list = sized(list, LIST_BYTES);
        batchBuffer = sized(batchBuffer, BATCH_BYTES);
        tileBuffer = sized(tileBuffer, (long) tilesWide() * tilesHigh() * Integer.BYTES);
        GlCompat.pushDebugGroup("flywheel:gl/oit/sorted/merge");
        m.bindForSortedMerge();
        GlProgram program = m.sortedMergeProgram();
        program.bind();
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, indices.handle());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, list.handle());
        int[] draws = m.sortedBlocks.blocks().stream().mapToInt(IndirectDrawManager.UberDraw::start).toArray();
        program.setUInt("_flw_firstDraw", draws[0]);
        program.setUInt("_flw_mergeCapacity", capacity);
        program.setUInt("_flw_mergeWidth", width);
        program.setUInt("_flw_mergeHeight", height);
        merge(draws, slots, (phase, nextDraw, round, invocations) -> {
            program.setUInt("_flw_mergePhase", phase);
            program.setUInt("_flw_nextDraw", nextDraw);
            program.setUInt("_flw_mergeRound", round);
            GL43C.glDispatchCompute(Mth.positiveCeilDiv(invocations, MERGE_GROUP), 1, 1);
            GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        });
        int batches = batches(capacity);
        GlProgram batching = m.sortedBatchesProgram();
        batching.bind();
        batching.setUInt("_flw_batchPhase", SPLIT);
        batching.setUInt("_flw_batchCount", batches);
        batching.setUInt("_flw_tileStride", tilesWide());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, MERGED_BINDING, indices.handle());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BATCH_BINDING, batchBuffer.handle());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, TILE_BINDING, tileBuffer.handle());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, LIST_BINDING, list.handle());
        GL43C.glDispatchCompute(1, 1, 1);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT | GL42C.GL_COMMAND_BARRIER_BIT);
        IndirectDrawManager.invalidateEncoderProgramCache();
        GlCompat.popDebugGroup();
        return batches;
    }

    private static ResizableStorageBuffer sized(@Nullable ResizableStorageBuffer buffer, long bytes) {
        if (buffer == null) buffer = new ResizableStorageBuffer();
        if (buffer.capacity() < bytes) buffer.ensureCapacity(bytes);
        return buffer;
    }

    // Inside the block's open pass, its pipeline applied.
    private void draw(int batches) {
        blend(targets(flags).length);
        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, batchBuffer.handle());
        GL42C.glBindImageTexture(0, tileTexture, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
        int program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        for (int batch = 0; batch < batches; batch++) {
            if (batch != 0) {
                drop(batch);
                GL20C.glUseProgram(program);
            }
            m.drawSorted(batch);
        }
        unblend();
    }

    // Takes the instances out of a batch that the ones before cover.
    private void drop(int batch) {
        GL45C.glTextureBarrier();
        GlProgram program = m.sortedBatchesProgram();
        // Past the tracked binding, which stays the encoder's: it would skip every bind after the first.
        GL20C.glUseProgram(program.handle());
        program.setUInt("_flw_batch", batch);
        for (int phase = 0; phase < DROP_PHASES; phase++) {
            program.setUInt("_flw_batchPhase", OPEN_TILES + phase);
            GL43C.glDispatchComputeIndirect(groups(batch, phase));
            GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT | (phase < DROP_PHASES - 1 ? 0
                    : GL42C.GL_COMMAND_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT));
        }
    }

    // Blaze3D's GL backend sets one blend function for every attachment.
    private static void blend(int targets) {
        ARBDrawBuffersBlend.glBlendFuncSeparateiARB(0, GL11C.GL_DST_ALPHA, GL11C.GL_ONE, GL11C.GL_ZERO,
                GL11C.GL_ONE_MINUS_SRC_ALPHA);
        ARBDrawBuffersBlend.glBlendEquationiARB(0, GL14C.GL_FUNC_ADD);
        ARBDrawBuffersBlend.glBlendFunciARB(1, GL11C.GL_ONE, GL11C.GL_ONE);
        ARBDrawBuffersBlend.glBlendEquationiARB(1, GL14C.GL_MAX);
        for (int i = 2; i < targets; i++) {
            ARBDrawBuffersBlend.glBlendFunciARB(i, GL11C.GL_ZERO, GL11C.GL_SRC_COLOR);
            ARBDrawBuffersBlend.glBlendEquationiARB(i, GL14C.GL_FUNC_ADD);
        }
    }

    private static void unblend() {
        #if MC >= 26.3
        var blend = GlStateManager.BLEND;
        #else
        var blend = GlStateManager.BLEND[0];
        #endif
        GL14C.glBlendFuncSeparate(blend.srcRgb, blend.dstRgb, blend.srcAlpha, blend.dstAlpha);
        GL20C.glBlendEquationSeparate(blend.modeRgb, blend.modeAlpha);
    }

    /**
     * For what emits after the block, where {@link #front}. {@code counts}: the insert's counts or list heads.
     */
    void storeFront(int counts) {
        GlProgram program = m.sortedBatchesProgram();
        program.bind();
        program.setUInt("_flw_batchPhase", FRONT);
        bindReads();
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, FRONT_BINDING, counts);
        GL43C.glDispatchCompute(Mth.positiveCeilDiv(width, FRONT_GROUP), Mth.positiveCeilDiv(height, FRONT_GROUP), 1);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        IndirectDrawManager.invalidateEncoderProgramCache();
    }

    /**
     * What the producer, the resolve and the additive draws read of the targets.
     */
    void bindReads() {
        for (int target : targets(flags)) texture(target, glId(target));
        if (slices()) texture(RANGE, glId(RANGE));
        texture(TILES, tileTexture);
    }

    private static void texture(int target, int texture) {
        GL45C.glBindTextureUnit(TEXTURE_UNIT + target, texture);
        GL33C.glBindSampler(TEXTURE_UNIT + target,
                ((GlSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)).getId());
    }

    private int glId(int target) {
        return ((GlTexture) texture(target)).glId();
    }

    @Override
    void releaseTargets() {
        super.releaseTargets();
        if (tileTexture != 0) GL11C.glDeleteTextures(tileTexture);
        tileTexture = 0;
    }

    @Override
    void release() {
        reset();
        if (!allocated()) return;
        releaseTargets();
        for (var buffer : new ResizableStorageBuffer[]{indices, list, batchBuffer, tileBuffer}) {
            if (buffer != null) buffer.delete();
        }
        indices = list = batchBuffer = tileBuffer = null;
    }
}
