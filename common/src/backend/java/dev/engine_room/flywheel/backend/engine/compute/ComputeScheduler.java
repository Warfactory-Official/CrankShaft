package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.api.compute.ComputeRecorder;
import dev.engine_room.flywheel.api.compute.ComputeTask;
import dev.engine_room.flywheel.api.compute.GpuCompute;
import dev.engine_room.flywheel.api.compute.GpuMemory;
import dev.engine_room.flywheel.api.compute.InstanceBlock;
import dev.engine_room.flywheel.api.compute.MemoryReader;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.visualization.VisualizationManager;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.ComputePrograms;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.engine.DrawManager;
import dev.engine_room.flywheel.backend.engine.InstancerKey;
import dev.engine_room.flywheel.backend.engine.embed.Environment;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelAccessor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

import static dev.engine_room.flywheel.api.compute.ComputeTask.CloseReason;

/**
 * An engine's compute tasks, heap and instance blocks.
 *
 * <p>A frame calls {@link #record} once visual updates have joined, {@link #assignPages} before it sizes its instance
 * buffers, {@link #upload} once all instances have their pages, and {@link #execute} once those uploads are visible to
 * shaders. Every dispatch has a step: a task's next dispatch takes its next step, independent tasks share steps, and
 * one barrier follows each.</p>
 */
public final class ComputeScheduler {
    private static final int PAGE_ENTRY_UINTS = 5;
    static final int PAGE_ENTRY_BYTES = PAGE_ENTRY_UINTS * Integer.BYTES;
    private static final int PUBLISH_GROUP = 64;
    private static final int SORT_GROUP = 128;
    private static final int SORT_DIGITS = 16;
    private static final int MAX_ARGS = ComputeSources.ARGS_BYTES / Integer.BYTES;
    private static final int RESOLVING = -2;
    private static final int UNRESOLVED = -1;

    private final DrawManager<?> drawManager;
    private final ComputePrograms programs;
    private final ComputeDevice device;
    private final GpuHeap heap;
    private final ComputePrograms.Build[] kernels = new ComputePrograms.Build[Kernel.values().length];
    private @Nullable LevelAccessor level;

    private final Map<Object, Entry> tasks = new HashMap<>();
    /**
     * In creation order. Released entries stay until they are closed.
     */
    private final List<Entry> entries = new ArrayList<>();
    private final List<Entry> closing = new ArrayList<>();
    private final Reader reader = new Reader();

    private final List<InstanceBlockImpl> blocks = new ArrayList<>();
    private final List<InstanceBlockImpl.Unplaced> unplaced = new ArrayList<>();
    private boolean blocksChanged;
    private @Nullable GpuMemoryImpl pageList;
    private int pageCount;
    private boolean publishedMotion;

    private final Recorder recorder = new Recorder();
    /**
     * Reused; the first {@link #dispatchCount} are this frame's.
     */
    private final List<Dispatch> dispatches = new ArrayList<>();
    private int dispatchCount;
    private MemoryBlock args = MemoryBlock.malloc(16 * ComputeDevice.ARGS_STRIDE);
    private Dispatch[] ordered = new Dispatch[16];
    private int[] stepEnds = new int[16];
    private int sortToken;

    public ComputeScheduler(DrawManager<?> drawManager, ComputePrograms programs, ComputeDevice device) {
        this.drawManager = drawManager;
        this.programs = programs;
        this.device = device;
        heap = new GpuHeap(device);
    }

    /**
     * The level whose frame context tasks record with.
     */
    public void level(LevelAccessor level) {
        this.level = level;
    }

    public GpuHeap heap() {
        return heap;
    }

    boolean supports(ComputeProgram program) {
        return programs.supports(program);
    }

    InstanceBlock instances(Environment environment, InstanceType<?> type, Model model, int capacity, int bias,
                            InstanceBlock.Slots slots) {
        var block = new InstanceBlockImpl(this, capacity, slots);
        drawManager.getInstancer(new InstancerKey<>(environment, type, model, bias, block));
        synchronized (blocks) {
            blocks.add(block);
            blocksChanged = true;
        }
        return block;
    }

    void remove(InstanceBlockImpl block) {
        synchronized (blocks) {
            blocks.remove(block);
            blocksChanged = true;
        }
        drawManager.instancerEmptied();
    }

    void resized() {
        synchronized (blocks) {
            blocksChanged = true;
        }
        drawManager.instancePagesChanged();
    }

    void abandon(InstanceBlockImpl.Unplaced header) {
        synchronized (blocks) {
            unplaced.add(header);
        }
    }

    <T extends ComputeTask> T task(Object key, GpuCompute compute, Function<GpuCompute, T> factory) {
        synchronized (tasks) {
            Entry entry = tasks.get(key);
            if (entry == null) {
                entry = new Entry(key, factory.apply(compute));
                tasks.put(key, entry);
                entries.add(entry);
            }
            @SuppressWarnings("unchecked") T task = (T) entry.task;
            return task;
        }
    }

    void release(Object key) {
        synchronized (tasks) {
            Entry entry = tasks.get(key);
            if (entry != null) retire(entry, CloseReason.RELEASED);
        }
    }

    private void retire(Entry entry, CloseReason reason) {
        tasks.remove(entry.key);
        entry.closed = reason;
        closing.add(entry);
    }

    /**
     * After an origin change last frame's memory is no past of this frame's.
     */
    public void resetMotionHistory() {
        device.resetHistory();
    }

    /**
     * Closes finished tasks and records the others.
     *
     * @param keepHistory whether draws need what they read last frame
     */
    public void record(Vec3i renderOrigin, boolean keepHistory) {
        device.beginHistory(keepHistory, heap);
        dispatchCount = 0;
        boolean ready = requestPrograms();
        // A failure shows in its build first, so whatever this takes also closes its tasks below.
        boolean failures = programs.takeFailures();
        retireFailed();
        closeRetired();
        if (failures) {
            Minecraft.getInstance().schedule(() -> Minecraft.getInstance().levelExtractor.allChanged());
        }
        if (!ready || entries.isEmpty()) return;

        recorder.context = VisualizationManager.getOrThrow(level).currentFrameContext();
        recorder.renderOrigin = renderOrigin;
        // Recording may create tasks, which join this frame.
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            entry.beginFrame();
            if (entry.closed != null || !entry.ready()) continue;
            recorder.begin(entry);
            entry.task.record(recorder);
            recorder.end();
        }
        recorder.context = null;
    }

    /**
     * @return whether the engine's own kernels are built
     */
    private boolean requestPrograms() {
        if (entries.isEmpty() && blocks.isEmpty()) return false;
        boolean ready = true;
        for (int i = 0; i < Kernel.SORT.length; i++) ready &= kernel(Kernel.SORT[i]).ready();
        if (device.describesPages()) ready &= kernel(Kernel.PUBLISH).ready();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.closed != null) continue;
            for (int j = entry.builds.size(); j < entry.programs.size(); j++) {
                entry.builds.add(programs.request(entry.programs.get(j)));
            }
        }
        return ready;
    }

    private void retireFailed() {
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.closed != null || !entry.failed()) continue;
            synchronized (tasks) {
                retire(entry, CloseReason.PROGRAM_FAILED);
            }
        }
    }

    private ComputePrograms.Build kernel(Kernel kernel) {
        var build = kernels[kernel.ordinal()];
        if (build == null) kernels[kernel.ordinal()] = build = programs.request(kernel.program);
        if (build.failed()) throw new BackendUnavailableException("Compute kernel " + kernel + " failed to build");
        return build;
    }

    private void closeRetired() {
        if (closing.isEmpty()) return;
        // Closing a task may release others.
        for (int i = 0; i < closing.size(); i++) {
            Entry entry = closing.get(i);
            entry.task.close(entry.closed, reader);
        }
        entries.removeAll(closing);
        closing.clear();
        device.endReads();
    }

    /**
     * Places the pages of blocks that nothing draws, and spare ones for headers given up without any; drawn blocks may
     * follow their model.
     */
    public void assignPages() {
        for (int i = 0; i < blocks.size(); i++) blocks.get(i).assignPages();
        // Without dispatches nothing stores through them.
        if (dispatchCount == 0) unplaced.clear();
        for (int i = 0; i < unplaced.size(); i++) unplaced.get(i).assign();
    }

    /**
     * Whether a task recorded any this frame.
     */
    public boolean dispatches() {
        return dispatchCount > 0;
    }

    /**
     * Records the frame's heap writes.
     *
     * @return whether {@link #execute} has anything to do
     */
    public boolean upload() {
        if (dispatchCount == 0 && !heap.used() && !InstanceTypeIds.readsHeap()) return false;
        boolean motion = device.tracksMotion() && kernel(motionKernel()).ready();
        boolean changed = blocksChanged || motion != publishedMotion;
        blocksChanged = false;
        publishedMotion = motion;
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            changed |= block.refresh();
            block.clear(device, motion);
        }
        for (int i = 0; i < unplaced.size(); i++) unplaced.get(i).write();
        unplaced.clear();
        if (changed) listPages();
        if (heap.pending() || heap.byteCapacity() == 0) heap.flush();
        return true;
    }

    private Kernel motionKernel() {
        return device.describesPages() ? Kernel.PUBLISH_MOTION : Kernel.MOTION;
    }

    private void listPages() {
        pageCount = 0;
        if (!device.describesPages() && !publishedMotion) return;
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            if (block.drawn()) pageCount += block.pageCount();
        }
        if (pageCount == 0) return;
        int uints = pageCount * PAGE_ENTRY_UINTS;
        if (pageList == null || pageList.count() < uints) {
            if (pageList != null) pageList.delete();
            pageList = heap.allocate(1, Mth.smallestEncompassingPowerOfTwo(uints), GpuMemory.Usage.DEVICE);
        }
        pageList.upload(0, uints, this::writePages);
    }

    private void writePages(long ptr) {
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            if (block.drawn()) ptr = block.writePages(ptr, device.movedUnitBytes());
        }
    }

    /**
     * Runs the recorded dispatches, then shows the slots they stored.
     */
    public void execute() {
        int steps = resolveSteps();
        if (pageCount > 0) {
            var publish = kernel(publishedMotion ? motionKernel() : Kernel.PUBLISH);
            // Until it is built, pages keep the hidden descriptors the CPU wrote.
            if (publish.ready()) {
                var dispatch = next(null, publish, steps++);
                dispatch.groups(Mth.positiveCeilDiv(pageCount, PUBLISH_GROUP), 1, 1);
                putArg(dispatch, 0, pageList.address());
                putArg(dispatch, 1, pageCount);
                putArg(dispatch, 2, device.noPastWords());
            }
        }
        if (steps > 0) {
            order(steps);
            device.beginDispatches(args.ptr(), dispatchCount);
            for (int step = 0, i = 0; step < steps; step++) {
                for (; i < stepEnds[step]; i++) submit(ordered[i]);
                device.barrier(step == steps - 1);
            }
        }
        device.end();
    }

    private void submit(Dispatch dispatch) {
        if (dispatch.entry == null) device.publish(dispatch.program, dispatch.index, dispatch.x);
        else if (dispatch.indirect >= 0) device.dispatchIndirect(dispatch.program, dispatch.index, dispatch.indirect);
        else device.dispatch(dispatch.program, dispatch.index, dispatch.x, dispatch.y, dispatch.z);
    }

    /**
     * @return the steps all tasks take together
     */
    private int resolveSteps() {
        if (dispatchCount == 0) return 0;
        int steps = 0;
        for (int i = 0; i < entries.size(); i++) steps = Math.max(steps, resolve(entries.get(i)));
        for (int i = 0; i < dispatchCount; i++) {
            var dispatch = dispatches.get(i);
            dispatch.step += dispatch.entry.first;
        }
        return steps;
    }

    /**
     * @return the step after the task's last
     */
    private static int resolve(Entry entry) {
        if (entry.first == RESOLVING) throw new IllegalStateException("Compute tasks wait for each other: " + entry.task);
        if (entry.first == UNRESOLVED) {
            entry.first = RESOLVING;
            int first = 0;
            for (int i = 0; i < entry.after.size(); i++) first = Math.max(first, resolve(entry.after.get(i)));
            entry.first = first;
        }
        return entry.first + entry.steps;
    }

    // A counting sort: ordered by step, and within one as recorded.
    private void order(int steps) {
        if (stepEnds.length <= steps) stepEnds = new int[Mth.smallestEncompassingPowerOfTwo(steps + 1)];
        if (ordered.length < dispatchCount) ordered = new Dispatch[Mth.smallestEncompassingPowerOfTwo(dispatchCount)];
        Arrays.fill(stepEnds, 0, steps + 1, 0);
        for (int i = 0; i < dispatchCount; i++) stepEnds[dispatches.get(i).step + 1]++;
        for (int step = 1; step <= steps; step++) stepEnds[step] += stepEnds[step - 1];
        for (int i = 0; i < dispatchCount; i++) {
            var dispatch = dispatches.get(i);
            ordered[stepEnds[dispatch.step]++] = dispatch;
        }
    }

    private Dispatch next(@Nullable Entry entry, ComputePrograms.Build program, int step) {
        if (dispatchCount == dispatches.size()) dispatches.add(new Dispatch(dispatchCount));
        var dispatch = dispatches.get(dispatchCount++);
        dispatch.entry = entry;
        dispatch.program = program;
        dispatch.step = step;
        dispatch.indirect = -1;
        long bytes = (long) dispatchCount * ComputeDevice.ARGS_STRIDE;
        if (args.size() < bytes) args = args.realloc(args.size() * 2);
        MemoryUtil.memSet(args.ptr() + bytes - ComputeDevice.ARGS_STRIDE, 0, ComputeSources.ARGS_BYTES);
        return dispatch;
    }

    private void putArg(Dispatch dispatch, int index, int value) {
        MemoryUtil.memPutInt(args.ptr() + (long) dispatch.index * ComputeDevice.ARGS_STRIDE
                + (long) index * Integer.BYTES, value);
    }

    /**
     * Closes every task and frees the heap. The engine still has its programs and staging memory.
     */
    public void delete() {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).closed == null) retire(entries.get(i), CloseReason.ENGINE_DELETED);
        }
        closeRetired();
        heap.delete();
        device.delete();
        args.free();
    }

    /**
     * The engine's own programs. A warm-up that builds any other builds these too.
     */
    public enum Kernel {
        SORT_SMALL("sort_small"),
        SORT_CHECK("sort_check"),
        SORT_COUNT("sort_count"),
        SORT_PREFIX("sort_prefix"),
        SORT_SCATTER("sort_scatter"),
        PUBLISH("publish_blocks"),
        PUBLISH_MOTION("publish_blocks", "_FLW_BLOCK_HISTORY"),
        MOTION("publish_blocks", "_FLW_BLOCK_HISTORY", "_FLW_NO_PAGES");

        private static final Kernel[] SORT = {SORT_SMALL, SORT_CHECK, SORT_COUNT, SORT_PREFIX, SORT_SCATTER};
        private final ComputeProgram program;

        Kernel(String shader, String... defines) {
            program = new ComputeProgram(ResourceUtil.rl("internal/compute/" + shader + ".comp"), List.of(), Map.of(),
                    List.of(defines), Set.of());
        }

        /**
         * Those needed from the first frame with tasks or blocks.
         */
        public static List<ComputeProgram> programs() {
            return Stream.concat(Arrays.stream(SORT), Stream.of(PUBLISH)).map(kernel -> kernel.program).toList();
        }

        public ComputeProgram program() {
            return program;
        }
    }

    private static final class Entry {
        private final Object key;
        private final ComputeTask task;
        private final List<ComputeProgram> programs;
        private final List<ComputePrograms.Build> builds = new ArrayList<>();
        /**
         * Tasks recorded this frame that this one runs after.
         */
        private final List<Entry> after = new ArrayList<>();
        private int first;
        private int steps;
        private @Nullable CloseReason closed;

        private Entry(Object key, ComputeTask task) {
            this.key = key;
            this.task = task;
            programs = List.copyOf(task.programs());
        }

        private void beginFrame() {
            after.clear();
            first = UNRESOLVED;
            steps = 0;
        }

        private boolean ready() {
            // A task created while recording has none yet.
            if (builds.size() != programs.size()) return false;
            for (int i = 0; i < builds.size(); i++) if (!builds.get(i).ready()) return false;
            return true;
        }

        private boolean failed() {
            for (int i = 0; i < builds.size(); i++) if (builds.get(i).failed()) return true;
            return false;
        }

        private ComputePrograms.Build build(ComputeProgram program) {
            for (int i = 0; i < programs.size(); i++) if (programs.get(i) == program) return builds.get(i);
            int index = programs.indexOf(program);
            if (index < 0) throw new IllegalArgumentException(task + " does not declare " + program.shader());
            return builds.get(index);
        }
    }

    private static final class Dispatch {
        /**
         * Its place in {@link #args}.
         */
        private final int index;
        /**
         * Null for the publish pass.
         */
        private @Nullable Entry entry;
        private ComputePrograms.Build program;
        private int step;
        private int x;
        private int y;
        private int z;
        private long indirect;

        private Dispatch(int index) {
            this.index = index;
        }

        private void groups(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private final class Recorder implements ComputeRecorder {
        private final int[] pendingArgs = new int[MAX_ARGS];
        private @Nullable RenderContext context;
        private Vec3i renderOrigin = Vec3i.ZERO;
        private Entry entry;
        private int pendingArgCount;
        private int step;
        private boolean grouped;
        private int groupEnd;

        private void begin(Entry entry) {
            this.entry = entry;
            pendingArgCount = 0;
            step = 0;
        }

        private void end() {
            entry.steps = step;
        }

        /**
         * @return the first of {@code count} steps
         */
        private int steps(int count) {
            int first = step;
            if (grouped) groupEnd = Math.max(groupEnd, first + count);
            else step += count;
            return first;
        }

        @Override
        public RenderContext context() {
            return context;
        }

        @Override
        public Vec3i renderOrigin() {
            return renderOrigin;
        }

        @Override
        public ComputeRecorder arg(int value) {
            pendingArgs[pendingArgCount++] = value;
            return this;
        }

        @Override
        public ComputeRecorder arg(float value) {
            return arg(Float.floatToRawIntBits(value));
        }

        private Dispatch dispatch(ComputeProgram program) {
            var dispatch = next(entry, entry.build(program), steps(1));
            for (int i = 0; i < pendingArgCount; i++) putArg(dispatch, i, pendingArgs[i]);
            pendingArgCount = 0;
            return dispatch;
        }

        @Override
        public void dispatch(ComputeProgram program, int groupsX, int groupsY, int groupsZ) {
            dispatch(program).groups(groupsX, groupsY, groupsZ);
        }

        @Override
        public void dispatchIndirect(ComputeProgram program, GpuMemory groups, int index) {
            dispatch(program).indirect = ((GpuMemoryImpl) groups).byteOffset(index);
        }

        @Override
        public void sort(GpuMemory records, int count) {
            sort((GpuMemoryImpl) records, 0, count);
        }

        @Override
        public void sort(GpuMemory records, GpuMemory count, int index) {
            sort((GpuMemoryImpl) records, (int) (((GpuMemoryImpl) count).byteOffset(index) / Integer.BYTES),
                    records.count());
        }

        private void sort(GpuMemoryImpl records, int countAddress, int capacity) {
            if (capacity <= 1) return;
            int address = records.address();
            if (capacity <= SORT_GROUP) {
                kernel(Kernel.SORT_SMALL, steps(1), 1, address, 0, countAddress, capacity, 0, 0);
                return;
            }
            int groups = Mth.positiveCeilDiv(capacity, SORT_GROUP);
            var scratch = scratch(records);
            int other = scratch.address();
            // Behind the records of every capacity, so the token of the last sort stays in place.
            int tables = other + records.count() * 4;
            int token = ++sortToken;
            int step = steps(1 + 3 * SORT_DIGITS);
            kernel(Kernel.SORT_CHECK, step++, groups, address, other, countAddress, capacity, tables, token);
            for (int digit = 0; digit < SORT_DIGITS; digit++) {
                int source = (digit & 1) == 0 ? address : other;
                int target = (digit & 1) == 0 ? other : address;
                digit(Kernel.SORT_COUNT, step++, groups, source, target, countAddress, capacity, tables, token, digit);
                digit(Kernel.SORT_PREFIX, step++, 1, source, target, countAddress, capacity, tables, token, digit);
                digit(Kernel.SORT_SCATTER, step++, groups, source, target, countAddress, capacity, tables, token,
                        digit);
            }
        }

        /**
         * The records' second array, then the kernels' flag, histograms and prefix sums.
         */
        private GpuMemoryImpl scratch(GpuMemoryImpl records) {
            if (records.sortScratch == null) {
                int groups = Mth.positiveCeilDiv(records.count(), SORT_GROUP);
                records.sortScratch = heap.allocate(1, records.count() * 4 + 1 + 2 * 16 * groups,
                        GpuMemory.Usage.DEVICE);
            }
            return records.sortScratch;
        }

        private Dispatch kernel(Kernel kernel, int step, int groups, int source, int target, int count, int capacity,
                                int tables, int token) {
            var dispatch = next(entry, ComputeScheduler.this.kernel(kernel), step);
            dispatch.groups(groups, 1, 1);
            putArg(dispatch, 0, source);
            putArg(dispatch, 1, target);
            putArg(dispatch, 2, count);
            putArg(dispatch, 3, capacity);
            putArg(dispatch, 4, tables);
            putArg(dispatch, 5, token);
            return dispatch;
        }

        private void digit(Kernel kernel, int step, int groups, int source, int target, int count, int capacity,
                           int tables, int token, int digit) {
            putArg(kernel(kernel, step, groups, source, target, count, capacity, tables, token), 6, digit);
        }

        @Override
        public void unordered(Runnable dispatches) {
            if (grouped) {
                dispatches.run();
                return;
            }
            grouped = true;
            groupEnd = step;
            dispatches.run();
            grouped = false;
            step = groupEnd;
        }

        @Override
        public void after(ComputeTask other) {
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).task == other) {
                    entry.after.add(entries.get(i));
                    return;
                }
            }
        }
    }

    private final class Reader implements MemoryReader {
        @Override
        public void read(GpuMemory memory, int index, int count, LongConsumer consumer) {
            var source = (GpuMemoryImpl) memory;
            if (source.usage == GpuMemory.Usage.HOST) {
                consumer.accept(source.ptr(index));
                return;
            }
            if (heap.pending()) heap.flush();
            device.read(source.byteOffset(index), (long) count * source.strideBytes, consumer);
        }
    }
}
