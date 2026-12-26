package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * What a block of billboards sorted by view depth blends into from near to far ({@code sorted.glsl}), after every other
 * occluding producer. The blocks one draw can cover are merged into one list ({@code sorted_merge.comp}). It draws in
 * batches that double in size, each without the instances and fragments in screen tiles that the nearer ones cover
 * ({@code sorted_batches.comp}). Render thread.
 */
public abstract class SortedLayer {
    /** 26.2: Fabulous layers, one more target. */
    public static final int LAYERS = 1;
    /** Additive draws: the block's transmittance at eight depths of their range, two more targets. */
    public static final int ADDITIVE = 2;
    /** Marks a pipeline key as a block's, or as an additive draw's behind one. */
    public static final int ACTIVE = 4;
    /** The most targets a block's pass writes. */
    public static final int MAX_TARGETS = #if MC < 26.3 7 #else 6 #endif;

    // sorted.glsl's textures.
    static final int COLOR = 0;
    static final int NEAREST = 1;
    static final int SAMPLES = 2;
    static final int LAYER = 4;
    static final int RANGE = 5;
    static final int SLICES = 6;
    static final int TILES = 8;

    // sorted_merge.comp's phases and group size.
    private static final int COPY = 0;
    private static final int RANK = 1;
    private static final int SPREAD = 2;
    private static final int PLACE_NEXT = 3;
    private static final int PLACE_LIST = 4;
    private static final int FINISH = 5;
    private static final int FIND_TILES = 6;
    static final int MERGE_GROUP = 64;

    // sorted_batches.comp's phases and sizes.
    static final int SPLIT = 0;
    static final int OPEN_TILES = 1;
    static final int FRONT = 5;
    static final int DROP_PHASES = 4;
    static final int FRONT_GROUP = 8;
    private static final int FIRST_BATCH = 64;
    private static final int MAX_BATCHES = 32;
    private static final long GROUPS = MAX_BATCHES * IndirectBuffers.DRAW_COMMAND_STRIDE;
    private static final long GROUP_BYTES = 16;
    /** Draw commands, then the groups of each batch's phases. */
    static final long BATCH_BYTES = GROUPS + MAX_BATCHES * DROP_PHASES * GROUP_BYTES;

    /** {@code sorted_list.glsl}'s SortedList. */
    static final long LIST_BYTES = IndirectBuffers.DRAW_COMMAND_STRIDE + 5 * Integer.BYTES;
    private static final int TILE = 16;

    private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    private static final int[][] TARGETS = {
            {COLOR, NEAREST, SAMPLES, SAMPLES + 1},
            {COLOR, NEAREST, SAMPLES, SAMPLES + 1, LAYER},
            {COLOR, NEAREST, SAMPLES, SAMPLES + 1, SLICES, SLICES + 1},
            {COLOR, NEAREST, SAMPLES, SAMPLES + 1, LAYER, SLICES, SLICES + 1}};

    private static boolean used;

    private final @Nullable GpuTexture[] textures = new GpuTexture[TILES];
    private final @Nullable GpuTextureView[] views = new GpuTextureView[TILES];
    int width;
    int height;

    /**
     * Whether a block that can blend is registered or any engine had one: the warm-ups then build what that needs.
     * Render thread.
     */
    public static boolean used() {
        return used || !ShaderWarmupRegistry.sortedBlocks().isEmpty();
    }

    static void use() {
        used = true;
    }

    /**
     * The targets of a block's pass, in the order of their attachments. Read only.
     */
    public static int[] targets(int flags) {
        return TARGETS[flags & (LAYERS | ADDITIVE)];
    }

    /**
     * What the block's producer reads of the textures, or an additive one behind it.
     */
    public static int[] producerReads(int flags, boolean emission) {
        return emission ? new int[]{RANGE, SLICES, SLICES + 1}
                : (flags & ADDITIVE) != 0 ? new int[]{RANGE, TILES} : new int[]{TILES};
    }

    public static GpuFormat format(int target) {
        return switch (target) {
            // Thousands of faint layers lose too much to 16 bits.
            case COLOR -> GpuFormat.RGBA32_FLOAT;
            case NEAREST -> OitFramebuffer.NEAREST_DEPTH_FORMAT;
            case RANGE -> OitFramebuffer.INSTANCE_BOUNDS_FORMAT;
            default -> GpuFormat.RGBA16_FLOAT;
        };
    }

    /** One value of a target's clear colour. */
    static float cleared(int target, int channel) {
        return switch (target) {
            case COLOR -> channel == 3 ? 1 : 0;
            case NEAREST -> -1;
            default -> 1;
        };
    }

    /**
     * Allocates the targets of {@code flags}; those of additive draws stay when these come and go.
     */
    final void prepare(int width, int height, int flags) {
        if (this.width != width || this.height != height) releaseTargets();
        this.width = width;
        this.height = height;
        boolean additive = (flags & ADDITIVE) != 0;
        for (int target = 0; target < TILES; target++) {
            if (textures[target] != null) continue;
            if (target < LAYER || (target == LAYER ? (flags & LAYERS) != 0 : additive)) create(target);
        }
    }

    private void create(int target) {
        var device = RenderSystem.getDevice();
        var texture = device.createTexture(() -> "flywheel:oit/sorted/" + target, USAGE, format(target), width, height, 1, 1);
        textures[target] = texture;
        views[target] = device.createTextureView(texture);
        FlwMemoryTracker._allocGpuMemory(bytes(target));
    }

    private void delete(int target) {
        views[target].close();
        textures[target].close();
        views[target] = null;
        textures[target] = null;
        FlwMemoryTracker._freeGpuMemory(bytes(target));
    }

    private long bytes(int target) {
        return (long) width * height * format(target).blockSize();
    }

    /** Whether any target is allocated. */
    final boolean allocated() {
        return textures[COLOR] != null;
    }

    final GpuTexture texture(int target) {
        return textures[target];
    }

    final GpuTextureView view(int target) {
        return views[target];
    }

    final int tilesWide() {
        return Mth.positiveCeilDiv(width, TILE);
    }

    final int tilesHigh() {
        return Mth.positiveCeilDiv(height, TILE);
    }

    /**
     * Bytes of the merged list's index buffer for {@code capacity} slots in all blocks.
     */
    static long indexBytes(int capacity) {
        return (5L * capacity + capacity / MERGE_GROUP + 1) * Integer.BYTES;
    }

    static int batches(int slots) {
        int batches = 1;
        while (FIRST_BATCH * ((1L << batches) - 1) < slots) batches++;
        return batches;
    }

    /** Where the batch buffer holds the groups of a batch's {@code phase}, counted from {@link #OPEN_TILES}. */
    static long groups(int batch, int phase) {
        return GROUPS + (batch * DROP_PHASES + phase) * GROUP_BYTES;
    }

    interface MergeStep {
        /**
         * {@code nextDraw}: the block merged into the list so far in round {@code round}.
         */
        void dispatch(int phase, int nextDraw, int round, int invocations);
    }

    /**
     * Merges blocks and finds their instances' tiles; {@code draws}: each block's draw command, {@code slots}: its
     * capacity.
     */
    static void merge(int[] draws, int[] slots, MergeStep step) {
        step.dispatch(COPY, 0, 0, slots[0]);
        int listed = slots[0];
        for (int block = 1; block < draws.length; block++) {
            step.dispatch(RANK, draws[block], block - 1, slots[block]);
            step.dispatch(SPREAD, draws[block], block - 1, 1);
            step.dispatch(PLACE_NEXT, draws[block], block - 1, slots[block]);
            step.dispatch(PLACE_LIST, draws[block], block - 1, listed);
            step.dispatch(FINISH, draws[block], block - 1, 1);
            listed += slots[block];
        }
        step.dispatch(FIND_TILES, 0, 0, listed);
    }

    /**
     * Frees what has the view's size.
     */
    void releaseTargets() {
        for (int target = 0; target < TILES; target++) if (textures[target] != null) delete(target);
        width = height = 0;
    }

    /**
     * Frees all storage and keeps the programs; the next block allocates it again.
     */
    abstract void release();
}
