package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.util.AtomicBitSet;
import dev.engine_room.flywheel.lib.math.MoreMath;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static dev.engine_room.flywheel.backend.engine.EngineConstants.*;

public class IndirectInstancer<I extends Instance> extends AbstractInstancer<I> {
    private static final InstancePage<?>[] EMPTY_PAGES = new InstancePage<?>[0];
    private static final VarHandle INSTANCE_COUNT;
    private static final VarHandle VALID;
    private static final VarHandle FRESH;
    private static final VarHandle CHANGED;

    static {
        var lookup = MethodHandles.lookup();
        try {
            INSTANCE_COUNT = lookup.findVarHandle(IndirectInstancer.class, "instanceCount", int.class);
            VALID = lookup.findVarHandle(InstancePage.class, "valid", int.class);
            FRESH = lookup.findVarHandle(InstancePage.class, "fresh", int.class);
            CHANGED = lookup.findVarHandle(InstancePage.class, "changed", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final long instanceStride;
    private final List<IndirectDraw> associatedDraws = new ArrayList<>();
    private final Vector4fc boundingSphere;
    private final boolean noOcclusionCull;
    private final int modelVertexCount;
    // Only the published prefix owns pages. Growing the table preserves that prefix until clear or delete.
    private volatile InstancePage<I>[] pages = emptyPages();
    private volatile int pageCount;
    private volatile int instanceCount;
    /**
     * The set of pages whose count changed and thus need their descriptor re-uploaded.
     */
    private final AtomicBitSet validityChanged = new AtomicBitSet();
    /**
     * The set of pages whose content changed and thus need their instances re-uploaded.
     * Note that we don't re-upload for deletions, as the memory becomes invalid and masked out by the validity bits.
     */
    // Page zero is the entire instancer for small models. Workers only raise the flag,
    // and the render thread clears it after their join. Higher pages share a sparse set.
    private boolean firstPageChanged;
    private boolean carryFirstPage;
    private final AtomicBitSet contentsChanged = new AtomicBitSet();
    /**
     * The set of pages that are entirely full.
     * We scan the clear bits of this set when trying to add an instance.
     */
    private final AtomicBitSet fullPages = new AtomicBitSet();
    /**
     * The set of mergable pages. A page is mergeable if it is not empty and has 16 or fewer instances.
     * These constraints are set so that we can guarantee that merging two pages leaves one entirely empty,
     * but we also don't want to waste work merging into pages that are already empty.
     */
    private final AtomicBitSet mergeablePages = new AtomicBitSet();
    private final AtomicBitSet carriedPages = new AtomicBitSet();
    private final SlabFactory slabFactory;
    public AbstractObjectStorage.Mapping mapping;
    /**
     * Whether the culls keep visible instances in page order, for draws that blend in submission order, or
     * {@link #reversed}.
     */
    boolean ordered;
    /**
     * With {@link #ordered}: from the last slot to the first.
     */
    boolean reversed;
    int orderedPageOffset = -1;
    int orderedPageVersion = -1;
    private int modelIndex = -1;
    private int baseInstance = -1;
    private @Nullable Slab slabBuffer;
    private int slabPages;
    // Whether InstancePage#setChanged records indices; set at each upload for the next frame.
    private boolean tracksMoves;

    public IndirectInstancer(InstancerKey<I> key, Recreate<I> recreate, SlabFactory slabFactory) {
        super(key, recreate);
        instanceStride = MoreMath.align4(type.layout()
                                             .byteSize());
        boundingSphere = key.model().boundingSphere();
        noOcclusionCull = key.model()
                             .meshes()
                             .stream()
                             .anyMatch(mesh -> mesh.material()
                                                   .depthTest() == DepthTest.OFF);
        modelVertexCount = key.model()
                              .meshes()
                              .stream()
                              .mapToInt(mesh -> mesh.mesh()
                                                    .vertexCount())
                              .sum();
        this.slabFactory = slabFactory;
    }

    @SuppressWarnings("unchecked")
    private static <I extends Instance> InstancePage<I>[] emptyPages() {
        return (InstancePage<I>[]) EMPTY_PAGES;
    }

    @SuppressWarnings("unchecked")
    private static <I extends Instance> I[] instanceArray() {
        return (I[]) new Instance[PAGE_SIZE];
    }

    @SuppressWarnings("unchecked")
    private static <I extends Instance> InstanceHandleImpl<I>[] handleArray() {
        return new InstanceHandleImpl[PAGE_SIZE];
    }

    @Nullable
    public static IndirectInstancer<?> fromState(InstanceHandleImpl.State<?> handle) {
        if (handle instanceof InstancePage<?> instancer) {
            return instancer.parent;
        }
        return null;
    }

    private static boolean isFull(int valid) {
        return valid == 0xFFFFFFFF;
    }

    private static boolean isEmpty(int valid) {
        return valid == 0;
    }

    private static boolean isMergeable(int valid) {
        return !isEmpty(valid) && Integer.bitCount(valid) <= 16;
    }

    public void addDraw(IndirectDraw draw) {
        associatedDraws.add(draw);
    }

    public List<IndirectDraw> draws() {
        return associatedDraws;
    }

    /**
     * After the last {@link #addDraw}: a block sorted by view depth lists its slots from near to far for the
     * order-independent insert, unless a draw needs submission order.
     */
    void listNearFirst() {
        if (ordered) return;
        for (var draw : associatedDraws) reversed |= draw.sortedOrderIndependent();
        ordered = reversed;
    }

    void map(AbstractObjectStorage storage) {
        mapping = storage.createMapping(type);
    }

    public void update(int modelIndex, int baseInstance) {
        this.baseInstance = baseInstance;

        var sameModelIndex = this.modelIndex == modelIndex;
        if (sameModelIndex && validityChanged.isEmpty()) {
            return;
        }

        this.modelIndex = modelIndex;

        int count = pageCount;
        var pages = this.pages;
        mapping.updateCount(count);

        if (sameModelIndex) {
            for (int page = validityChanged.nextSetBit(0); page >= 0 && page < count;
                 page = validityChanged.nextSetBit(page + 1)) {
                mapping.updatePage(page, modelIndex, pages[page].valid);
            }
        } else {
            // Need to update all pages since the model index changed.
            for (int i = 0; i < count; i++) {
                mapping.updatePage(i, modelIndex, pages[i].valid);
            }
        }

        validityChanged.clear();
    }

    protected final void updateIndices(int modelIndex, int baseInstance) {
        this.modelIndex = modelIndex;
        this.baseInstance = baseInstance;
    }

    public void writeModel(long ptr) {
        MemoryUtil.memPutInt(ptr, 0); // instanceCount - to be incremented by the cull shader
        MemoryUtil.memPutInt(ptr + 4, baseInstance); // baseInstance
        MemoryUtil.memPutInt(ptr + 8, environment.matrixIndex() | (noOcclusionCull ? Integer.MIN_VALUE : 0)
                | (ordered ? 1 << 30 : 0));
        MemoryUtil.memPutFloat(ptr + 12, boundingSphere.x()); // boundingSphere
        MemoryUtil.memPutFloat(ptr + 16, boundingSphere.y());
        MemoryUtil.memPutFloat(ptr + 20, boundingSphere.z());
        MemoryUtil.memPutFloat(ptr + 24, boundingSphere.w());
    }

    public void uploadInstances(SlabPageCopier copier) {
        uploadInstances(copier, false, null);
    }

    /**
     * {@code history}: receives this upload's fresh and moved instances; {@code null} drops them.
     */
    void uploadInstances(SlabPageCopier copier, @Nullable ObjectHistory history) {
        uploadInstances(copier, false, history);
    }

    public void uploadInstances(SlabPageCopier copier, boolean carry) {
        uploadInstances(copier, carry, null);
    }

    private void markPageChanged(int page) {
        if (page == 0) {
            if (!firstPageChanged) {
                firstPageChanged = true;
            }
        } else {
            contentsChanged.set(page);
        }
    }

    private void uploadInstances(SlabPageCopier copier, boolean carry, @Nullable ObjectHistory history) {
        // Writes before history was kept have no per-instance tracking.
        boolean tracked = tracksMoves;
        boolean keepHistory = history != null;
        if (tracked != keepHistory) {
            tracksMoves = keepHistory;
        }
        boolean first = firstPageChanged;
        if (carry) {
            first |= carryFirstPage;
            carryFirstPage = firstPageChanged;
        }
        int count = pageCount;
        if (count > 1 && carry) {
            contentsChanged.includePrevious(carriedPages);
        }
        if (!first && count == 1) {
            return;
        }
        int next = first ? 0 : contentsChanged.nextSetBit(1);
        if (next < 0) {
            return;
        }

        var pages = this.pages;
        prepareUpload(pages, count);
        int mapped = mapping.pageCount();
        if (first && mapped > 0) {
            firstPageChanged = false;
            uploadPage(pages[0], copier, history, tracked);
            if (count == 1) {
                return;
            }
            next = contentsChanged.nextSetBit(1);
        }

        // Pages added after the mapping update stay dirty until they get a slot.
        while (next >= 0 && next < mapped) {
            uploadPage(pages[next], copier, history, tracked);
            next = contentsChanged.nextSetBit(next + 1);
        }
        if (next < 0) {
            contentsChanged.clear();
        } else {
            contentsChanged.clear(0, mapped);
        }
    }

    private void uploadPage(InstancePage<I> page, SlabPageCopier copier, @Nullable ObjectHistory history, boolean tracked) {
        long baseByte = mapping.page2ByteOffset(page.pageNo);
        // Visual updates and page merges have joined. Plain clears avoid draining the
        // write-combining buffers between successive mapped uploads.
        int valid = page.valid;
        int fresh = page.fresh & valid;
        page.fresh = 0;
        int moved = 0;
        if (history != null) {
            int changed = tracked ? page.changed : -1;
            moved = changed & valid & ~fresh;
            page.changed = 0;
        }
        if (baseByte < 0 || valid == 0) {
            return;
        }
        // Port: culling consumes only valid slots; snapshots need the enclosing live range.
        int first = Integer.numberOfTrailingZeros(valid);
        int end = Integer.SIZE - Integer.numberOfLeadingZeros(valid);
        long offset = first * instanceStride;
        long source = page.slabPtr;
        copier.copyPage(source + offset, baseByte + offset, (end - first) * instanceStride);
        if (history == null) return;
        for (int left = fresh; left != 0; ) {
            int start = Integer.numberOfTrailingZeros(left);
            int run = Integer.numberOfTrailingZeros(~(left >>> start));
            long runOffset = start * instanceStride;
            history.fresh(source + runOffset, baseByte + runOffset, run * instanceStride);
            left &= ~(int) (((1L << run) - 1) << start);
        }
        if ((moved | fresh) != 0) history.mark(baseByte, (int) (instanceStride >> 2), moved, fresh);
    }

    private void prepareUpload(InstancePage<I>[] pages, int count) {
        if (slabBuffer == null) {
            slabBuffer = slabFactory.create((long) PAGE_SIZE * instanceStride, INITIAL_BUFFER_PAGES);
        }
        slabBuffer.releaseRetired();
        // Pages only append between clears. Existing pointers change only when the slab moves.
        if (slabPages == count) {
            return;
        }
        if (slabBuffer.ensureCapacity(count)) {
            for (int i = 0; i < slabPages; i++) {
                pages[i].slabPtr = slabBuffer.ptrForPage(i);
            }
        }
        long pageBytes = (long) PAGE_SIZE * instanceStride;
        for (int i = slabPages; i < count; i++) {
            InstancePage<I> page = pages[i];
            long mappedPtr = slabBuffer.ptrForPage(i);
            MemoryUtil.memCopy(page.slabPtr, mappedPtr, pageBytes);
            FlwMemoryTracker.free(page.slabPtr);
            FlwMemoryTracker._freeCpuMemory(pageBytes);
            page.slabPtr = mappedPtr;
            page.transient_ = false;
        }
        slabPages = count;
    }

    @Override
    public void resetMotionHistory() {
        for (int i = 0; i < pageCount; i++) {
            var page = pages[i];
            page.fresh = page.valid;
        }
    }

    @Override
    public void parallelUpdate() {
        int count = pageCount;
        var pages = this.pages;

        // Clear the tail so we don't have to worry about out of bounds access.
        mergeablePages.clear(count, mergeablePages.currentCapacity());

        int page = 0;
        while (mergeablePages.cardinality() > 1) {
            page = mergeablePages.nextSetBit(page);
            if (page < 0) {
                break;
            }

            // Find the next mergeable page.
            int next = mergeablePages.nextSetBit(page + 1);
            if (next < 0) {
                break;
            }

            // Try to merge the pages.
            pages[page].takeFrom(pages[next]);
        }
    }

    @Override
    public void delete() {
        for (IndirectDraw draw : draws()) {
            draw.delete();
        }

        disposePages();
        freeGlResources();

        if (mapping != null) {
            mapping.delete();
            mapping = null;
        }
    }

    public int modelIndex() {
        return modelIndex;
    }

    public int baseInstance() {
        return baseInstance;
    }

    public int local2ObjectUintOffset(int instanceIndex) {
        return mapping.objectIndex2UintOffset(instanceIndex);
    }

    @Override
    public I createInstance() {
        var handle = new InstanceHandleImpl<I>(null);
        I instance = type.create(handle);

        addInner(instance, handle, 0);

        trackFaces(instance);

        return instance;
    }

    @Override
    public InstanceHandleImpl.State<I> revealInstance(InstanceHandleImpl<I> handle, I instance, long source) {
        addInner(instance, handle, source);
        return handle.state;
    }

    @Override
    protected void moveInstance(@Nullable I instance) {
        if (instance == null) {
            return;
        }

        var instanceHandle = instance.handle();

        if (!(instanceHandle instanceof InstanceHandleImpl<?>)) {
            // UB: do nothing
            return;
        }

        // Should InstanceType have an isInstance method?
        @SuppressWarnings("unchecked") var handle = (InstanceHandleImpl<I>) instanceHandle;
        if (instance.type() != type) throw new IllegalArgumentException("Instance type migration");

        // Not allowed to steal deleted instances.
        if (handle.state instanceof InstanceHandleImpl.Deleted) {
            return;
        }
        // No need to steal if the instance will recreate to us.
        if (handle.state instanceof InstanceHandleImpl.Hidden<I> hidden && recreate.equals(hidden.recreate())) {
            return;
        }

        // FIXME: in theory there could be a race condition here if the instance
        //  is somehow being stolen by 2 different instancers between threads.
        //  That seems kinda impossible so I'm fine leaving it as is for now.

        // Add the instance to this instancer.
        if (handle.state instanceof InstancePage<?> other) {
            if (other.parent == this) {
                return;
            }

            int previousIndex = handle.index;
            long source = other.slabPtrAt(previousIndex);

            addInner(instance, handle, source);
            other.setDeleted(previousIndex);
        } else if (handle.state instanceof InstanceHandleImpl.Hidden<I> hidden) {
            hidden.retarget(recreate);
        }
    }

    private void addInner(I instance, InstanceHandleImpl<I> handle, long source) {
        while (true) {
            // Read the count first. A newer table also contains every page in this snapshot.
            int count = pageCount;
            var pages = this.pages;

            // First, try to find a page with space.
            for (int i = fullPages.nextClearBit(0); i < count; i = fullPages.nextClearBit(i + 1)) {
                // It may have been filled in while we were searching, but hopefully not.
                if (pages[i].add(instance, handle, source)) {
                    return;
                }
            }

            if (growPages(count).add(instance, handle, source)) {
                return;
            }
        }
    }

    // Serialize only growth so workers racing to append share one allocation, including its native storage.
    private synchronized InstancePage<I> growPages(int observedCount) {
        int count = pageCount;
        if (count != observedCount) {
            return pages[count - 1];
        }
        var table = pages;
        if (count == table.length) {
            table = Arrays.copyOf(table, Math.max(1, count * 2));
            pages = table;
        }
        var page = new InstancePage<>(this, count);
        table[count] = page;
        pageCount = count + 1;
        return page;
    }

    public int modelVertexCount() {
        return modelVertexCount;
    }

    public int strideUints() {
        return (int) (instanceStride >> 2);
    }

    @Override
    public int instanceCount() {
        return instanceCount;
    }

    private void disposePages() {
        int count = pageCount;
        var retired = pages;
        pageCount = 0;
        pages = emptyPages();
        for (int i = 0; i < count; i++) {
            retired[i].dispose();
        }
        slabPages = 0;
        firstPageChanged = false;
        carryFirstPage = false;
    }

    @Override
    public void clear() {
        disposePages();
        contentsChanged.clear();
        validityChanged.clear();
        fullPages.clear();
        mergeablePages.clear();
        carriedPages.clear();
    }

    private void freeGlResources() {
        if (slabBuffer != null) {
            slabBuffer.delete();
            slabBuffer = null;
        }
    }

    private static final class InstancePage<I extends Instance> implements InstanceHandleImpl.State<I> {
        private final IndirectInstancer<I> parent;
        private final int pageNo;
        private final I[] instances;
        // Handles are only read in #takeFrom. It would be nice to avoid tracking these at all.
        private final InstanceHandleImpl<I>[] handles;
        /**
         * A bitset describing which indices in the instances/handles arrays contain live instances.
         */
        private volatile int valid;
        /**
         * Indices whose occupant changed since the page's last upload.
         */
        private int fresh;
        /**
         * Indices passed to {@link #setChanged} since the page's last upload, while {@link #tracksMoves}.
         */
        private int changed;
        long slabPtr;
        boolean transient_;

        private InstancePage(IndirectInstancer<I> parent, int pageNo) {
            this.parent = parent;
            this.pageNo = pageNo;
            slabPtr = FlwMemoryTracker.calloc(PAGE_SIZE, parent.instanceStride);
            FlwMemoryTracker._allocCpuMemory(PAGE_SIZE * parent.instanceStride);
            transient_ = true;
            instances = instanceArray();
            handles = handleArray();
        }

        private void dispose() {
            if (transient_) {
                FlwMemoryTracker.free(slabPtr);
                FlwMemoryTracker._freeCpuMemory(PAGE_SIZE * parent.instanceStride);
                transient_ = false;
            }
        }

        /**
         * Attempt to add the given instance/handle to this page.
         *
         * @param instance The instance to add
         * @param handle   The instance's handle
         * @return true if the instance was added, false if the page is full
         */
        public boolean add(I instance, InstanceHandleImpl<I> handle, long source) {
            // Thread safety: we loop until we either win the race and add the given instance, or we
            // run out of space because other threads trying to add at the same time.
            while (true) {
                int currentValue = valid;
                if (isFull(currentValue)) {
                    // The page is full, must search elsewhere
                    return false;
                }

                // determine what the new long value will be after we set the appropriate bit.
                int index = Integer.numberOfTrailingZeros(~currentValue);

                int newValue = currentValue | (1 << index);

                // if no other thread has modified the value since we read it, we won the race and we are done.
                if (VALID.compareAndSet(this, currentValue, newValue)) {
                    instances[index] = instance;
                    handles[index] = handle;
                    long destination = slabPtr + (long) index * parent.instanceStride;
                    if (source == 0) parent.type.seed().accept(destination);
                    else MemoryUtil.memCopy(source, destination, parent.type.layout().byteSize());
                    FRESH.getAndBitwiseOr(this, 1 << index);

                    handle.state = this;
                    // Handle index is unique amongst all pages of this instancer.
                    handle.index = local2HandleIndex(index);

                    parent.markPageChanged(pageNo);
                    parent.validityChanged.set(pageNo);
                    // The page is now full, mark it so in the bitset.
                    // This is safe because only one bit position changes at a time.
                    if (isFull(newValue)) {
                        parent.fullPages.set(pageNo);
                    }
                    if (isMergeable(newValue)) {
                        parent.mergeablePages.set(pageNo);
                        if (parent.pageCount > 1) {
                            parent.requestCompaction();
                        }
                    }

                    INSTANCE_COUNT.getAndAdd(parent, 1);
                    parent.recreate.drawManager().instancePagesChanged();
                    return true;
                }
            }
        }

        private int local2HandleIndex(int index) {
            return (pageNo << LOG_2_PAGE_SIZE) + index;
        }

        @Override
        public InstanceHandleImpl.State<I> setChanged(int index) {
            if (parent.tracksMoves) {
                CHANGED.getAndBitwiseOr(this, 1 << (index & PAGE_MASK));
            }
            parent.markPageChanged(pageNo);
            return this;
        }

        @Override
        public long slabPtrAt(int index) {
            return slabPtr + (long) (index & PAGE_MASK) * parent.instanceStride;
        }

        @Override
        public InstanceHandleImpl.State<I> setDeleted(int index) {
            int localIndex = index % PAGE_SIZE;

            clear(localIndex);

            return InstanceHandleImpl.Deleted.instance();
        }

        @Override
        public InstanceHandleImpl.State<I> setVisible(InstanceHandleImpl<I> handle, int index, boolean visible) {
            if (visible) {
                return this;
            }

            int localIndex = index % PAGE_SIZE;

            var out = instances[localIndex];
            var hidden = new InstanceHandleImpl.Hidden<>(parent.recreate, out, handle, slabPtrAt(index));

            clear(localIndex);

            return hidden;
        }

        private void clear(int localIndex) {
            instances[localIndex] = null;
            handles[localIndex] = null;

            while (true) {
                int currentValue = valid;
                int newValue = currentValue & ~(1 << localIndex);

                if (VALID.compareAndSet(this, currentValue, newValue)) {
                    parent.validityChanged.set(pageNo);
                    if (isMergeable(newValue)) {
                        parent.mergeablePages.set(pageNo);
                        if (parent.pageCount > 1) {
                            parent.requestCompaction();
                        }
                    }
                    // Set full page last so that other threads don't race to set the other bitsets.
                    parent.fullPages.clear(pageNo);
                    parent.recreate.drawManager().instancePagesChanged();
                    if ((int) INSTANCE_COUNT.getAndAdd(parent, -1) == 1) {
                        parent.recreate.drawManager().instancerEmptied();
                    }
                    break;
                }
            }
        }

        /**
         * Only call this on 2 pages that are mergeable.
         *
         * @param other The page to take instances from.
         */
        private void takeFrom(InstancePage<I> other) {
            // Fill the holes in this page with instances from the other page.

            int valid = this.valid;

            if (isFull(valid)) {
                // We got filled after being marked mergeable, nothing to do
                parent.mergeablePages.clear(pageNo);
                return;
            }

            int otherValid = other.valid;

            for (int i = 0; i < PAGE_SIZE; i++) {
                int mask = 1 << i;

                // Find set bits in the other page.
                if ((otherValid & mask) == 0) {
                    continue;
                }

                int writePos = Integer.numberOfTrailingZeros(~valid);

                instances[writePos] = other.instances[i];
                handles[writePos] = other.handles[i];

                handles[writePos].state = this;
                handles[writePos].index = local2HandleIndex(writePos);

                MemoryUtil.memCopy(other.slabPtr + (long) i * parent.instanceStride,
                        slabPtr + (long) writePos * parent.instanceStride,
                        parent.instanceStride);
                FRESH.getAndBitwiseOr(this, 1 << writePos);

                // Clear out the other page.
                otherValid &= ~mask;
                other.handles[i] = null;
                other.instances[i] = null;

                // Set the bit in this page so we can find the next write position.
                valid |= 1 << writePos;

                // If we're full, we're done.
                if (isFull(valid)) {
                    break;
                }
            }

            this.valid = valid;
            other.valid = otherValid;

            // If the other page was quite empty we may still be mergeable.
            parent.mergeablePages.set(pageNo, isMergeable(valid));

            // We definitely changed the contents and validity of this page.
            parent.markPageChanged(pageNo);
            parent.validityChanged.set(pageNo);

            // The other page will end up empty, so the validity changes and it's no longer mergeable.
            // Also clear the changed bit so we don't re-upload the instances.
            parent.contentsChanged.clear(other.pageNo);
            parent.validityChanged.set(other.pageNo);
            parent.recreate.drawManager().instancePagesChanged();
            parent.mergeablePages.clear(other.pageNo);

            if (isFull(valid)) {
                parent.fullPages.set(pageNo);
            }
        }
    }
}
