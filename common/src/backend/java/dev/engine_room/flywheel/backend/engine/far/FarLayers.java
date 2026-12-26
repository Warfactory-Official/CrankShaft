package dev.engine_room.flywheel.backend.engine.far;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.function.Consumer;

/**
 * Layered atlas and bounded raw bake leases. Render thread; raw records are never OIT-resolved here.
 */
final class FarLayers implements AutoCloseable {
    static final int NODE_BYTES = 112;
    static final int SURFACE_BYTES = 48;
    static final int SCRATCH_SIZE = 1024;
    static final int STATUS_BYTES = 96;
    static final int BAKE_HALO = FarAtlas.ALIGN;
    private static final int[] EMPTY_COMPARISONS = new int[4];
    // Image and sampler units, as layer_sample.glsl and layer_copy.glsl declare them.
    private static final int[] PLANES = {FarAtlas.COLOR, FarAtlas.NORMAL, FarAtlas.LIGHT, FarAtlas.AUX,
            FarAtlas.MATERIAL, FarAtlas.SURFACE};
    private final FarGpu gpu;
    private final FarAtlas atlas;
    private final FarGpu.Buffer descriptors;
    private final FarGpu.Buffer rectangles;
    private final FarGpu.Buffer surfaces;
    private final FarRanges descriptorSlots = new FarRanges();
    private final FarRanges rectSlots = new FarRanges();
    private final FarRanges surfaceSlots = new FarRanges();
    private final List<Bake> active = new ArrayList<>();
    private final Map<Object, List<Tile>> cache = new HashMap<>();
    private final Map<Tile, Integer> references = new IdentityHashMap<>();
    private final FarGpu.Readback readback;

    FarLayers(FarGpu gpu) {
        this.gpu = gpu;
        atlas = new FarAtlas(gpu, true);
        descriptors = gpu.buffer();
        rectangles = gpu.buffer();
        surfaces = gpu.buffer();
        readback = gpu.readback();
    }

    static int headOffset(int level) {
        int offset = 0;
        for (int i = 0; i < level; i++) offset += (SCRATCH_SIZE >> i) * (SCRATCH_SIZE >> i);
        return offset;
    }

    // Each axis gets a whole padded pair on its own aligned shelf; 3 * (256 + 32) <= SCRATCH_SIZE.
    static int[] scratch(int[] extent) {
        int[] scratch = new int[3];
        int y = 0;
        for (int axis = 0; axis < 3; axis++) {
            scratch[axis] = y << 16;
            y += extent[(axis + 2) % 3] + 2 * BAKE_HALO;
        }
        return scratch;
    }

    boolean available() {
        return active.isEmpty();
    }

    /**
     * Whether any layered tile was ever published, so its atlas planes exist.
     */
    boolean published() {
        return atlas.allocated();
    }

    Bake reserve(int sources) {
        long surfaceBytes = (long) sources * SURFACE_BYTES;
        if (surfaceBytes > gpu.maxStorageBlock()) {
            throw new IllegalStateException("Far layered bake source table exceeds the shader storage block limit");
        }
        var bake = new Bake(gpu, sources);
        active.add(bake);
        return bake;
    }

    void poll() {
        readback.poll();
    }

    void finish(Bake bake, Consumer<Bake> completed) {
        bake.bind();
        gpu.kernelBool(FarKernel.LAYER_SORT, "certifyQuads", true);
        gpu.kernelUInt(FarKernel.LAYER_SORT, "sourceCount", bake.sourceCount);
        gpu.dispatch(FarKernel.LAYER_SORT, (bake.sourceCount + 255) / 256);
        gpu.barrier(FarGpu.BARRIER_STORAGE);
        gpu.kernelBool(FarKernel.LAYER_SORT, "certifyQuads", false);
        gpu.kernelUInt(FarKernel.LAYER_SORT, "pixelCount", SCRATCH_SIZE * SCRATCH_SIZE);
        gpu.kernelBool(FarKernel.LAYER_SORT, "sourceOrder", true);
        gpu.kernelBool(FarKernel.LAYER_SORT, "countLayers", true);
        gpu.dispatch(FarKernel.LAYER_SORT, SCRATCH_SIZE * SCRATCH_SIZE / 256);
        gpu.barrier(FarGpu.BARRIER_STORAGE);
        for (int level = 1; level < FarAtlas.LEVELS; level++) {
            int width = SCRATCH_SIZE >> level;
            gpu.kernelUInt(FarKernel.LAYER_MIP, "level", level);
            gpu.kernelUInt(FarKernel.LAYER_MIP, "capacity", bake.capacity);
            gpu.kernelUInt(FarKernel.LAYER_MIP, "inputOffset", headOffset(level - 1));
            gpu.kernelUInt(FarKernel.LAYER_MIP, "outputOffset", headOffset(level));
            gpu.kernelUInt(FarKernel.LAYER_MIP, "width", width);
            gpu.kernelUInt(FarKernel.LAYER_MIP, "pixelCount", width * width);
            gpu.dispatch(FarKernel.LAYER_MIP, (width * width + 255) / 256);
            gpu.barrier(FarGpu.BARRIER_STORAGE);
        }
        gpu.kernelUInt(FarKernel.LAYER_SORT, "pixelCount", headOffset(FarAtlas.LEVELS - 1) + 4096);
        gpu.kernelBool(FarKernel.LAYER_SORT, "sourceOrder", false);
        gpu.kernelBool(FarKernel.LAYER_SORT, "countLayers", false);
        gpu.dispatch(FarKernel.LAYER_SORT, (headOffset(FarAtlas.LEVELS - 1) + 4096 + 255) / 256);
        gpu.barrier(FarGpu.BARRIER_STORAGE);
        readback.request(bake.status, 0, STATUS_BYTES, data -> {
            if (bake.closed) return;
            bake.overflow = data.getInt(4) != 0;
            if (!bake.overflow) {
                for (int level = 0; level < FarAtlas.LEVELS; level++) {
                    if (data.getInt((level + 1) * 16 + 4) != 0) break;
                    bake.validMips |= 1 << level;
                    bake.ranksByMip[level] = data.getInt((level + 1) * 16);
                    bake.ranks = Math.max(bake.ranks, bake.ranksByMip[level]);
                }
            }
            completed.accept(bake);
        });
    }

    void compare(Bake bake, Object key, int[] extent, int[] scratch) {
        bake.comparisonRequested = true;
        var candidates = cache.getOrDefault(key, List.of()).stream()
                              .filter(tile -> tile.sourceCount == bake.sourceCount && tile.ranks == bake.ranks
                                      && tile.validMips == bake.validMips).limit(EMPTY_COMPARISONS.length).toList();
        if (candidates.isEmpty()) {
            bake.comparisonReady = true;
            return;
        }
        candidates.forEach(tile -> references.merge(tile, 1, Integer::sum));
        bake.compares.ensure(candidates.size() * 4L);
        bake.compares.write(0, EMPTY_COMPARISONS, candidates.size());
        bind();
        gpu.storage(13, bake.heads);
        gpu.storage(14, bake.nodes);
        gpu.storage(9, bake.source);
        gpu.storage(11, bake.compares);
        gpu.kernelUVec3(FarKernel.LAYER_COMPARE, "extent", extent[0], extent[1], extent[2]);
        gpu.kernelUVec3(FarKernel.LAYER_COMPARE, "scratch", scratch[0], scratch[1], scratch[2]);
        for (int i = 0; i < candidates.size(); i++) {
            gpu.kernelUInt(FarKernel.LAYER_COMPARE, "candidate", candidates.get(i).slot);
            gpu.kernelUInt(FarKernel.LAYER_COMPARE, "resultIndex", i);
            gpu.dispatch(FarKernel.LAYER_COMPARE, FarAtlas.LEVELS * 6);
        }
        gpu.barrier(FarGpu.BARRIER_STORAGE);
        readback.request(bake.compares, 0, candidates.size() * 4, data -> {
            if (!bake.closed) {
                for (int i = 0; i < candidates.size(); i++) {
                    if (data.getInt(i * 4) == 0) {
                        bake.match = candidates.get(i);
                        references.merge(bake.match, 1, Integer::sum);
                        break;
                    }
                }
                bake.comparisonReady = true;
            }
            candidates.forEach(this::release);
        });
    }

    @Nullable Tile publish(Bake bake, Object key, int[] extent, float[] clipExtent, int[] scratch) {
        if (bake.match != null) {
            var match = bake.match;
            bake.match = null;
            release(bake);
            return match;
        }
        var allocated = new ArrayList<FarAtlas.Rect>();
        int rectCount = FarAtlas.LEVELS;
        for (int level = 0; level < FarAtlas.LEVELS; level++) {
            rectCount += bake.ranksByMip[level];
            for (int rank = 0; rank < bake.ranksByMip[level]; rank++) {
                for (int axis = 0; axis < 3; axis++) {
                    var rect = atlas.allocate(2 * ((extent[(axis + 1) % 3] >> level) + 2),
                            (extent[(axis + 2) % 3] >> level) + 2);
                    if (rect == null) {
                        allocated.forEach(atlas::free);
                        return null;
                    }
                    allocated.add(rect);
                }
            }
        }
        int slot = descriptorSlots.allocate(1);
        int rectBase = rectSlots.allocate(rectCount);
        int surfaceBase = surfaceSlots.allocate(Math.max(bake.sourceCount, 1));
        descriptors.ensure((long) descriptorSlots.size() * 32, gpu.maxStorageBlock());
        rectangles.ensure((long) rectSlots.size() * 16, gpu.maxStorageBlock());
        surfaces.ensure((long) surfaceSlots.size() * SURFACE_BYTES, gpu.maxStorageBlock());
        int[] words = new int[rectCount * 4];
        int into = FarAtlas.LEVELS;
        int allocatedAt = 0;
        for (int level = 0; level < FarAtlas.LEVELS; level++) {
            words[level * 4] = rectBase + into;
            words[level * 4 + 1] = bake.ranksByMip[level];
            words[level * 4 + 2] = bake.validMips & 1 << level;
            for (int rank = 0; rank < bake.ranksByMip[level]; rank++, into++) {
                for (int axis = 0; axis < 3; axis++) words[into * 4 + axis] = allocated.get(allocatedAt++).packed();
                words[into * 4 + 3] = 1 << level;
            }
        }
        rectangles.write((long) rectBase * 16, words, words.length);
        bake.source.copy(0, surfaces, (long) surfaceBase * SURFACE_BYTES, (long) bake.sourceCount * SURFACE_BYTES);
        bake.bind();
        gpu.storage(11, rectangles);
        gpu.kernelUVec3(FarKernel.LAYER_COPY, "extent", extent[0], extent[1], extent[2]);
        gpu.kernelUVec3(FarKernel.LAYER_COPY, "scratch", scratch[0], scratch[1], scratch[2]);
        for (int level = 0; bake.ranks > 0 && level < FarAtlas.LEVELS && (bake.validMips & 1 << level) != 0; level++) {
            gpu.kernelUInt(FarKernel.LAYER_COPY, "level", level);
            gpu.kernelUInt(FarKernel.LAYER_COPY, "inputOffset", headOffset(level));
            gpu.kernelUInt(FarKernel.LAYER_COPY, "width", SCRATCH_SIZE >> level);
            gpu.kernelUInt(FarKernel.LAYER_COPY, "ranks", bake.ranksByMip[level]);
            gpu.kernelUInt(FarKernel.LAYER_COPY, "rectBase", words[level * 4]);
            for (int i = 0; i < PLANES.length; i++) {
                gpu.image(i, atlas.plane(PLANES[i]), 0, FarGpu.ACCESS_WRITE);
            }
            gpu.dispatch(FarKernel.LAYER_COPY, 6);
            gpu.barrier(FarGpu.BARRIER_IMAGE);
        }
        gpu.barrier(FarGpu.BARRIER_TEXTURE_FETCH | FarGpu.BARRIER_STORAGE);
        descriptors.writeInts((long) slot * 32, rectBase, bake.ranks, bake.validMips,
                Float.floatToRawIntBits(clipExtent[2]), surfaceBase, bake.sourceCount,
                Float.floatToRawIntBits(clipExtent[0]), Float.floatToRawIntBits(clipExtent[1]));
        var tile = new Tile(slot, rectBase, surfaceBase, bake.ranks, bake.sourceCount, bake.validMips,
                List.copyOf(allocated), key, rectCount);
        cache.computeIfAbsent(key, _ -> new ArrayList<>()).add(tile);
        references.put(tile, 1);
        release(bake);
        return tile;
    }

    /**
     * Binds the published layered storage and atlas planes that layer_sample.glsl reads.
     */
    void bind() {
        gpu.storage(0, descriptors);
        gpu.storage(3, rectangles);
        gpu.storage(7, surfaces);
        for (int i = 0; i < PLANES.length; i++) {
            gpu.sampled(10 + i, atlas.plane(PLANES[i]));
        }
    }

    void release(Bake bake) {
        if (bake.match != null) {
            release(bake.match);
            bake.match = null;
        }
        active.remove(bake);
        bake.close();
    }

    void release(Tile tile) {
        int refs = references.get(tile) - 1;
        if (refs != 0) {
            references.put(tile, refs);
            return;
        }
        references.remove(tile);
        var known = cache.get(tile.key);
        known.remove(tile);
        if (known.isEmpty()) cache.remove(tile.key);
        tile.rects.forEach(atlas::free);
        descriptorSlots.free(tile.slot, 1);
        rectSlots.free(tile.rectBase, tile.rectCount);
        surfaceSlots.free(tile.surfaceBase, Math.max(tile.sourceCount, 1));
    }

    @Override
    public void close() {
        readback.delete();
        active.forEach(Bake::close);
        active.clear();
        cache.clear();
        references.clear();
        descriptors.delete();
        rectangles.delete();
        surfaces.delete();
        atlas.delete();
    }

    static final class Bake implements AutoCloseable {
        final FarGpu gpu;
        final int sourceCount;
        final int capacity;
        final FarGpu.Buffer heads;
        final FarGpu.Buffer nodes;
        final FarGpu.Buffer status;
        final FarGpu.Buffer source;
        // Two vec4 slots per primitive: the four actual transformed corners of a canonical two-triangle quad.
        final FarGpu.Buffer corners;
        final FarGpu.Buffer indices;
        final FarGpu.Buffer jobs;
        final FarGpu.Buffer commands;
        final FarGpu.Buffer drawMeta;
        final FarGpu.Buffer compares;
        boolean overflow;
        boolean closed;
        int ranks;
        int validMips;
        final int[] ranksByMip = new int[FarAtlas.LEVELS];
        boolean comparisonRequested;
        boolean comparisonReady;
        @Nullable Tile match;

        private Bake(FarGpu gpu, int sourceCount) {
            this.gpu = gpu;
            this.sourceCount = sourceCount;
            capacity = (int) Math.min(1024L * 1024, gpu.maxStorageBlock() / NODE_BYTES);
            heads = gpu.buffer();
            nodes = gpu.buffer();
            status = gpu.buffer();
            source = gpu.buffer();
            corners = gpu.buffer();
            indices = gpu.buffer();
            jobs = gpu.buffer();
            commands = gpu.buffer();
            drawMeta = gpu.buffer();
            compares = gpu.buffer();
            heads.ensure((long) (headOffset(FarAtlas.LEVELS - 1) + 4096) * 4);
            nodes.ensure((long) capacity * NODE_BYTES, gpu.maxStorageBlock());
            status.ensure(STATUS_BYTES);
            source.ensure(Math.max((long) sourceCount * SURFACE_BYTES, SURFACE_BYTES), gpu.maxStorageBlock());
            corners.ensure(Math.max((long) sourceCount * 32, 32), gpu.maxStorageBlock());
            corners.clear(0);
            heads.clear(-1);
            status.clear(0);
            source.clear(0);
        }

        void bind() {
            gpu.storage(0, heads);
            gpu.storage(3, nodes);
            gpu.storage(7, status);
            gpu.storage(9, source);
            gpu.storage(14, corners);
        }

        @Override
        public void close() {
            closed = true;
            heads.delete();
            nodes.delete();
            status.delete();
            source.delete();
            corners.delete();
            indices.delete();
            jobs.delete();
            commands.delete();
            drawMeta.delete();
            compares.delete();
        }
    }

    record Tile(int slot, int rectBase, int surfaceBase, int ranks, int sourceCount, int validMips,
                List<FarAtlas.Rect> rects, Object key, int rectCount) {
    }
}
