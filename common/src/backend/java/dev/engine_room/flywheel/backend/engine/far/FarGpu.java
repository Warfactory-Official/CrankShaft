package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.compile.FarPrograms;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.MeshPool;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * The far renderer's device: every GPU resource and command its backend-neutral CPU core issues, in program order.
 * Binding calls fill one table that the next dispatch or submission reads; storage, uniform and image numbers are
 * those internal/far declares. Resources belong to the instance that made them and die with it. Render thread.
 */
public interface FarGpu {
    int BARRIER_STORAGE = 1;
    int BARRIER_COMMAND = 2;
    int BARRIER_IMAGE = 4;
    int BARRIER_TEXTURE_FETCH = 8;
    int BARRIER_BUFFER_UPDATE = 16;
    int BARRIER_FRAMEBUFFER = 32;
    int ACCESS_READ = 1;
    int ACCESS_WRITE = 2;

    /**
     * The device can run far visuals with its programs loaded.
     */
    static boolean supported() {
        return VkContext.isVulkanHost() ? VkFarGpu.supported() : FarGlGpu.supported();
    }

    /**
     * The current program set far devices compile against; a store made under another must be rebuilt.
     */
    static @Nullable Object programs() {
        return VkContext.isVulkanHost() ? VkPrograms.get() : FarPrograms.get();
    }

    /**
     * A device for one far store and the resources sharing its frame.
     */
    static FarGpu create() {
        return VkContext.isVulkanHost() ? new VkFarGpu() : new FarGlGpu();
    }

    boolean bindless();

    long maxStorageBlock();

    /**
     * Workgroups covering {@code invocations} for the far kernels' one-dimensional group size.
     */
    int computeGroups(int invocations);

    Buffer buffer();

    /**
     * A {@link #buffer} bound as a uniform block, within the device's uniform range.
     */
    Buffer uniformBuffer();

    Readback readback();

    /**
     * Texture arrays of square {@code size} layers with {@code levels} levels, one per format: the atlas planes.
     */
    Atlas atlas(GpuFormat[] formats, int size, int levels);

    /**
     * The bake scratch: colour, depth, normal and material planes of {@code size} squared texels.
     */
    Scratch scratch(int size);

    /**
     * Requests this frame's compute group; the instance-type snapshot it covers once published.
     */
    InstanceTypeIds.@Nullable Snapshot preparePrograms();

    /**
     * Requests the layered bake group without making opaque users wait for it.
     */
    boolean prepareLayerPrograms();

    /**
     * The row pipelines of {@code material}: index 0 draws far targets, 1 bakes; null until compiled.
     */
    Pipeline @Nullable [] rowPipelines(Material material, boolean surface);

    @Nullable Pipeline capturePipeline(Material material);

    @Nullable Pipeline impostorPipeline(boolean surface);

    /**
     * Drops pipelines a reload retired, before this frame's {@link #preparePipeline} calls.
     */
    void prunePipelines();

    /**
     * Makes a published pipeline drawable by this device's passes this frame.
     */
    void preparePipeline(Pipeline pipeline);

    void frameUniforms(RenderContext frame, Matrix4fc projection);

    /**
     * Reinstalls the main view's frame uniforms after {@link #frameUniforms}.
     */
    void mainFrameUniforms();

    void refreshBindless();

    /**
     * Borrows a host's device state for far work inside its pass-free window; close restores it.
     */
    Scope hostScope();

    /**
     * Borrows the state layered publication touches outside {@link #hostScope}.
     */
    Scope publicationScope();

    void pushLabel(String label);

    void popLabel();

    void storage(int binding, Buffer buffer);

    void uniform(int binding, Buffer buffer);

    void uniform(int binding, GpuBufferSlice slice);

    void image(int unit, Image image, int level, int access);

    void sampled(int unit, Image image);

    void kernelUInt(FarKernel kernel, String name, int value);

    void kernelBool(FarKernel kernel, String name, boolean value);

    void kernelUVec3(FarKernel kernel, String name, int x, int y, int z);

    void dispatch(FarKernel kernel, int groups);

    void dispatchIndirect(FarKernel kernel, Buffer arguments, long offset);

    void barrier(int barriers);

    /**
     * Clears and draws the far targets; {@code surfaces} adds the shaderpack planes.
     */
    TargetPass targets(GpuTextureView color, GpuTextureView depth, @Nullable Surfaces surfaces, Buffer commands,
                       RowInputs inputs);

    /**
     * Draws baked rows into the scratch with each face's clip planes and depth clamp.
     */
    RowPass bake(Scratch scratch, Buffer commands, RowInputs inputs);

    /**
     * Rasterizes layered records into the bound storage; the scratch supplies only the viewport.
     */
    CapturePass capture(Scratch scratch, Buffer commands, RowInputs inputs);

    void delete();

    /**
     * A compiled row, capture or impostor pipeline of this device.
     */
    interface Pipeline {
        /**
         * The instance types, cutouts and fogs it covers.
         */
        ProgramGeneration generation();
    }

    interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Device-local storage written in program order, grown by doubling with its contents kept.
     */
    interface Buffer {
        long capacity();

        void ensure(long bytes);

        /**
         * Bounded growth; capacity pressure is reported before an invalid allocation.
         */
        void ensure(long bytes, long limit);

        void write(long offset, long pointer, long size);

        void write(long offset, int[] data, int count);

        void writeInts(long offset, int... values);

        // The small records recur on section and atlas updates. Both backends consume the pointer synchronously.
        default void writeInts(long offset, int x) {
            try (var stack = MemoryStack.stackPush()) {
                long p = stack.nmalloc(4, 4);
                MemoryUtil.memPutInt(p, x);
                write(offset, p, 4);
            }
        }

        default void writeInts(long offset, int x, int y) {
            try (var stack = MemoryStack.stackPush()) {
                long p = stack.nmalloc(4, 8);
                MemoryUtil.memPutInt(p, x);
                MemoryUtil.memPutInt(p + 4, y);
                write(offset, p, 8);
            }
        }

        default void writeInts(long offset, int x, int y, int z) {
            try (var stack = MemoryStack.stackPush()) {
                long p = stack.nmalloc(4, 12);
                MemoryUtil.memPutInt(p, x);
                MemoryUtil.memPutInt(p + 4, y);
                MemoryUtil.memPutInt(p + 8, z);
                write(offset, p, 12);
            }
        }

        default void writeInts(long offset, int x, int y, int z, int w) {
            try (var stack = MemoryStack.stackPush()) {
                long p = stack.nmalloc(4, 16);
                put4(p, x, y, z, w);
                write(offset, p, 16);
            }
        }

        default void writeInts(long offset, int a, int b, int c, int d, int e, int f, int g, int h) {
            try (var stack = MemoryStack.stackPush()) {
                long p = stack.nmalloc(4, 32);
                put4(p, a, b, c, d);
                put4(p + 16, e, f, g, h);
                write(offset, p, 32);
            }
        }

        private static void put4(long p, int x, int y, int z, int w) {
            MemoryUtil.memPutInt(p, x);
            MemoryUtil.memPutInt(p + 4, y);
            MemoryUtil.memPutInt(p + 8, z);
            MemoryUtil.memPutInt(p + 12, w);
        }

        void copy(long from, Buffer target, long to, long size);

        /**
         * Fills the whole capacity with one uint.
         */
        void clear(int value);

        /**
         * Synchronous diagnostic read of completed GPU writes.
         */
        void read(long offset, ByteBuffer target);

        /**
         * This buffer for host passes; valid until its next growth or deletion.
         */
        GpuBuffer gpuBuffer();

        void delete();
    }

    /**
     * Buffer ranges handed to the CPU once the GPU finished them, in request order, without stalling.
     */
    interface Readback {
        void request(Buffer buffer, long offset, int size, Consumer<ByteBuffer> handler);

        void poll();

        void delete();
    }

    /**
     * A storage or sampled image: an atlas plane or a scratch plane.
     */
    interface Image {
        GpuFormat format();

        boolean layered();
    }

    interface Atlas {
        /**
         * Grows every plane to {@code layers}, keeping the first {@code kept} layers.
         */
        void grow(int layers, int kept);

        Image plane(int index);

        void delete();
    }

    interface Scratch {
        Image color();

        Image depth();

        Image normal();

        Image material();

        void clear();

        void delete();
    }

    /**
     * The shaderpack surface planes drawn beside far colour and depth.
     */
    record Surfaces(GpuTextureView normal, GpuTextureView light, GpuTextureView material) {
    }

    /**
     * The mesh pool and frame uniforms every row submission reads.
     */
    record RowInputs(MeshPool meshes, GpuBufferSlice projection, GpuBufferSlice fog, GpuBufferSlice lighting,
                     GpuBufferSlice transform, GpuBufferSlice renderOrigin) {
    }

    /**
     * Indirect row submissions of one command buffer, grouped by pipeline and, without bindless, by texture.
     */
    interface RowPass extends AutoCloseable {
        void pipeline(Pipeline pipeline);

        void texture(Material material);

        /**
         * Draw commands [start, end) with their instance-draw uniform block; {@code embedDraw}: the embedded-draw block
         * whose base is a draw command.
         */
        void submit(int start, int end, GpuBufferSlice instanceDraw, IntFunction<GpuBufferSlice> embedDraw);

        @Override
        void close();
    }

    interface TargetPass extends RowPass {
        /**
         * Ray-marched boxes of every selected impostor, one indirect draw.
         */
        void impostors(Pipeline pipeline, Atlas atlas, Buffer arguments);
    }

    interface CapturePass extends RowPass {
        /**
         * The current pipeline's bake window: node capacity, texels per block and brick extent.
         */
        void window(int capacity, float density, int[] extent);
    }
}
