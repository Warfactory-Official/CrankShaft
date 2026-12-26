package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.lib.math.MoreMath;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

import static dev.engine_room.flywheel.backend.engine.EngineConstants.*;

public abstract class AbstractObjectStorage {
    public static final int INVALID_PAGE = -1;
    public static final int DESCRIPTOR_SIZE_BYTES = Integer.BYTES * 4;

    private final Int2ObjectOpenHashMap<IntArrayList> freeSlots = new Int2ObjectOpenHashMap<>();
    // Slot and page size.
    private final IntArrayList freedBlockPages = new IntArrayList();
    private long[] slotBaseByte = new long[64];
    private int slotCount;
    private long bytesUsed;

    public int pageSlotCount() {
        return slotCount;
    }

    public long bytesUsed() {
        return bytesUsed;
    }

    public Mapping createMapping(InstanceType<?> type) {
        return new Mapping(type, false);
    }

    /**
     * Pages that shaders store to: once freed, nothing takes them before {@link #releaseBlockPages}.
     */
    Mapping createBlockMapping(InstanceType<?> type) {
        return new Mapping(type, true);
    }

    /**
     * After the frame's dispatches, which may have been recorded before their block lost its pages.
     */
    void releaseBlockPages() {
        for (int i = 0; i < freedBlockPages.size(); i += 2) {
            addFree(freedBlockPages.getInt(i), freedBlockPages.getInt(i + 1));
        }
        freedBlockPages.clear();
    }

    private int allocPage(int pageBytes) {
        IntArrayList free = freeSlots.get(pageBytes);
        if (free != null && !free.isEmpty()) {
            return free.removeInt(free.size() - 1);
        }
        int slot = slotCount++;
        if (slot >= slotBaseByte.length) {
            slotBaseByte = Arrays.copyOf(slotBaseByte, slotBaseByte.length * 2);
        }
        slotBaseByte[slot] = bytesUsed;
        bytesUsed += pageBytes;
        ensureCapacities(bytesUsed, slotCount);
        return slot;
    }

    private void freePage(int slot, int pageBytes, boolean block) {
        writeDescriptor(slot, 0, 0, 0, 0);
        if (block) {
            freedBlockPages.add(slot);
            freedBlockPages.add(pageBytes);
        } else {
            addFree(slot, pageBytes);
        }
    }

    private void addFree(int slot, int pageBytes) {
        freeSlots.computeIfAbsent(pageBytes, _ -> new IntArrayList())
                 .add(slot);
    }

    protected abstract void ensureCapacities(long objectBytes, int slotCount);

    protected abstract void writeDescriptor(int slot, int modelIndex, int validBits, int baseUint, int typeInfo);

    public abstract void delete();

    public final class Mapping {
        private static final int[] EMPTY_ALLOCATION = new int[0];

        private final int typeInfo;
        private final int strideUints;
        private final int pageBytes;
        private final boolean block;
        private int[] pages = EMPTY_ALLOCATION;
        private int slotVersion;

        private Mapping(InstanceType<?> type, boolean block) {
            this.block = block;
            long strideBytes = MoreMath.align4(type.layout()
                                                   .byteSize());
            strideUints = (int) (strideBytes >> 2);
            if (strideUints >= 1 << 16) {
                throw new IllegalArgumentException("Instance stride too large for typeInfo packing: " + strideBytes);
            }
            typeInfo = InstanceTypeIds.id(type) | (strideUints << 16);
            pageBytes = (int) (PAGE_SIZE * strideBytes);
        }

        public void updatePage(int index, int modelIndex, int validBits) {
            if (validBits == 0) {
                holePunch(index);
                return;
            }
            int slot = pages[index];
            if (slot == INVALID_PAGE) {
                slot = allocPage(pageBytes);
                pages[index] = slot;
                slotVersion++;
            }
            writeDescriptor(slot, modelIndex, validBits, (int) (slotBaseByte[slot] >> 2), typeInfo);
        }

        /**
         * Points the page's descriptor at {@code modelIndex} with every instance invalid until the GPU says otherwise.
         */
        void hidePage(int index, int modelIndex) {
            int slot = pages[index];
            writeDescriptor(slot, modelIndex, 0, (int) (slotBaseByte[slot] >> 2), typeInfo);
        }

        private void holePunch(int index) {
            int slot = pages[index];
            if (slot != INVALID_PAGE) {
                freePage(slot, pageBytes, block);
                pages[index] = INVALID_PAGE;
                slotVersion++;
            }
        }

        public void updateCount(int newLength) {
            int oldLength = pages.length;
            if (oldLength > newLength) {
                for (int i = oldLength - 1; i >= newLength; i--) {
                    holePunch(i);
                }
                pages = Arrays.copyOf(pages, newLength);
            } else if (oldLength < newLength) {
                pages = Arrays.copyOf(pages, newLength);
                for (int i = oldLength; i < newLength; i++) {
                    pages[i] = allocPage(pageBytes);
                    writeDescriptor(pages[i], 0, 0, 0, 0);
                }
            }
            if (oldLength != newLength) {
                slotVersion++;
            }
        }

        public int pageCount() {
            return pages.length;
        }

        public long page2ByteOffset(int index) {
            int slot = pages[index];
            return slot == INVALID_PAGE ? -1 : slotBaseByte[slot];
        }

        /**
         * The descriptor slot of the page, {@link #INVALID_PAGE} without one.
         */
        public int pageSlot(int index) {
            return pages[index];
        }

        /**
         * Changes whenever a page's slot does.
         */
        public int slotVersion() {
            return slotVersion;
        }

        public void delete() {
            for (int slot : pages) {
                if (slot != INVALID_PAGE) {
                    freePage(slot, pageBytes, block);
                }
            }
            pages = EMPTY_ALLOCATION;
        }

        public int objectIndex2UintOffset(int objectIndex) {
            int slot = pages[objectIndex >> LOG_2_PAGE_SIZE];
            return (int) (slotBaseByte[slot] >> 2) + (objectIndex & PAGE_MASK) * strideUints;
        }
    }
}
