package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.api.compute.GpuMemory;
import dev.engine_room.flywheel.api.compute.InstanceBlock;
import net.minecraft.util.Mth;
import org.lwjgl.system.MemoryUtil;

import static dev.engine_room.flywheel.backend.engine.EngineConstants.PAGE_SIZE;

/**
 * A header in the heap, which shaders store through, over the pages {@link BlockSlots} places. The header is capacity,
 * stride, then per page its base uint, descriptor slot, visibility word and last frame's visibility word.
 */
public final class InstanceBlockImpl implements InstanceBlock {
    private static final int HEADER_UINTS = 2;

    private final ComputeScheduler scheduler;
    private final Slots slots;
    private BlockSlots placement;
    private int capacity;
    private GpuMemoryImpl header;
    /**
     * The {@link BlockSlots#version} the header was written for.
     */
    private int headerVersion = -1;
    /**
     * Whether last frame's visibility words are those of last frame, for the slots' present meaning.
     */
    private boolean past;
    private boolean deleted;

    InstanceBlockImpl(ComputeScheduler scheduler, int capacity, Slots slots) {
        this.scheduler = scheduler;
        this.slots = slots;
        allocate(capacity);
    }

    private void allocate(int capacity) {
        this.capacity = capacity;
        header = scheduler.heap().allocate(1, HEADER_UINTS + 4 * pageCount(), GpuMemory.Usage.DEVICE);
        headerVersion = -1;
        past = false;
    }

    /**
     * Dispatches recorded this frame may still store through a header that was never written: it gets a spare page.
     */
    private void abandonHeader() {
        if (headerVersion == -1) scheduler.abandon(new Unplaced(header, capacity, pageCount(), placement));
        header.delete();
    }

    /**
     * From the draw manager creating the block's instancer.
     */
    public void placement(BlockSlots placement) {
        this.placement = placement;
    }

    public Slots slots() {
        return slots;
    }

    public boolean deleted() {
        return deleted;
    }

    /**
     * At least one, so that a block without slots still has an instancer to grow.
     */
    public int pageCount() {
        return Math.max(1, Mth.positiveCeilDiv(capacity, PAGE_SIZE));
    }

    /**
     * After an origin change last frame's instances are no past of this frame's.
     */
    public void resetMotionHistory() {
        past = false;
    }

    boolean drawn() {
        return placement.drawn();
    }

    void assignPages() {
        placement.assign();
    }

    /**
     * The heap address of the visibility words, one per page.
     */
    public int visibilityAddress() {
        return header.address() + HEADER_UINTS + 2 * pageCount();
    }

    long visibilityOffset() {
        return (long) visibilityAddress() * Integer.BYTES;
    }

    long visibilityBytes() {
        return (long) pageCount() * Integer.BYTES;
    }

    /**
     * After the frame's page assignments.
     *
     * @return whether they changed
     */
    boolean refresh() {
        if (headerVersion == placement.version()) return false;
        headerVersion = placement.version();
        past = false;
        int pages = pageCount();
        header.upload(0, HEADER_UINTS + 2 * pages, ptr -> {
            MemoryUtil.memPutInt(ptr, capacity);
            MemoryUtil.memPutInt(ptr + 4, placement.strideUints());
            ptr += HEADER_UINTS * Integer.BYTES;
            for (int page = 0; page < pages; page++) {
                MemoryUtil.memPutInt(ptr + (long) page * Integer.BYTES, (int) (placement.pageOffset(page) >>> 2));
                MemoryUtil.memPutInt(ptr + (long) (pages + page) * Integer.BYTES, placement.pageSlot(page));
            }
        });
        return true;
    }

    /**
     * After {@link #refresh}: hides every slot, and forgets last frame's unless {@code motion} was published for them.
     */
    void clear(ComputeDevice device, boolean motion) {
        boolean keep = past;
        past = motion && slots == Slots.OBJECTS && drawn();
        // A fresh header is zero already.
        if (!header.fresh) device.clear(visibilityOffset(), past && !keep ? 2 * visibilityBytes() : visibilityBytes());
    }

    /**
     * This block's entries of the list {@code publish_blocks.comp} walks.
     */
    long writePages(long ptr, int movedUnitBytes) {
        int visibility = visibilityAddress();
        int pages = pageCount();
        int stride = placement.strideUints() * Integer.BYTES / movedUnitBytes;
        for (int page = 0; page < pages; page++) {
            MemoryUtil.memPutInt(ptr, visibility + page);
            MemoryUtil.memPutInt(ptr + 4, slots == Slots.OBJECTS ? visibility + pages + page : 0);
            MemoryUtil.memPutInt(ptr + 8, placement.pageSlot(page));
            MemoryUtil.memPutInt(ptr + 12, (int) (placement.pageOffset(page) / movedUnitBytes >>> 5));
            MemoryUtil.memPutInt(ptr + 16, stride);
            ptr += ComputeScheduler.PAGE_ENTRY_BYTES;
        }
        return ptr;
    }

    /**
     * A header given up before its block had pages.
     */
    static final class Unplaced {
        private final GpuMemoryImpl header;
        private final int capacity;
        private final int pages;
        private final BlockSlots placement;
        private int base;

        private Unplaced(GpuMemoryImpl header, int capacity, int pages, BlockSlots placement) {
            this.header = header;
            this.capacity = capacity;
            this.pages = pages;
            this.placement = placement;
        }

        void assign() {
            base = (int) (placement.sparePage() >>> 2);
        }

        void write() {
            header.upload(0, HEADER_UINTS + pages, ptr -> {
                MemoryUtil.memPutInt(ptr, capacity);
                MemoryUtil.memPutInt(ptr + 4, placement.strideUints());
                for (int page = 0; page < pages; page++) {
                    MemoryUtil.memPutInt(ptr + (long) (HEADER_UINTS + page) * Integer.BYTES, base);
                }
            });
        }
    }

    @Override
    public int address() {
        return header.address();
    }

    @Override
    public int capacity() {
        return capacity;
    }

    @Override
    public void resize(int capacity) {
        if (capacity == this.capacity) return;
        abandonHeader();
        allocate(capacity);
        scheduler.resized();
    }

    @Override
    public void delete() {
        if (deleted) return;
        deleted = true;
        abandonHeader();
        scheduler.remove(this);
    }
}
