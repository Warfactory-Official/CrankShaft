package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.backend.compile.ComputePrograms;

import java.util.function.LongConsumer;

/**
 * The heap buffer and the commands over it. Render thread.
 *
 * <p>A frame clears and uploads first, then dispatches in steps separated by {@link #barrier}. Offsets and sizes are in
 * bytes.</p>
 */
public abstract class ComputeDevice {
    /**
     * Distance between two dispatches' arguments, the largest uniform offset alignment either API allows.
     */
    public static final int ARGS_STRIDE = 256;

    /**
     * 0 before the first {@link #ensureHeap}.
     */
    public abstract long heapBytes();

    /**
     * Grows the heap to at least {@code bytes}, keeping its contents.
     */
    protected abstract void ensureHeap(long bytes);

    protected abstract void clear(long offset, long bytes);

    /**
     * Snapshots {@code bytes} at {@code source}. Uploads are unordered among themselves, but follow the clears.
     */
    protected abstract void upload(long source, long offset, long bytes);

    /**
     * Later uploads overwrite earlier ones.
     */
    protected abstract void orderUploads();

    /**
     * Whether culls take a block's visible slots from page descriptors, which {@link #publish} writes. Otherwise they
     * read the visibility words, and {@link #publish} runs only for motion.
     */
    protected boolean describesPages() {
        return true;
    }

    /**
     * Whether {@link #publish} also writes the instances' moved and no-past bits.
     */
    protected boolean tracksMotion() {
        return false;
    }

    /**
     * What one moved bit stands for: an instance's bit is that of its first unit.
     */
    protected int movedUnitBytes() {
        return Integer.BYTES;
    }

    /**
     * Words from an instance's moved bit to its no-past bit.
     */
    protected int noPastWords() {
        return 0;
    }

    /**
     * Before any of the frame's writes. {@code keep}: retain what draws read last frame.
     */
    protected void beginHistory(boolean keep, GpuHeap heap) {
    }

    /**
     * What draws read this frame also stands for what they read last frame.
     */
    protected void resetHistory() {
    }

    /**
     * A range draws may read, written this frame. {@code fresh}: newly allocated, so its past is its present.
     */
    protected void recordHistory(long offset, long bytes, boolean fresh) {
    }

    /**
     * @param args {@code count} argument blocks, {@link #ARGS_STRIDE} apart
     */
    protected abstract void beginDispatches(long args, int count);

    protected abstract void dispatch(ComputePrograms.Build program, int args, int groupsX, int groupsY, int groupsZ);

    protected abstract void dispatchIndirect(ComputePrograms.Build program, int args, long groupsOffset);

    /**
     * {@link #dispatch} with the page descriptors, if any, in place of the instances, and both sets of bits while
     * motion is tracked.
     */
    protected abstract void publish(ComputePrograms.Build program, int args, int groups);

    /**
     * Later dispatches see everything written so far. {@code last}: so do buffer copies and every stage of a draw.
     */
    protected abstract void barrier(boolean last);

    /**
     * Ends the frame's commands, whether or not there were any.
     */
    protected abstract void end();

    /**
     * Reads what every command so far leaves behind. Waits for the GPU only if there were any since the last call.
     */
    protected abstract void read(long offset, long bytes, LongConsumer consumer);

    /**
     * Frees what {@link #read} retained.
     */
    protected abstract void endReads();

    protected abstract void delete();
}
