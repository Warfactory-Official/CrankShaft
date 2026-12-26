package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.VkFarPipelines;
import dev.engine_room.flywheel.backend.compile.VkFarPrograms;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkImage;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.buffer.VkBufferView;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkClearDepthStencilValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * The Vulkan far device: raw commands in Minecraft's command stream, kernels from {@link VkFarPrograms} and rows
 * from {@link VkFarPipelines} drawn in engine-owned dynamic rendering. Buffer writes are staged and recorded in program
 * order before the next GPU command, and every GPU command waits for the work before it. GPU commands record only
 * outside Mojang render passes; binding numbers are mapped as {@link VkShaderTransform#toVulkanFar} maps them.
 */
final class VkFarGpu implements FarGpu {
    private static final int DRAW_BYTES = 48;
    private static final int DRAW_ARRAYS_BYTES = 16;
    private static final long STAGING_CHUNK = 1L << 20;
    private static final int UNIT_ATLAS_COLOR = 13;
    private static final int UNIT_ATLAS_AUX = 14;
    private static final int UNIT_ATLAS_NORMAL = 15;
    private static final int UNIT_ATLAS_MATERIAL = 16;
    private static final int BUFFER_USAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
            | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
            | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
            | VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
    private static final int STAGES = VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
            | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            | VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
            | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
            | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
    private static final int WRITES = VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
    private static final int ACCESSES = WRITES | VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT
            | VK10.VK_ACCESS_INDEX_READ_BIT | VK10.VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
            | VK10.VK_ACCESS_UNIFORM_READ_BIT | VK10.VK_ACCESS_SHADER_READ_BIT
            | VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
            | VK10.VK_ACCESS_TRANSFER_READ_BIT;
    private static final Scope NO_STATE = () -> {
    };

    private final VkPrograms programs;
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkGraphicsPipeline.MaterialState materialState = new VkGraphicsPipeline.MaterialState();
    // Vulkan binding -> VkFarBuffer (storage, uniform), GpuBufferSlice (uniform), StorageImage, VkFarImage (sampled).
    private final Map<Integer, Object> table = new HashMap<>();
    private final Map<FarKernel, int[]> pushValues = new EnumMap<>(FarKernel.class);
    // Host copies of kernel parameter blocks, written into a uniform slice at each dispatch.
    private final Map<FarKernel, ByteBuffer> parameterValues = new EnumMap<>(FarKernel.class);
    private final VkUniformRing uniforms = new VkUniformRing();
    private final List<Copy> pending = new ArrayList<>();
    private final List<VkBuffer> retired = new ArrayList<>();
    private final ArrayDeque<Chunk> freeChunks = new ArrayDeque<>();
    private final List<Chunk> filling = new ArrayList<>();
    private final ArrayDeque<Chunk> inFlight = new ArrayDeque<>();
    private final VkFarBuffer frame = new VkFarBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
    private final VkFarBuffer empty = new VkFarBuffer(0);
    private final long linearSampler;
    private final long nearestSampler;
    private final VkFarPrograms.Kernel apply;
    private final Scope hostWork = () -> dirty = true;
    private @Nullable VkImage emptyImage;
    private @Nullable VkRowPass active;
    private int labels;
    // GPU work or transfers recorded since the last barrier.
    private boolean dirty;

    VkFarGpu() {
        programs = VkPrograms.get();
        programs.acquire();
        apply = new VkFarPrograms.Kernel(programs.applyPipeline(),
                Map.of(3, VkDescriptorLayout.TYPE_STORAGE_BUFFER, 4, VkDescriptorLayout.TYPE_STORAGE_BUFFER),
                List.of("_flw_drawCount"));
        frame.ensure(Uniforms.VK_BYTES);
        empty.ensure(256);
        linearSampler = sampler(VK10.VK_FILTER_LINEAR);
        nearestSampler = sampler(VK10.VK_FILTER_NEAREST);
    }

    /**
     * The Vulkan buffer of one of this device's buffers.
     */
    static long vkBuffer(Buffer buffer) {
        return ((VkFarBuffer) buffer).vk();
    }

    // Fails closed: layered capture stores from fragments and reads gl_PrimitiveID there, and has no quad-only path.
    static boolean supported() {
        return VkPrograms.get() != null && VkCaps.FRAGMENT_STORES_AND_ATOMICS_NEGOTIATED
                && VkCaps.GEOMETRY_SHADER_NEGOTIATED;
    }

    @Override
    public boolean bindless() {
        return VkPrograms.bindlessTexturesEnabled();
    }

    @Override
    public long maxStorageBlock() {
        return VkCaps.MAX_STORAGE_BUFFER_RANGE;
    }

    @Override
    public int computeGroups(int invocations) {
        return (invocations + VkCaps.SUBGROUP_SIZE - 1) / VkCaps.SUBGROUP_SIZE;
    }

    @Override
    public Buffer buffer() {
        return new VkFarBuffer(0);
    }

    @Override
    public Buffer uniformBuffer() {
        return new VkFarBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
    }

    @Override
    public Readback readback() {
        return new VkFarReadback();
    }

    @Override
    public Atlas atlas(GpuFormat[] formats, int size, int levels) {
        return new VkAtlas(formats, size, levels);
    }

    @Override
    public Scratch scratch(int size) {
        return new VkScratch(size);
    }

    @Override
    public InstanceTypeIds.@Nullable Snapshot preparePrograms() {
        return programs.far().prepare();
    }

    @Override
    public boolean prepareLayerPrograms() {
        return programs.far().prepareLayers();
    }

    @Override
    public Pipeline @Nullable [] rowPipelines(Material material, boolean surface) {
        var rows = programs.farPipelines().rows(material, BackendConfig.INSTANCE.lightSmoothness(), surface);
        if (rows == null) return null;
        return new Pipeline[]{new VkPipeline(rows.stage(0), rows.generation(), material),
                new VkPipeline(rows.stage(1), rows.generation(), material)};
    }

    @Override
    public @Nullable Pipeline capturePipeline(Material material) {
        var capture = programs.farPipelines().capture(material, BackendConfig.INSTANCE.lightSmoothness());
        return capture == null ? null : new VkPipeline(capture.stage(0), capture.generation(), null);
    }

    @Override
    public @Nullable Pipeline impostorPipeline(boolean surface) {
        var impostor = programs.farPipelines().impostor(surface);
        return impostor == null ? null : new VkPipeline(impostor, ProgramGeneration.UNBOUNDED, null);
    }

    @Override
    public void prunePipelines() {
    }

    @Override
    public void preparePipeline(Pipeline pipeline) {
    }

    @Override
    public void frameUniforms(RenderContext frame, Matrix4fc projection) {
        long view = FrameUniforms.writeView(frame, projection);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long blocks = stack.nmalloc(Uniforms.VK_BYTES);
            Uniforms.write(blocks);
            MemoryUtil.memCopy(view, blocks, FrameUniforms.size());
            this.frame.write(0, blocks, Uniforms.VK_BYTES);
        }
    }

    @Override
    public void mainFrameUniforms() {
    }

    @Override
    public void refreshBindless() {
        var mc = Minecraft.getInstance();
        var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        VkBindlessTable.refresh(mc.getTextureManager());
        VkBindlessTable.setReserved(VkBindlessTable.SLOT_OVERLAY, mc.gameRenderer.overlayTexture().getTextureView(),
                sampler);
        VkBindlessTable.setReserved(VkBindlessTable.SLOT_LIGHTMAP, mc.gameRenderer.lightmap(), sampler);
    }

    @Override
    public Scope hostScope() {
        // Host work reading far resources waits for every staged write and far command; far work waits for it after.
        endRendering();
        var cmd = VkContext.beginCommands();
        flushWrites(cmd);
        VkCmd.publish(cmd, STAGES, WRITES);
        dirty = false;
        VkContext.submitCommands(cmd);
        return hostWork;
    }

    @Override
    public Scope publicationScope() {
        return NO_STATE;
    }

    @Override
    public void pushLabel(String label) {
        endRendering();
        var cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, label);
        VkContext.submitCommands(cmd);
        labels++;
    }

    @Override
    public void popLabel() {
        endRendering();
        var cmd = VkContext.beginCommands();
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
        labels--;
    }

    @Override
    public void storage(int binding, Buffer buffer) {
        table.put(binding < VkShaderTransform.FAR_SSBO_LOW ? binding : binding + VkShaderTransform.FAR_SSBO_OFFSET,
                buffer);
    }

    @Override
    public void uniform(int binding, Buffer buffer) {
        table.put(uniformBinding(binding), buffer);
    }

    @Override
    public void uniform(int binding, GpuBufferSlice slice) {
        table.put(uniformBinding(binding), slice);
    }

    @Override
    public void image(int unit, Image image, int level, int access) {
        table.put(unit + VkShaderTransform.FAR_IMAGE_BASE, new StorageImage((VkFarImage) image, level));
    }

    @Override
    public void sampled(int unit, Image image) {
        table.put(unit + VkShaderTransform.FAR_SAMPLER_BASE, image);
    }

    @Override
    public void kernelUInt(FarKernel kernel, String name, int value) {
        var built = kernel(kernel);
        if (built.parameters() != null) {
            built.parameters().putInt(parameters(kernel, built), name, value);
            return;
        }
        var names = built.push();
        pushValues.computeIfAbsent(kernel, _ -> new int[names.size()])[names.indexOf(name)] = value;
    }

    @Override
    public void kernelBool(FarKernel kernel, String name, boolean value) {
        kernelUInt(kernel, name, value ? 1 : 0);
    }

    @Override
    public void kernelUVec3(FarKernel kernel, String name, int x, int y, int z) {
        var built = kernel(kernel);
        built.parameters().putInts(parameters(kernel, built), name, x, y, z);
    }

    @Override
    public void dispatch(FarKernel kernel, int groups) {
        if (groups == 0) return;
        var cmd = bindKernel(kernel);
        VK10.vkCmdDispatch(cmd, groups, 1, 1);
        end(cmd);
    }

    @Override
    public void dispatchIndirect(FarKernel kernel, Buffer arguments, long offset) {
        var cmd = bindKernel(kernel);
        VK10.vkCmdDispatchIndirect(cmd, ((VkFarBuffer) arguments).vk(), offset);
        end(cmd);
    }

    @Override
    public void barrier(int barriers) {
        dirty = true;
    }

    @Override
    public TargetPass targets(GpuTextureView color, GpuTextureView depth, @Nullable Surfaces surfaces,
                              Buffer commands, RowInputs inputs) {
        return new VkTargetPass(color, depth, surfaces, (VkFarBuffer) commands, inputs);
    }

    @Override
    public RowPass bake(Scratch scratch, Buffer commands, RowInputs inputs) {
        return new VkBakePass((VkScratch) scratch, (VkFarBuffer) commands, inputs);
    }

    @Override
    public CapturePass capture(Scratch scratch, Buffer commands, RowInputs inputs) {
        return new VkCapturePass((VkScratch) scratch, (VkFarBuffer) commands, inputs);
    }

    @Override
    public void delete() {
        pending.clear();
        retired.forEach(VkBuffer::delete);
        retired.clear();
        for (Chunk chunk : freeChunks) chunk.buffer.delete();
        for (Chunk chunk : inFlight) chunk.buffer.delete();
        for (Chunk chunk : filling) chunk.buffer.delete();
        freeChunks.clear();
        inFlight.clear();
        filling.clear();
        frame.delete();
        empty.delete();
        uniforms.delete();
        if (emptyImage != null) emptyImage.delete();
        long linear = linearSampler;
        long nearest = nearestSampler;
        VkContext.deferDestroy(() -> {
            VK10.vkDestroySampler(VkContext.vkDevice(), linear, null);
            VK10.vkDestroySampler(VkContext.vkDevice(), nearest, null);
        });
        programs.release();
    }

    // _FlwFar is the only uniform block a far device binds by number; row blocks come from their passes.
    private static int uniformBinding(int _) {
        return VkShaderTransform.FAR_UBO;
    }

    private VkFarPrograms.Kernel kernel(FarKernel kernel) {
        var far = programs.far();
        return switch (kernel) {
            case ENTRIES -> far.kernel(VkFarPrograms.Source.ENTRIES);
            case CULL -> far.kernel(VkFarPrograms.Source.CULL);
            case APPLY -> apply;
            case PARTS -> far.kernel(VkFarPrograms.Source.PARTS);
            case BOUNDS -> far.kernel(VkFarPrograms.Source.BOUNDS);
            case BRICKS -> far.kernel(VkFarPrograms.Source.BRICKS);
            case BAKE_FINISH -> far.kernel(VkFarPrograms.Source.BAKE_FINISH);
            case BAKE_MIP -> far.kernel(VkFarPrograms.Source.BAKE_MIP);
            case BAKE_COMPARE -> far.kernel(VkFarPrograms.Source.BAKE_COMPARE);
            case LAYER_SORT -> far.kernel(VkFarPrograms.Source.LAYER_SORT);
            case LAYER_MIP -> far.kernel(VkFarPrograms.Source.LAYER_MIP);
            case LAYER_COPY -> far.kernel(VkFarPrograms.Source.LAYER_COPY);
            case LAYER_COMPARE -> far.kernel(VkFarPrograms.Source.LAYER_COMPARE);
        };
    }

    private VkCommandBuffer bindKernel(FarKernel kernel) {
        var built = kernel(kernel);
        var cmd = begin();
        VkComputePipeline pipeline = built.pipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        for (var declared : built.bindings().entrySet()) {
            int binding = declared.getKey();
            if (binding == VkFarPrograms.PARAMETERS) {
                int size = built.parameters().size();
                var slice = uniforms.allocate(size);
                MemoryUtil.memCopy(parameters(kernel, built), slice.address(), size);
                writer.uniform(binding, slice.buffer(), slice.offset(), slice.size());
                continue;
            }
            if (Uniforms.isBlock(binding)) Uniforms.bind(writer, binding, frame.vk());
            else write(binding, declared.getValue(), table.get(binding));
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        if (!built.push().isEmpty()) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var values = pushValues.computeIfAbsent(kernel, _ -> new int[built.push().size()]);
                VK10.vkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                        stack.ints(values));
            }
        }
        return cmd;
    }

    private long parameters(FarKernel kernel, VkFarPrograms.Kernel built) {
        return MemoryUtil.memAddress(parameterValues.computeIfAbsent(kernel,
                _ -> ByteBuffer.allocateDirect(built.parameters().size()).order(ByteOrder.nativeOrder())));
    }

    // A declared binding the table leaves empty, or a buffer never allocated, gets a stand-in: GL reads nothing from an
    // unbound unit or buffer name 0 either.
    private void write(int binding, int type, @Nullable Object bound) {
        write(writer, binding, type, bound);
    }

    /**
     * Writes the table's resource at {@code binding} into {@code writer}, as this device's own draws do.
     */
    void writeBound(VkDescriptorWriter writer, int binding, int type) {
        write(writer, binding, type, table.get(binding));
    }

    private void write(VkDescriptorWriter writer, int binding, int type, @Nullable Object bound) {
        switch (type) {
            case VkDescriptorLayout.TYPE_STORAGE_BUFFER -> {
                var buffer = bound == null || ((VkFarBuffer) bound).capacity() == 0 ? empty : (VkFarBuffer) bound;
                writer.storage(binding, buffer.vk(), 0, buffer.capacity());
            }
            case VkDescriptorLayout.TYPE_UNIFORM_BUFFER -> {
                if (bound instanceof GpuBufferSlice slice) writer.uniform(binding, slice);
                else {
                    var buffer = (VkFarBuffer) bound;
                    writer.uniform(binding, buffer.vk(), 0, buffer.capacity());
                }
            }
            case VkDescriptorLayout.TYPE_STORAGE_IMAGE -> {
                var image = (StorageImage) bound;
                writer.image(binding, image.image().image().view(image.level()));
            }
            case VkDescriptorLayout.TYPE_COMBINED_IMAGE_SAMPLER -> {
                if (bound == null) writer.sampler(binding, emptyImage().view(), nearestSampler);
                else if (bound instanceof SampledView view) writer.sampler(binding, view.view(), view.sampler());
                else {
                    var image = (VkFarImage) bound;
                    writer.sampler(binding, image.image().view(), image.sampler());
                }
            }
            default -> throw new IllegalStateException("Far binding " + binding + " of type " + type);
        }
    }

    private VkImage emptyImage() {
        if (emptyImage == null) {
            var cmd = begin();
            emptyImage = new VkImage(cmd, VK10.VK_FORMAT_R32_SFLOAT, 1, 1, 1, 1,
                    VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, false);
            clearColor(cmd, emptyImage);
            end(cmd);
        }
        return emptyImage;
    }

    /**
     * The command buffer for one GPU command after every staged write and a barrier on the work before it.
     */
    private VkCommandBuffer begin() {
        endRendering();
        var cmd = VkContext.beginCommands();
        flushWrites(cmd);
        if (dirty) {
            barrier(cmd);
            dirty = false;
        }
        return cmd;
    }

    private void end(VkCommandBuffer cmd) {
        dirty = true;
        VkContext.submitCommands(cmd);
    }

    private static void barrier(VkCommandBuffer cmd) {
        VkCmd.memoryBarrier(cmd, STAGES, STAGES, WRITES, ACCESSES);
    }

    private void endRendering() {
        if (active != null && active.rendering) {
            KHRDynamicRendering.vkCmdEndRenderingKHR(active.cmd);
            active.rendering = false;
            VkContext.submitCommands(active.cmd);
            dirty = true;
        }
    }

    private void flushWrites(VkCommandBuffer cmd) {
        if (pending.isEmpty()) return;
        if (dirty) {
            barrier(cmd);
            dirty = false;
        }
        // Pending copies already contain their written ranges. Only the suffix since the last barrier matters.
        int firstWrite = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var region = VkBufferCopy.calloc(1, stack);
            for (int i = 0; i < pending.size(); i++) {
                var copy = pending.get(i);
                if (overlaps(firstWrite, i, copy)) {
                    VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                            VK10.VK_ACCESS_TRANSFER_READ_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
                    firstWrite = i;
                }
                region.get(0).set(copy.srcOffset, copy.dstOffset, copy.size);
                VK10.vkCmdCopyBuffer(cmd, copy.src, copy.dst, region);
            }
        }
        pending.clear();
        long submit = VkContext.encoder().currentSubmitIndex;
        for (Chunk chunk : filling) {
            chunk.submit = submit;
            inFlight.add(chunk);
        }
        filling.clear();
        retired.forEach(VkBuffer::delete);
        retired.clear();
        dirty = true;
    }

    private boolean overlaps(int first, int end, Copy copy) {
        for (int i = first; i < end; i++) {
            var write = pending.get(i);
            if (write.overlaps(copy.src, copy.srcOffset, copy.size)
                    || write.overlaps(copy.dst, copy.dstOffset, copy.size)) return true;
        }
        return false;
    }

    /**
     * Staging space for {@code size} bytes: the chunk and the offset in it.
     */
    private Chunk stage(long size) {
        long submit = VkContext.encoder().currentSubmitIndex;
        while (!inFlight.isEmpty() && submit - 2 >= inFlight.peek().submit) {
            Chunk done = inFlight.poll();
            if (done.buffer.sizeBytes() > STAGING_CHUNK) done.buffer.delete();
            else {
                done.used = 0;
                freeChunks.add(done);
            }
        }
        long aligned = (size + 15) & ~15L;
        if (!filling.isEmpty()) {
            Chunk current = filling.getLast();
            if (current.used + aligned <= current.buffer.sizeBytes()) return current;
        }
        Chunk next = aligned <= STAGING_CHUNK && !freeChunks.isEmpty() ? freeChunks.poll()
                : new Chunk(new VkBuffer(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, Math.max(STAGING_CHUNK, aligned)));
        filling.add(next);
        return next;
    }

    private long sampler(int filter) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var info = VkSamplerCreateInfo.calloc(stack)
                                          .sType$Default()
                                          .magFilter(filter)
                                          .minFilter(filter)
                                          .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                                          .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                                          .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                                          .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                                          .maxLod(VK10.VK_LOD_CLAMP_NONE);
            LongBuffer pSampler = stack.callocLong(1);
            VkCaps.checkPipelineResult(VK10.vkCreateSampler(VkContext.vkDevice(), info, null, pSampler), "far sampler");
            return pSampler.get(0);
        }
    }

    private static int vkFormat(GpuFormat format) {
        if (format == GpuFormat.RG16_UNORM && !VkCaps.STORAGE_IMAGE_EXTENDED_FORMATS_NEGOTIATED) {
            return VK10.VK_FORMAT_R32G32_SFLOAT;
        }
        return VulkanConst.toVk(format);
    }

    private static boolean integer(GpuFormat format) {
        return format == GpuFormat.RGBA32_UINT || format == GpuFormat.R32_UINT;
    }

    private static void clearColor(VkCommandBuffer cmd, VkImage image) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var range = VkImageSubresourceRange.calloc(1, stack).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                               .levelCount(image.levels()).layerCount(image.layers());
            VK10.vkCmdClearColorImage(cmd, image.image(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VkClearColorValue.calloc(stack), range);
        }
    }

    private record Copy(long src, long srcOffset, long dst, long dstOffset, long size) {
        boolean overlaps(long buffer, long offset, long bytes) {
            return dst == buffer && offset < dstOffset + size && dstOffset < offset + bytes;
        }
    }

    private static final class Chunk {
        final VkBuffer buffer;
        long used;
        long submit;

        Chunk(VkBuffer buffer) {
            this.buffer = buffer;
        }
    }

    private record VkPipeline(VkFarPipelines.Built built, ProgramGeneration generation, @Nullable Material material)
            implements Pipeline {
    }

    private record VkFarImage(GpuFormat format, boolean layered, @Nullable VkImage image, long sampler)
            implements Image {
    }

    private record StorageImage(VkFarImage image, int level) {
    }

    private record SampledView(long view, long sampler) implements Image {
        @Override
        public GpuFormat format() {
            return GpuFormat.R32_FLOAT;
        }

        @Override
        public boolean layered() {
            return false;
        }
    }

    /**
     * An image another Vulkan owner keeps, sampled through {@link #sampled(int, Image)}.
     */
    static Image sampled(long view, long sampler) {
        return new SampledView(view, sampler);
    }

    private final class VkFarBuffer implements Buffer {
        private final int usage;
        private @Nullable VkBuffer buffer;
        private long capacity;
        private @Nullable VkBufferView view;

        VkFarBuffer(int usage) {
            this.usage = BUFFER_USAGE | usage;
        }

        long vk() {
            return buffer.vkBuffer();
        }

        @Override
        public long capacity() {
            return capacity;
        }

        @Override
        public void ensure(long bytes) {
            ensure(bytes, Long.MAX_VALUE);
        }

        @Override
        public void ensure(long bytes, long limit) {
            if (bytes > limit) throw new IllegalStateException("Far buffer exceeds its GPU storage capacity: " + bytes);
            if (bytes <= capacity) return;
            long grown = Math.min(Math.max(Math.max(bytes, capacity * 2), 256), limit);
            var next = new VkBuffer(usage, grown, true);
            if (buffer != null) {
                pending.add(new Copy(buffer.vkBuffer(), 0, next.vkBuffer(), 0, capacity));
                retired.add(buffer);
            }
            releaseView();
            buffer = next;
            capacity = grown;
        }

        @Override
        public void write(long offset, long pointer, long size) {
            if (size == 0) return;
            Chunk chunk = stage(size);
            MemoryUtil.memCopy(pointer, chunk.buffer.mappedAddress() + chunk.used, size);
            queue(chunk, offset, size);
        }

        @Override
        public void write(long offset, int[] data, int count) {
            if (count == 0) return;
            long size = (long) count * Integer.BYTES;
            Chunk chunk = stage(size);
            long address = chunk.buffer.mappedAddress() + chunk.used;
            for (int i = 0; i < count; i++) MemoryUtil.memPutInt(address + (long) i * Integer.BYTES, data[i]);
            queue(chunk, offset, size);
        }

        @Override
        public void writeInts(long offset, int... values) {
            write(offset, values, values.length);
        }

        private void queue(Chunk chunk, long offset, long size) {
            pending.add(new Copy(chunk.buffer.vkBuffer(), chunk.used, vk(), offset, size));
            chunk.used += (size + 15) & ~15L;
        }

        @Override
        public void copy(long from, Buffer target, long to, long size) {
            var cmd = begin();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VK10.vkCmdCopyBuffer(cmd, vk(), ((VkFarBuffer) target).vk(),
                        VkBufferCopy.calloc(1, stack).srcOffset(from).dstOffset(to).size(size));
            }
            end(cmd);
        }

        @Override
        public void clear(int value) {
            var cmd = begin();
            VK10.vkCmdFillBuffer(cmd, vk(), 0, capacity, value);
            end(cmd);
        }

        @Override
        public void read(long offset, ByteBuffer target) {
            int size = target.remaining();
            var host = new VkBuffer(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, size);
            try {
                var cmd = begin();
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VK10.vkCmdCopyBuffer(cmd, vk(), host.vkBuffer(),
                            VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(0).size(size));
                }
                VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT);
                end(cmd);
                // Diagnostic only: completes the frame's commands so far.
                VkContext.encoder().submit();
                VkContext.device().graphicsQueue().waitIdle();
                MemoryUtil.memCopy(host.mappedAddress(), MemoryUtil.memAddress(target), size);
            } finally {
                host.delete();
            }
        }

        @Override
        public GpuBuffer gpuBuffer() {
            if (view == null) view = new VkBufferView(vk(), capacity);
            return view;
        }

        @Override
        public void delete() {
            if (buffer == null) return;
            long handle = buffer.vkBuffer();
            pending.removeIf(copy -> copy.dst == handle || copy.src == handle);
            releaseView();
            buffer.delete();
            buffer = null;
            capacity = 0;
        }

        private void releaseView() {
            if (view != null) {
                view.release();
                view = null;
            }
        }
    }

    private final class VkFarReadback implements Readback {
        private final ArrayDeque<Request> requests = new ArrayDeque<>();

        @Override
        public void request(Buffer buffer, long offset, int size, Consumer<ByteBuffer> handler) {
            var host = new VkBuffer(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, size);
            var cmd = begin();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VK10.vkCmdCopyBuffer(cmd, ((VkFarBuffer) buffer).vk(), host.vkBuffer(),
                        VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(0).size(size));
            }
            VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT);
            end(cmd);
            requests.add(new Request(host, VkContext.encoder().currentSubmitIndex, size, handler));
        }

        @Override
        public void poll() {
            long submit = VkContext.encoder().currentSubmitIndex;
            while (!requests.isEmpty() && submit - 2 >= requests.peek().submit) {
                Request request = requests.poll();
                try {
                    request.handler.accept(MemoryUtil.memByteBuffer(request.host.mappedAddress(), request.size));
                } finally {
                    request.host.delete();
                }
            }
        }

        @Override
        public void delete() {
            requests.forEach(request -> request.host.delete());
            requests.clear();
        }

        private record Request(VkBuffer host, long submit, int size, Consumer<ByteBuffer> handler) {
        }
    }

    private final class VkAtlas implements Atlas {
        private final GpuFormat[] formats;
        private final int size;
        private final int levels;
        private final VkFarImage[] planes;

        VkAtlas(GpuFormat[] formats, int size, int levels) {
            this.formats = formats;
            this.size = size;
            this.levels = levels;
            planes = new VkFarImage[formats.length];
            for (int i = 0; i < formats.length; i++) {
                planes[i] = new VkFarImage(formats[i], true, null, integer(formats[i]) ? nearestSampler : linearSampler);
            }
        }

        @Override
        public void grow(int layers, int kept) {
            var cmd = begin();
            var next = new VkFarImage[formats.length];
            int usage = VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                    | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            for (int i = 0; i < formats.length; i++) {
                next[i] = new VkFarImage(formats[i], true, new VkImage(cmd, vkFormat(formats[i]), size, size, layers,
                        levels, usage, true), planes[i].sampler());
            }
            if (kept > 0) {
                barrier(cmd);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var region = VkImageCopy.calloc(1, stack);
                    for (int i = 0; i < formats.length; i++) {
                        for (int level = 0; level < levels; level++) {
                            int levelSize = size >> level;
                            region.srcSubresource().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, level, 0, kept);
                            region.dstSubresource().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, level, 0, kept);
                            region.extent().set(levelSize, levelSize, 1);
                            VK10.vkCmdCopyImage(cmd, planes[i].image().image(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                                    next[i].image().image(), VK10.VK_IMAGE_LAYOUT_GENERAL, region);
                        }
                    }
                }
                delete();
            }
            System.arraycopy(next, 0, planes, 0, planes.length);
            end(cmd);
        }

        @Override
        public Image plane(int index) {
            return planes[index];
        }

        @Override
        public void delete() {
            for (var plane : planes) {
                if (plane.image() != null) plane.image().delete();
            }
        }
    }

    private final class VkScratch implements Scratch {
        private final int size;
        private final VkFarImage color;
        private final VkFarImage depth;
        private final VkFarImage normal;
        private final VkFarImage material;

        VkScratch(int size) {
            this.size = size;
            var cmd = begin();
            int attachment = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_STORAGE_BIT
                    | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            color = new VkFarImage(GpuFormat.RGBA8_UNORM, false, new VkImage(cmd, VkFarPipelines.COLOR_FORMAT, size,
                    size, 1, 1, attachment, false), nearestSampler);
            normal = new VkFarImage(GpuFormat.RGBA8_UNORM, false, new VkImage(cmd, VkFarPipelines.COLOR_FORMAT, size,
                    size, 1, 1, attachment, false), nearestSampler);
            material = new VkFarImage(GpuFormat.RGBA32_UINT, false, new VkImage(cmd, VkFarPipelines.MATERIAL_FORMAT,
                    size, size, 1, 1, attachment, false), nearestSampler);
            depth = new VkFarImage(GpuFormat.D32_FLOAT, false, new VkImage(cmd, VkFarPipelines.DEPTH_FORMAT, size,
                    size, 1, 1, VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                    | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, false), nearestSampler);
            end(cmd);
        }

        @Override
        public Image color() {
            return color;
        }

        @Override
        public Image depth() {
            return depth;
        }

        @Override
        public Image normal() {
            return normal;
        }

        @Override
        public Image material() {
            return material;
        }

        @Override
        public void clear() {
            var cmd = begin();
            clearColor(cmd, color.image());
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var range = VkImageSubresourceRange.calloc(1, stack).aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT)
                                                   .levelCount(1).layerCount(1);
                VK10.vkCmdClearDepthStencilImage(cmd, depth.image().image(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VkClearDepthStencilValue.calloc(stack), range);
            }
            end(cmd);
        }

        @Override
        public void delete() {
            color.image().delete();
            depth.image().delete();
            normal.image().delete();
            material.image().delete();
        }
    }

    /**
     * Engine-owned dynamic rendering, begun at the first draw and again after any other GPU command.
     */
    private abstract class VkRowPass implements RowPass {
        final VkFarBuffer commands;
        final RowInputs inputs;
        final int width;
        final int height;
        @Nullable VkCommandBuffer cmd;
        boolean rendering;
        @Nullable VkPipeline pipeline;
        private @Nullable Material texture;

        VkRowPass(VkFarBuffer commands, RowInputs inputs, int width, int height) {
            this.commands = commands;
            this.inputs = inputs;
            this.width = width;
            this.height = height;
            endRendering();
            active = this;
        }

        abstract void beginRendering(VkCommandBuffer cmd, MemoryStack stack);

        void recordMaterial(VkCommandBuffer cmd, Material material) {
            materialState.draw(cmd, material);
        }

        long handle(VkPipeline pipeline) {
            return pipeline.built().pipeline().variant(null, VkGraphicsPipeline.DepthState.draw(pipeline.material()));
        }

        void bindOther(int binding, int type) {
            write(binding, type, table.get(binding));
        }

        @Override
        public void pipeline(Pipeline pipeline) {
            this.pipeline = (VkPipeline) pipeline;
        }

        @Override
        public void texture(Material material) {
            texture = material;
        }

        @Override
        public void submit(int start, int end, GpuBufferSlice instanceDraw, IntFunction<GpuBufferSlice> embedDraw) {
            var cmd = render();
            var built = pipeline.built();
            long handle = handle(pipeline);
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            recordMaterial(cmd, pipeline.material());
            if (VkPrograms.get().drawIndex()) {
                bindRows(built, instanceDraw, embedDraw.apply(start));
                writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
                VK10.vkCmdDrawIndexedIndirect(cmd, commands.vk(), (long) start * DRAW_BYTES, end - start, DRAW_BYTES);
            } else {
                for (int draw = start; draw < end; draw++) {
                    bindRows(built, instanceDraw, embedDraw.apply(draw));
                    writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
                    VK10.vkCmdDrawIndexedIndirect(cmd, commands.vk(), (long) draw * DRAW_BYTES, 1, DRAW_BYTES);
                }
            }
        }

        private void bindRows(VkFarPipelines.Built built, GpuBufferSlice instanceDraw, GpuBufferSlice embedDraw) {
            var mc = Minecraft.getInstance();
            long lightSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            for (var declared : built.bindings().entrySet()) {
                int binding = declared.getKey();
                switch (binding) {
                    case 10 -> writer.sampler(binding, VkContext.imageView(mc.getTextureManager()
                                                                             .getTexture(texture.texture())
                                                                             .getTextureView()),
                            VkContext.sampler(MaterialSamplers.get(texture)));
                    case 11 -> writer.sampler(binding,
                            VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView()), lightSampler);
                    case 12 -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.lightmap()), lightSampler);
                    case 16 -> writer.uniform(binding, inputs.projection());
                    case 17 -> writer.uniform(binding, inputs.transform());
                    case 18 -> writer.uniform(binding, inputs.fog());
                    case 19 -> writer.uniform(binding, inputs.lighting());
                    case 20 -> writer.uniform(binding, RenderSystem.getGlobalSettingsUniform());
                    case 21 -> writer.uniform(binding, instanceDraw);
                    case 22 -> writer.uniform(binding, inputs.renderOrigin());
                    case 23 -> writer.uniform(binding, embedDraw);
                    case 41 -> writer.uniform(binding, frame.vk(), 0, frame.capacity());
                    default -> bindOther(binding, declared.getValue());
                }
            }
        }

        /**
         * The rendering command buffer, after staged writes land.
         */
        VkCommandBuffer render() {
            if (rendering && pending.isEmpty()) return cmd;
            var begun = begin();
            cmd = begun;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                beginRendering(begun, stack);
            }
            rendering = true;
            materialState.begin();
            VkCmd.setViewportScissor(begun, width, height);
            VK10.vkCmdBindIndexBuffer(begun, VkContext.buffer(inputs.meshes().indexBuffer()), 0L,
                    VK10.VK_INDEX_TYPE_UINT32);
            VkCmd.bindVertexBuffer(begun, VkContext.buffer(inputs.meshes().vertexBuffer()));
            return begun;
        }

        @Override
        public void close() {
            endRendering();
            active = null;
            var cmd = VkContext.beginCommands();
            VkCmd.publish(cmd, STAGES, WRITES);
            VkContext.submitCommands(cmd);
            dirty = false;
        }
    }

    private static void colorAttachment(VkRenderingAttachmentInfo attachment, long view, int load) {
        attachment.sType$Default().imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                  .loadOp(load).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
    }

    private final class VkTargetPass extends VkRowPass implements TargetPass {
        private final long color;
        private final long normal;
        private final long light;
        private final long material;
        private final long depth;
        private final boolean surfaces;
        private boolean cleared;

        VkTargetPass(GpuTextureView color, GpuTextureView depth, @Nullable Surfaces surfaces, VkFarBuffer commands,
                     RowInputs inputs) {
            super(commands, inputs, color.getWidth(0), color.getHeight(0));
            this.color = VkContext.imageView(color);
            normal = surfaces == null ? VK10.VK_NULL_HANDLE : VkContext.imageView(surfaces.normal());
            light = surfaces == null ? VK10.VK_NULL_HANDLE : VkContext.imageView(surfaces.light());
            material = surfaces == null ? VK10.VK_NULL_HANDLE : VkContext.imageView(surfaces.material());
            this.depth = VkContext.imageView(depth);
            this.surfaces = surfaces != null;
            // The targets are cleared even when nothing draws into them.
            render();
        }

        @Override
        void beginRendering(VkCommandBuffer cmd, MemoryStack stack) {
            int load = cleared ? VK10.VK_ATTACHMENT_LOAD_OP_LOAD : VK10.VK_ATTACHMENT_LOAD_OP_CLEAR;
            cleared = true;
            var colors = VkRenderingAttachmentInfo.calloc(surfaces ? 4 : 1, stack);
            colorAttachment(colors.get(0), color, load);
            if (surfaces) {
                colorAttachment(colors.get(1), normal, load);
                colorAttachment(colors.get(2), light, load);
                colorAttachment(colors.get(3), material, load);
            }
            var depthAttachment = VkRenderingAttachmentInfo.calloc(stack).sType$Default().imageView(depth)
                                                           .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).loadOp(load)
                                                           .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors)
                                           .pDepthAttachment(depthAttachment);
            rendering.renderArea().extent().set(width, height);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }

        @Override
        void recordMaterial(VkCommandBuffer cmd, Material material) {
            if (surfaces) {
                materialState.staticBlend(cmd, material);
            } else {
                materialState.draw(cmd, material);
            }
        }

        @Override
        public void impostors(Pipeline pipeline, Atlas atlas, Buffer arguments) {
            var cmd = render();
            var built = ((VkPipeline) pipeline).built();
            long handle = built.pipeline().handle();
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            var planes = (VkAtlas) atlas;
            table.put(UNIT_ATLAS_COLOR + VkShaderTransform.FAR_SAMPLER_BASE, planes.plane(FarAtlas.COLOR));
            table.put(UNIT_ATLAS_AUX + VkShaderTransform.FAR_SAMPLER_BASE, planes.plane(FarAtlas.AUX));
            table.put(UNIT_ATLAS_NORMAL + VkShaderTransform.FAR_SAMPLER_BASE, planes.plane(FarAtlas.NORMAL));
            if (surfaces) {
                table.put(UNIT_ATLAS_MATERIAL + VkShaderTransform.FAR_SAMPLER_BASE, planes.plane(FarAtlas.MATERIAL));
            }
            var mc = Minecraft.getInstance();
            long lightSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            for (var declared : built.bindings().entrySet()) {
                int binding = declared.getKey();
                switch (binding) {
                    case 12 -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.lightmap()), lightSampler);
                    case 16 -> writer.uniform(binding, inputs.projection());
                    case 17 -> writer.uniform(binding, inputs.transform());
                    case 18 -> writer.uniform(binding, inputs.fog());
                    case 19 -> writer.uniform(binding, inputs.lighting());
                    case 22 -> writer.uniform(binding, inputs.renderOrigin());
                    default -> write(binding, declared.getValue(), table.get(binding));
                }
            }
            writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
            VK10.vkCmdDrawIndirect(cmd, ((VkFarBuffer) arguments).vk(), 0, 1, DRAW_ARRAYS_BYTES);
        }
    }

    private final class VkBakePass extends VkRowPass {
        private final VkScratch scratch;

        VkBakePass(VkScratch scratch, VkFarBuffer commands, RowInputs inputs) {
            super(commands, inputs, scratch.size, scratch.size);
            this.scratch = scratch;
        }

        @Override
        void beginRendering(VkCommandBuffer cmd, MemoryStack stack) {
            var colors = VkRenderingAttachmentInfo.calloc(4, stack);
            int load = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
            colorAttachment(colors.get(0), scratch.color.image().view(), load);
            colorAttachment(colors.get(1), scratch.normal.image().view(), load);
            colorAttachment(colors.get(2), VK10.VK_NULL_HANDLE, load);
            colorAttachment(colors.get(3), scratch.material.image().view(), load);
            var depthAttachment = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                                                           .imageView(scratch.depth.image().view())
                                                           .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                                                           .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                                                           .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors)
                                           .pDepthAttachment(depthAttachment);
            rendering.renderArea().extent().set(width, height);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }

        @Override
        void recordMaterial(VkCommandBuffer cmd, Material material) {
            materialState.staticBlend(cmd, material);
        }
    }

    private final class VkCapturePass extends VkRowPass implements CapturePass {
        private VkUniformRing.@Nullable Slice vertexParameters;
        private VkUniformRing.@Nullable Slice fragmentParameters;

        VkCapturePass(VkScratch scratch, VkFarBuffer commands, RowInputs inputs) {
            super(commands, inputs, scratch.size, scratch.size);
        }

        // Capture writes only storage: no attachment, the scratch's extent.
        @Override
        void beginRendering(VkCommandBuffer cmd, MemoryStack stack) {
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1);
            rendering.renderArea().extent().set(width, height);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }

        @Override
        void recordMaterial(VkCommandBuffer cmd, @Nullable Material material) {
        }

        @Override
        long handle(VkPipeline pipeline) {
            return pipeline.built().pipeline().handle();
        }

        @Override
        void bindOther(int binding, int type) {
            switch (binding) {
                case VkFarPipelines.VERTEX_PARAMETERS -> writer.uniform(binding, vertexParameters.buffer(),
                        vertexParameters.offset(), vertexParameters.size());
                case VkFarPipelines.FRAGMENT_PARAMETERS -> writer.uniform(binding, fragmentParameters.buffer(),
                        fragmentParameters.offset(), fragmentParameters.size());
                default -> super.bindOther(binding, type);
            }
        }

        @Override
        public void window(int capacity, float density, int[] extent) {
            var built = pipeline.built();
            vertexParameters = uniforms.allocate(built.vertex().size());
            built.vertex().putFloat(vertexParameters.address(), "_flw_farLayerDensity", density);
            fragmentParameters = uniforms.allocate(built.fragment().size());
            built.fragment().putInt(fragmentParameters.address(), "_flw_farLayerNodeCapacity", capacity);
            built.fragment().putFloats(fragmentParameters.address(), "_flw_farLayerExtent", extent[0], extent[1],
                    extent[2]);
        }
    }
}
