package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendDebugFlags;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkImage;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry.SortedBlock;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.Arrays;

import static dev.engine_room.flywheel.backend.vk.VkCmd.*;

/**
 * {@link SortedLayer} on Vulkan: its passes are dynamic rendering between the inserts and the resolve.
 */
public final class VkSortedLayer extends SortedLayer {
    private static final int ATTACHMENT_STAGES = VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    private static final int ATTACHMENT_WRITES = VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

    private final VkIndirectDrawManager m;
    private @Nullable VkBuffer indices;
    private @Nullable VkBuffer list;
    private @Nullable VkBuffer batchBuffer;
    private @Nullable VkBuffer tileBuffer;
    private @Nullable VkImage tiles;
    // This frame's.
    private int flags;
    private boolean blends;
    private boolean front;

    VkSortedLayer(VkIndirectDrawManager manager) {
        m = manager;
    }

    /** Whether the device can write all of a block's targets in one pass and blend each. */
    static boolean supported() {
        if (VkCaps.MAX_COLOR_ATTACHMENTS < MAX_TARGETS) return false;
        int blended = VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT;
        for (int target : targets(LAYERS | ADDITIVE)) {
            if (!VkCaps.supportsFormat(VulkanConst.toVk(format(target)), blended)) return false;
        }
        return true;
    }

    /**
     * {@link GlSortedLayer#request} on Vulkan.
     */
    public static void request(VkPrograms programs, SortedBlock block, OitInsertMode mode, int layers) {
        if (!supported()) return;
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        var uber = programs.uber();
        int flags = ACTIVE | layers;
        uber.mlabProducerPipeline(mode, block.material(), false, smoothness, flags);
        uber.mlabProducerPipeline(mode, block.material(), false, smoothness, flags | ADDITIVE);
        programs.oit().sortedResolvePipeline(mode, false, flags);
        programs.oit().sortedResolvePipeline(mode, true, flags);
        programs.sortedMergePipeline(block.type());
        programs.sortedBatchesPipeline();
        for (Material additive : block.additive()) {
            uber.additiveRangePipeline(additive, false, smoothness);
            uber.mlabProducerPipeline(mode, additive, false, smoothness, ACTIVE);
            // Where the block brings an A-buffer in place of the wavelets.
            uber.mlabProducerPipeline(mode, additive, false, smoothness);
        }
    }

    /** Before a chain's first producer: the blocks are inserted unless {@link #begin} says otherwise. */
    void reset() {
        blends = false;
        front = false;
    }

    /**
     * Once per frame, before any producer: whether the frame's blocks blend and the producers leave them out. Until
     * their programs are built they are inserted. {@code otherEmission}: producers besides the engine's instances may
     * emit.
     */
    boolean begin(OitInsertMode mode, boolean layers, boolean additive, boolean otherEmission) {
        if (BackendDebugFlags.INSERT_SORTED_BLOCKS) return false;
        boolean slices = additive && m.additiveSlicesReady(mode);
        flags = ACTIVE | (layers ? LAYERS : 0) | (slices ? ADDITIVE : 0);
        // Built ahead of the next change of the frame's additive draws.
        m.sortedProducerReady(mode, flags ^ ADDITIVE);
        var oit = m.programs.oit();
        blends = m.sortedProducerReady(mode, flags) & m.sortedMergePipeline() != null
                & m.programs.sortedBatchesPipeline() != null
                & oit.sortedResolvePipeline(mode, false, resolveFlags()) != null
                & oit.sortedResolvePipeline(mode, true, resolveFlags()) != null;
        front = blends && (otherEmission || additive && !slices);
        return blends;
    }

    /** Whether the frame's blocks blend instead of being inserted. */
    boolean blends() {
        return blends;
    }

    /** Whether the engine's additive draws read the block's transmittance at their own depth. */
    boolean slices() {
        return blends && (flags & ADDITIVE) != 0;
    }

    /** Whether other emission takes the block for one layer, past the insert's counts or list heads. */
    boolean front() {
        return front;
    }

    /** The resolve's key. */
    int resolveFlags() {
        return flags & ~ADDITIVE;
    }

    /**
     * {@code layers}: writes the Fabulous layer samplers.
     */
    void draw(VkOitRenderer.ChainInputs in, OitInsertMode mode, VkMlabBuffers mlab, Runnable layers) {
        prepare(in.width(), in.height(), flags);
        VkCommandBuffer cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, "flywheel:vk/oit/sorted");
        // Everything before, the inserts included.
        memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
        if (slices()) {
            begin(cmd, in, true, RANGE);
            m.drawOitProducerGeometry(cmd, OitMode.DEPTH_RANGE, in.frame(), false, true);
            KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
            attachmentsToRead(cmd);
        }
        openTiles(cmd);
        int batches = listInstances(cmd, in);
        Runnable reads = () -> {
            mlab.bind(m.writer);
            if ((flags & LAYERS) != 0) layers.run();
            bindReads(in, producerReads(flags, false));
        };
        VkContext.pushLabel(cmd, "flywheel:vk/oit/sorted/blend");
        for (int batch = 0; batch < batches; batch++) {
            if (batch != 0) drop(cmd, in, batch, batches);
            begin(cmd, in, batch == 0, targets(flags));
            m.drawSorted(mode, cmd, in.frame(), flags, indices, batchBuffer, batch, reads);
            KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
            attachmentsToRead(cmd);
        }
        VkContext.popLabel(cmd);
        if (front) storeFront(cmd, in, mlab.buf24());
        publish(cmd, ATTACHMENT_STAGES, ATTACHMENT_WRITES);
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
    }

    private void begin(VkCommandBuffer cmd, VkOitRenderer.ChainInputs in, boolean clear, int... targets) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRenderingInfo rendering = VkRenderingInfo.calloc(stack).sType$Default();
            rendering.renderArea().extent().set(width, height);
            rendering.layerCount(1);
            var colors = VkRenderingAttachmentInfo.calloc(targets.length, stack);
            for (int i = 0; i < targets.length; i++) {
                int target = targets[i];
                var color = colors.get(i).sType$Default().imageView(VkContext.imageView(view(target)))
                                  .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                                  .loadOp(clear ? VK10.VK_ATTACHMENT_LOAD_OP_CLEAR : VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                                  .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
                for (int channel = 0; clear && channel < 4; channel++) {
                    color.clearValue().color().float32(channel, target == RANGE ? -in.far() : cleared(target, channel));
                }
            }
            rendering.pColorAttachments(colors);
            VkContext.attachDepth(stack, rendering, in.depthView());
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }
        setViewportScissor(cmd, width, height);
        VK10.vkCmdBindIndexBuffer(cmd, in.indexVk(), 0L, VK10.VK_INDEX_TYPE_UINT32);
        bindVertexBuffer(cmd, in.vertexVk());
    }

    // Every tile lets something through before the first batch.
    private void openTiles(VkCommandBuffer cmd) {
        if (tiles == null) {
            tiles = new VkImage(cmd, VK10.VK_FORMAT_R32_SFLOAT, tilesWide(), tilesHigh(), 1, 1,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, false);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var range = VkImageSubresourceRange.calloc(stack).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1)
                                               .layerCount(1);
            VK10.vkCmdClearColorImage(cmd, tiles.image(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VkClearColorValue.calloc(stack).float32(stack.floats(1, 1, 1, 1)), range);
        }
        memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
    }

    // Merges the blocks and splits their draw; how many batches there are.
    private int listInstances(VkCommandBuffer cmd, VkOitRenderer.ChainInputs in) {
        int[] slots = m.sortedBlocks.slots();
        int capacity = Arrays.stream(slots).sum();
        int indirect = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
        indices = sized(indices, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, indexBytes(capacity));
        list = sized(list, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, LIST_BYTES);
        batchBuffer = sized(batchBuffer, indirect, BATCH_BYTES);
        tileBuffer = sized(tileBuffer, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                (long) tilesWide() * tilesHigh() * Integer.BYTES);
        VkContext.pushLabel(cmd, "flywheel:vk/oit/sorted/merge");
        VkComputePipeline pipeline = m.sortedMergePipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        m.writeSortedMerge(pipeline.layout());
        m.writer.storage(5, indices).storage(6, list);
        m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        int[] draws = m.sortedBlocks.blocks().stream().mapToInt(VkIndirectDrawManager.UberDraw::start).toArray();
        merge(draws, slots, (phase, nextDraw, round, invocations) -> {
            push(cmd, pipeline, phase, draws[0], nextDraw, capacity, round, width, height);
            VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(invocations, MERGE_GROUP), 1, 1);
            computeToRead(cmd);
        });
        int batches = batches(capacity);
        VkComputePipeline batching = bindBatching(cmd, in, list);
        push(cmd, batching, SPLIT, 0, batches, tilesWide());
        VK10.vkCmdDispatch(cmd, 1, 1, 1);
        computeToRead(cmd);
        VkContext.popLabel(cmd);
        return batches;
    }

    private static VkBuffer sized(@Nullable VkBuffer buffer, int usage, long bytes) {
        if (buffer == null) return new VkBuffer(usage, bytes, true);
        buffer.ensureCapacityDiscard(bytes);
        return buffer;
    }

    // Takes the instances out of a batch that the ones before cover.
    private void drop(VkCommandBuffer cmd, VkOitRenderer.ChainInputs in, int batch, int batches) {
        VkComputePipeline pipeline = bindBatching(cmd, in, list);
        for (int phase = 0; phase < DROP_PHASES; phase++) {
            push(cmd, pipeline, OPEN_TILES + phase, batch, batches, tilesWide());
            VK10.vkCmdDispatchIndirect(cmd, batchBuffer.vkBuffer(), groups(batch, phase));
            computeToRead(cmd);
        }
    }

    private void storeFront(VkCommandBuffer cmd, VkOitRenderer.ChainInputs in, VkBuffer counts) {
        VkComputePipeline pipeline = bindBatching(cmd, in, counts);
        push(cmd, pipeline, FRONT, 0, 0, 0);
        VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(width, FRONT_GROUP), Mth.positiveCeilDiv(height, FRONT_GROUP), 1);
        computeToRead(cmd);
    }

    // counts: where the last phase stores the front, any buffer for the others.
    private VkComputePipeline bindBatching(VkCommandBuffer cmd, VkOitRenderer.ChainInputs in, VkBuffer counts) {
        VkComputePipeline pipeline = m.programs.sortedBatchesPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        m.writer.image(0, tiles.view()).storage(16, indices).storage(17, batchBuffer).storage(18, tileBuffer)
                .storage(19, list).storage(20, counts);
        bindReads(in, COLOR, NEAREST);
        m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        return pipeline;
    }

    private static void push(VkCommandBuffer cmd, VkComputePipeline pipeline, int... values) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    stack.ints(values));
        }
    }

    private static void computeToRead(VkCommandBuffer cmd) {
        memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        | VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                        | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT
                        | VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
    }

    // After a pass: what reads its targets, and the next pass on them and on the depth it stored.
    private static void attachmentsToRead(VkCommandBuffer cmd) {
        memoryBarrier(cmd, ATTACHMENT_STAGES,
                VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        | VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | ATTACHMENT_STAGES,
                ATTACHMENT_WRITES, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                        | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | ATTACHMENT_WRITES);
    }

    /**
     * What an additive draw reads that knows the block's {@link #slices}.
     */
    void bindEmissionReads(VkOitRenderer.ChainInputs in) {
        bindReads(in, producerReads(flags, true));
    }

    void bindResolveReads(VkOitRenderer.ChainInputs in) {
        bindReads(in, targets(resolveFlags()));
    }

    private void bindReads(VkOitRenderer.ChainInputs in, int... targets) {
        for (int target : targets) {
            m.writer.sampler(VkShaderTransform.SORTED_TEXTURE + target,
                    target == TILES ? tiles.view() : VkContext.imageView(view(target)), in.frame().oitSampler());
        }
    }

    @Override
    void releaseTargets() {
        super.releaseTargets();
        if (tiles != null) tiles.delete();
        tiles = null;
    }

    @Override
    void release() {
        reset();
        if (!allocated()) return;
        releaseTargets();
        for (var buffer : new VkBuffer[]{indices, list, batchBuffer, tileBuffer}) if (buffer != null) buffer.delete();
        indices = list = batchBuffer = tileBuffer = null;
    }
}
