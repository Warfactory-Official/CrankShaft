package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.engine.compute.GpuHeap;
import org.lwjgl.opengl.GL45C;

import java.util.Arrays;

/**
 * The ranges of a buffer written this frame. Copying them into last frame's version of the buffer before the next
 * writes brings it one frame forward: any range copied then still holds that frame's data, so runs merge across short
 * gaps.
 */
public final class WrittenRanges {
    private static final long MERGE_GAP = 4096;
    // Buffer offset << SIZE_BITS | size.
    private static final int SIZE_BITS = 24;
    private static final long SIZE_MASK = (1L << SIZE_BITS) - 1;

    private long[] ranges = new long[64];
    private int count;
    private int next;
    private long runStart;
    private long runEnd;

    public void record(long offset, long size) {
        // Larger ranges take several entries, a multiple of 4 bytes each.
        for (; size > SIZE_MASK; offset += 1L << SIZE_BITS - 1, size -= 1L << SIZE_BITS - 1) {
            add(offset, 1L << SIZE_BITS - 1);
        }
        add(offset, size);
    }

    private void add(long offset, long size) {
        if (count == ranges.length) {
            ranges = Arrays.copyOf(ranges, count * 2);
        }
        ranges[count++] = offset << SIZE_BITS | size;
    }

    /**
     * Copies the ranges to the same offsets of the GL buffer {@code target} and forgets them.
     */
    public void copy(int source, int target) {
        sort();
        while (nextRun()) GL45C.glCopyNamedBufferSubData(source, target, runStart, runStart, runEnd - runStart);
        clear();
    }

    /**
     * Hands every range to copy to {@code copy} and forgets them.
     */
    public void copy(GpuHeap.RangeConsumer copy) {
        sort();
        while (nextRun()) copy.accept(runStart, runEnd - runStart);
        clear();
    }

    private void sort() {
        Arrays.sort(ranges, 0, count);
        next = 0;
    }

    private boolean nextRun() {
        if (next == count) return false;
        long range = ranges[next++];
        runStart = range >>> SIZE_BITS;
        runEnd = runStart + (range & SIZE_MASK);
        while (next < count && (ranges[next] >>> SIZE_BITS) <= runEnd + MERGE_GAP) {
            range = ranges[next++];
            runEnd = Math.max(runEnd, (range >>> SIZE_BITS) + (range & SIZE_MASK));
        }
        return true;
    }

    public void clear() {
        count = 0;
    }
}
