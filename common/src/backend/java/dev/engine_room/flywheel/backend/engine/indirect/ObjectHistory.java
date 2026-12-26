package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * The GL indirect object buffer as the previous frame drew it, at the same object offsets: shaderpack motion vectors
 * run each moved instance's vertex shader over both. Before this frame's uploads, the ranges written last frame are
 * copied over; instances new at their offset are then uploaded here too, so they carry no motion of their own. A bit
 * per object uint marks the first uint of each instance changed since last frame, another one, half the buffer later,
 * those new at their offset; only pages marked last frame or this frame are rewritten. Render thread only.
 */
final class ObjectHistory {
    private final GlSlabArena arena;
    private @Nullable ResizableStorageBuffer buffer;
    private @Nullable ResizableStorageBuffer moved;
    private final WrittenRanges written = new WrittenRanges();
    // Pages are 32 instances of whole uints, so each starts on a bit word: (word, strideUints, moved, fresh) this
    // frame, (word, words) last frame.
    private final IntArrayList markedPages = new IntArrayList();
    private final IntArrayList lastMarkedPages = new IntArrayList();
    private final IntOpenHashSet rewritten = new IntOpenHashSet();
    private @Nullable MemoryBlock scratch;

    ObjectHistory(GlSlabArena arena) {
        this.arena = arena;
    }

    /**
     * Before any of this frame's object uploads; {@code false} (and nothing retained) unless {@code keep}.
     */
    boolean begin(boolean keep, ObjectStorage storage) {
        if (!keep) {
            delete();
            return false;
        }
        ResizableStorageBuffer objects = storage.objectBuffer;
        boolean whole = buffer == null;
        if (whole) {
            buffer = new ResizableStorageBuffer();
            moved = new ResizableStorageBuffer();
        }
        if (buffer.capacity() < objects.capacity()) {
            buffer.ensureCapacity(objects.capacity());
        }
        long bitBytes = (objects.capacity() + 127) / 128 * Integer.BYTES * 2;
        if (moved.capacity() < bitBytes) {
            moved.ensureCapacity(bitBytes);
            GL45C.glClearNamedBufferSubData(moved.handle(), GL30C.GL_R32UI, 0, bitBytes, GL30C.GL_RED_INTEGER,
                    GL30C.GL_UNSIGNED_INT, (ByteBuffer) null);
            lastMarkedPages.clear();
        }
        if (whole) {
            if (storage.bytesUsed() > 0) {
                GL45C.glCopyNamedBufferSubData(objects.handle(), buffer.handle(), 0, 0, storage.bytesUsed());
            }
        } else {
            written.copy(objects.handle(), buffer.handle());
        }
        markedPages.clear();
        return true;
    }

    void record(long offset, long size) {
        written.record(offset, size);
    }

    /**
     * Instances new at their object offset since their page's last upload (added, revealed, stolen, merged): their
     * previous-frame data is this frame's.
     */
    void fresh(long sourceAddress, long dstByteOffset, long byteSize) {
        arena.enqueue(sourceAddress, dstByteOffset, byteSize, buffer.handle());
    }

    /**
     * Of the page at {@code pageByteOffset}, {@code moved}: the instances written since last frame at an unchanged
     * offset; {@code fresh}: those new at theirs.
     */
    void mark(long pageByteOffset, int strideUints, int moved, int fresh) {
        markedPages.add((int) (pageByteOffset >>> 7));
        markedPages.add(strideUints);
        markedPages.add(moved);
        markedPages.add(fresh);
    }

    /**
     * After this frame's object uploads, before {@code staging} flushes: the bits of every page marked last frame or
     * this frame.
     */
    void uploadMoved(StagingBuffer staging) {
        rewritten.clear();
        for (int i = 0; i < markedPages.size(); i += 4) {
            rewritten.add(markedPages.getInt(i));
        }
        for (int i = 0; i < lastMarkedPages.size(); i += 2) {
            int word = lastMarkedPages.getInt(i);
            if (!rewritten.contains(word)) {
                int words = lastMarkedPages.getInt(i + 1);
                uploadBits(staging, word, words, 0);
                uploadBits(staging, word + noPastWords(), words, 0);
            }
        }
        lastMarkedPages.clear();
        for (int i = 0; i < markedPages.size(); i += 4) {
            int word = markedPages.getInt(i);
            int strideUints = markedPages.getInt(i + 1);
            uploadBits(staging, word, strideUints, markedPages.getInt(i + 2));
            uploadBits(staging, word + noPastWords(), strideUints, markedPages.getInt(i + 3));
            lastMarkedPages.add(word);
            lastMarkedPages.add(strideUints);
        }
    }

    // One page's words of either set: as many as its instances' stride in uints.
    private void uploadBits(StagingBuffer staging, int word, int strideUints, int mask) {
        long bytes = (long) strideUints * Integer.BYTES;
        long ptr = scratch(bytes);
        MemoryUtil.memSet(ptr, 0, bytes);
        for (int bits = mask; bits != 0; bits &= bits - 1) {
            int uint = Integer.numberOfTrailingZeros(bits) * strideUints;
            long at = ptr + (long) (uint >>> 5) * Integer.BYTES;
            MemoryUtil.memPutInt(at, MemoryUtil.memGetInt(at) | 1 << (uint & 31));
        }
        staging.enqueueCopy(ptr, bytes, moved.handle(), (long) word * Integer.BYTES);
    }

    /**
     * The moved and no-past bits, 0 while no history is kept.
     */
    int movedHandle() {
        return moved == null ? 0 : moved.handle();
    }

    /**
     * Words from an instance's moved bit to its no-past bit; {@code guest_indirect.vert} takes it from the length.
     */
    int noPastWords() {
        return moved == null ? 0 : (int) (moved.capacity() / (2 * Integer.BYTES));
    }

    /**
     * At {@link BufferBindings#HISTORY_INSTANCE} and {@link BufferBindings#HISTORY_MOVED}; this frame's objects for
     * both when no history is kept (either path then sees no motion of its own).
     */
    void bind(ResizableStorageBuffer objects) {
        ResizableStorageBuffer history = buffer == null ? objects : buffer;
        ResizableStorageBuffer bits = moved == null ? objects : moved;
        GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, BufferBindings.HISTORY_INSTANCE, history.handle(), 0,
                history.capacity());
        GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, BufferBindings.HISTORY_MOVED, bits.handle(), 0,
                bits.capacity());
    }

    void delete() {
        if (buffer != null) {
            buffer.delete();
            buffer = null;
            moved.delete();
            moved = null;
        }
        if (scratch != null) {
            scratch.free();
            scratch = null;
        }
        written.clear();
        markedPages.clear();
        lastMarkedPages.clear();
    }

    private long scratch(long bytes) {
        if (scratch == null) {
            scratch = MemoryBlock.malloc(Math.max(bytes, 1024));
        } else if (scratch.size() < bytes) {
            scratch = scratch.realloc(bytes);
        }
        return scratch.ptr();
    }
}
