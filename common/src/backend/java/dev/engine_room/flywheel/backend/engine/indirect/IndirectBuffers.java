package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;

import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Pointer;

import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL44.nglBindBuffersRange;

public class IndirectBuffers {
    // Number of vbos created.
    public static final int BUFFER_COUNT = 5;

    public static final long INT_SIZE = Integer.BYTES;
    public static final long PTR_SIZE = Pointer.POINTER_SIZE;

    public static final long MODEL_STRIDE = 28;

    public static final long DRAW_COMMAND_STRIDE = 48;
    public static final long DRAW_COMMAND_OFFSET = 0;

    // Offsets to the 3 segments
    private static final long HANDLE_OFFSET = 0;
    private static final long OFFSET_OFFSET = BUFFER_COUNT * INT_SIZE;
    private static final long SIZE_OFFSET = OFFSET_OFFSET + BUFFER_COUNT * PTR_SIZE;
    // Total size of the buffer.
    private static final long BUFFERS_SIZE_BYTES = SIZE_OFFSET + BUFFER_COUNT * PTR_SIZE;

    // Offsets to the vbos
    private static final long PAGE_FRAME_DESCRIPTOR_HANDLE_OFFSET = HANDLE_OFFSET + BufferBindings.PAGE_FRAME_DESCRIPTOR * INT_SIZE;
    private static final long INSTANCE_HANDLE_OFFSET = HANDLE_OFFSET + BufferBindings.INSTANCE * INT_SIZE;
    private static final long DRAW_INSTANCE_INDEX_HANDLE_OFFSET = HANDLE_OFFSET + BufferBindings.DRAW_INSTANCE_INDEX * INT_SIZE;
    private static final long MODEL_HANDLE_OFFSET = HANDLE_OFFSET + BufferBindings.MODEL * INT_SIZE;
    private static final long DRAW_HANDLE_OFFSET = HANDLE_OFFSET + BufferBindings.DRAW * INT_SIZE;

    // Offsets to the sizes
    private static final long PAGE_FRAME_DESCRIPTOR_SIZE_OFFSET = SIZE_OFFSET + BufferBindings.PAGE_FRAME_DESCRIPTOR * PTR_SIZE;
    private static final long INSTANCE_SIZE_OFFSET = SIZE_OFFSET + BufferBindings.INSTANCE * PTR_SIZE;
    private static final long DRAW_INSTANCE_INDEX_SIZE_OFFSET = SIZE_OFFSET + BufferBindings.DRAW_INSTANCE_INDEX * PTR_SIZE;
    private static final long MODEL_SIZE_OFFSET = SIZE_OFFSET + BufferBindings.MODEL * PTR_SIZE;
    private static final long DRAW_SIZE_OFFSET = SIZE_OFFSET + BufferBindings.DRAW * PTR_SIZE;

    private static final float INSTANCE_GROWTH_FACTOR = 1.25f;
    private static final float MODEL_GROWTH_FACTOR = 2f;
    private static final float DRAW_GROWTH_FACTOR = 2f;
    public final ObjectStorage objectStorage;
    public final ResizableStorageArray drawInstanceIndex;
    public final ResizableStorageArray model;
    public final ResizableStorageArray draw;
    public final ResizableStorageArray visWords;
    public final ResizableStorageArray drawInstanceIndex2;
    public final ResizableStorageArray model2;
    public final ResizableStorageArray draw2;
    public final ResizableStorageArray orderedModels;
    public final ResizableStorageArray orderedPages;
    /**
     * A small block of memory divided into 3 contiguous segments:
     * <br>
     * {@code buffers}: an array of {@link IndirectBuffers#INT_SIZE} buffer handles.
     * <br>
     * {@code offsets}: an array of {@link IndirectBuffers#PTR_SIZE} offsets into the buffers, currently just zeroed.
     * <br>
     * {@code sizes}: an array of {@link IndirectBuffers#PTR_SIZE} byte lengths of the buffers.
     * <br>
     * Each segment stores {@link IndirectBuffers#BUFFER_COUNT} elements,
     * one for the instance buffer, target buffer, model index buffer, model buffer, and draw buffer.
     */
    private final MemoryBlock multiBindBlock;
    private int heap;
    private long heapBytes;

    IndirectBuffers() {
        multiBindBlock = MemoryBlock.calloc(BUFFERS_SIZE_BYTES, 1);

        objectStorage = new ObjectStorage();
        drawInstanceIndex = new ResizableStorageArray(INT_SIZE, INSTANCE_GROWTH_FACTOR);
        model = new ResizableStorageArray(MODEL_STRIDE, MODEL_GROWTH_FACTOR);
        draw = new ResizableStorageArray(DRAW_COMMAND_STRIDE, DRAW_GROWTH_FACTOR);
        visWords = new ResizableStorageArray(INT_SIZE, INSTANCE_GROWTH_FACTOR);
        drawInstanceIndex2 = new ResizableStorageArray(INT_SIZE, INSTANCE_GROWTH_FACTOR);
        model2 = new ResizableStorageArray(MODEL_STRIDE, MODEL_GROWTH_FACTOR);
        draw2 = new ResizableStorageArray(DRAW_COMMAND_STRIDE, DRAW_GROWTH_FACTOR);
        orderedModels = new ResizableStorageArray(OrderedInstancers.RECORD_BYTES, MODEL_GROWTH_FACTOR);
        orderedPages = new ResizableStorageArray(INT_SIZE, INSTANCE_GROWTH_FACTOR);
    }

    private static void bindRange(int binding, int handle, long bytes) {
        GL30.glBindBufferRange(GL_SHADER_STORAGE_BUFFER, binding, handle, 0, bytes);
    }

    void updateCounts(int instanceCount, int modelCount, int drawCount) {
        drawInstanceIndex.ensureCapacity(instanceCount);
        model.ensureCapacity(modelCount);
        draw.ensureCapacity(drawCount);
        drawInstanceIndex2.ensureCapacity(instanceCount);
        model2.ensureCapacity(modelCount);
        draw2.ensureCapacity(drawCount);
        visWords.ensureCapacity(objectStorage.pageSlotCount() * 3L);

        final long ptr = multiBindBlock.ptr();

        MemoryUtil.memPutInt(ptr + PAGE_FRAME_DESCRIPTOR_HANDLE_OFFSET, objectStorage.frameDescriptorBuffer.handle());
        MemoryUtil.memPutInt(ptr + INSTANCE_HANDLE_OFFSET, objectStorage.objectBuffer.handle());
        MemoryUtil.memPutInt(ptr + DRAW_INSTANCE_INDEX_HANDLE_OFFSET, drawInstanceIndex.handle());
        MemoryUtil.memPutInt(ptr + MODEL_HANDLE_OFFSET, model.handle());
        MemoryUtil.memPutInt(ptr + DRAW_HANDLE_OFFSET, draw.handle());

        MemoryUtil.memPutAddress(ptr + PAGE_FRAME_DESCRIPTOR_SIZE_OFFSET,
                objectStorage.frameDescriptorBuffer.capacity());
        MemoryUtil.memPutAddress(ptr + INSTANCE_SIZE_OFFSET, objectStorage.objectBuffer.capacity());
        MemoryUtil.memPutAddress(ptr + DRAW_INSTANCE_INDEX_SIZE_OFFSET, INT_SIZE * instanceCount);
        MemoryUtil.memPutAddress(ptr + MODEL_SIZE_OFFSET, MODEL_STRIDE * modelCount);
        MemoryUtil.memPutAddress(ptr + DRAW_SIZE_OFFSET, DRAW_COMMAND_STRIDE * drawCount);
    }

    /**
     * The compute heap for the frame's culls and draws, or 0 while no program reads it.
     */
    void heap(int handle, long bytes) {
        heap = handle;
        heapBytes = bytes;
    }

    // After the slot's usual buffer, which programs reading the heap do not declare.
    private void bindHeap(int binding) {
        if (heap != 0) bindRange(binding, heap, heapBytes);
    }

    public void bindForCull() {
        multiBind(0, 4);
        bindHeap(BufferBindings.HEAP_CULL);
        bindRange(6, visWords.handle(), visWords.byteCapacity());
    }

    public void bindForCullPass2() {
        multiBind(0, 2);
        bindRange(BufferBindings.DRAW_INSTANCE_INDEX, drawInstanceIndex2.handle(), drawInstanceIndex2.byteCapacity());
        bindRange(BufferBindings.MODEL, model2.handle(), model2.byteCapacity());
        bindRange(6, visWords.handle(), visWords.byteCapacity());
        bindHeap(BufferBindings.HEAP_CULL);
    }

    /**
     * The pass's cull output for the ordered compaction; the pass's apply rebinds {@link BufferBindings#DRAW} after.
     */
    public void bindForOrder(boolean pass2) {
        bindForCull();
        if (pass2) {
            bindRange(BufferBindings.DRAW_INSTANCE_INDEX, drawInstanceIndex2.handle(),
                    drawInstanceIndex2.byteCapacity());
            bindRange(BufferBindings.MODEL, model2.handle(), model2.byteCapacity());
        }
        bindRange(BufferBindings.ORDERED_MODEL, orderedModels.handle(), orderedModels.byteCapacity());
        bindRange(BufferBindings.ORDERED_PAGE, orderedPages.handle(), orderedPages.byteCapacity());
    }

    public void bindForApply() {
        multiBind(3, 2);
    }

    public void bindForApply2() {
        bindRange(BufferBindings.MODEL, model2.handle(), model2.byteCapacity());
        bindRange(BufferBindings.DRAW, draw2.handle(), draw2.byteCapacity());
    }

    public void bindForDraw() {
        multiBind(1, 4);
        bindHeap(BufferBindings.HEAP_DRAW);
        GlBufferType.DRAW_INDIRECT_BUFFER.bind(draw.handle());
    }

    public void bindForDraw2() {
        multiBind(1, 1);
        bindRange(BufferBindings.DRAW_INSTANCE_INDEX, drawInstanceIndex2.handle(), drawInstanceIndex2.byteCapacity());
        bindRange(BufferBindings.MODEL, model2.handle(), model2.byteCapacity());
        bindRange(BufferBindings.DRAW, draw2.handle(), draw2.byteCapacity());
        bindHeap(BufferBindings.HEAP_DRAW);
        GlBufferType.DRAW_INDIRECT_BUFFER.bind(draw2.handle());
    }

    public void bindForCrumbling() {
        // All we need is the instances and what they read. Crumbling uses its own draw buffer.
        multiBind(BufferBindings.INSTANCE, 1);
        bindHeap(BufferBindings.HEAP_DRAW);
    }

    private void multiBind(int base, int count) {
        final long ptr = multiBindBlock.ptr();
        nglBindBuffersRange(GL_SHADER_STORAGE_BUFFER, base, count, ptr + base * INT_SIZE,
                ptr + OFFSET_OFFSET + base * PTR_SIZE, ptr + SIZE_OFFSET + base * PTR_SIZE);
    }

    public void delete() {
        multiBindBlock.free();

        objectStorage.delete();
        drawInstanceIndex.delete();
        model.delete();
        draw.delete();
        visWords.delete();
        drawInstanceIndex2.delete();
        model2.delete();
        draw2.delete();
        orderedModels.delete();
        orderedPages.delete();
    }
}
