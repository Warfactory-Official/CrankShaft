package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.gl.GlBufferView;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL44C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * The GL {@link FarGpu.Buffer}: immutable DSA storage written by {@code glNamedBufferSubData}, which orders each
 * write against the GPU work around it. Render thread.
 */
public final class FarBuffer implements FarGpu.Buffer {
    private int handle;
    private long capacity;
    private @Nullable GlBufferView view;

    public int handle() {
        return handle;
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
        if (bytes <= capacity) {
            return;
        }
        long grown = Math.min(Math.max(Math.max(bytes, capacity * 2), 256), limit);
        int next = GL45C.glCreateBuffers();
        GL45C.glNamedBufferStorage(next, grown, GL44C.GL_DYNAMIC_STORAGE_BIT);
        if (handle != 0) {
            GL45C.glCopyNamedBufferSubData(handle, next, 0, 0, capacity);
            GL15C.glDeleteBuffers(handle);
            FlwMemoryTracker._freeGpuMemory(capacity);
        }
        releaseView();
        handle = next;
        capacity = grown;
        FlwMemoryTracker._allocGpuMemory(capacity);
    }

    @Override
    public void write(long offset, long pointer, long size) {
        GL45C.nglNamedBufferSubData(handle, offset, size, pointer);
    }

    @Override
    public void write(long offset, int[] data, int count) {
        IntBuffer buffer = MemoryUtil.memAllocInt(count);
        try {
            buffer.put(data, 0, count).flip();
            GL45C.nglNamedBufferSubData(handle, offset, (long) count * 4, MemoryUtil.memAddress(buffer));
        } finally {
            MemoryUtil.memFree(buffer);
        }
    }

    @Override
    public void writeInts(long offset, int... values) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            GL45C.nglNamedBufferSubData(handle, offset, values.length * 4L, MemoryUtil.memAddress(stack.ints(values)));
        }
    }

    @Override
    public void copy(long from, FarGpu.Buffer target, long to, long size) {
        GL45C.glCopyNamedBufferSubData(handle, ((FarBuffer) target).handle, from, to, size);
    }

    @Override
    public void clear(int value) {
        try (var stack = MemoryStack.stackPush()) {
            long data = stack.nmalloc(4, 4);
            MemoryUtil.memPutInt(data, value);
            GL45C.nglClearNamedBufferData(handle, GL30C.GL_R32UI, GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT, data);
        }
    }

    @Override
    public void read(long offset, ByteBuffer target) {
        GL45C.glGetNamedBufferSubData(handle, offset, target);
    }

    @Override
    public GpuBuffer gpuBuffer() {
        if (view == null) view = new GlBufferView(handle, capacity);
        return view;
    }

    public void bindStorage(int binding) {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, binding, handle);
    }

    public void bindUniform(int binding) {
        GL30C.glBindBufferBase(GL31C.GL_UNIFORM_BUFFER, binding, handle);
    }

    @Override
    public void delete() {
        if (handle != 0) {
            releaseView();
            GL15C.glDeleteBuffers(handle);
            FlwMemoryTracker._freeGpuMemory(capacity);
            handle = 0;
            capacity = 0;
        }
    }

    private void releaseView() {
        if (view != null) {
            view.release();
            view = null;
        }
    }
}
