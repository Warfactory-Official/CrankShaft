package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.GpuFormat;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Baked tiles: colour (RGBA8), normal/diffuse (RGBA8), material (RGBA32UI) and aux (RG16) texture arrays of
 * {@link #LAYER_SIZE} square layers with {@link #LEVELS} levels, grown by whole layers; layered atlases hold six
 * planes at one level. Rects are allocated on shelves in {@link #ALIGN}-texel units, so every level of a rect stays
 * inside it. Render thread.
 */
final class FarAtlas {
    static final int LAYER_SIZE = 1024;
    static final int LEVELS = 5;
    static final int ALIGN = 1 << (LEVELS - 1);
    private static final int MAX_LAYERS = 32;
    static final int COLOR = 0;
    static final int NORMAL = 1;
    static final int MATERIAL = 2;
    static final int AUX = 3;
    static final int LIGHT = 4;
    static final int SURFACE = 5;
    private static final GpuFormat[] OPAQUE_FORMATS = {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA8_UNORM,
            GpuFormat.RGBA32_UINT, GpuFormat.RG16_UNORM};
    private static final GpuFormat[] LAYERED_FORMATS = {GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA16_FLOAT,
            GpuFormat.RGBA32_UINT, GpuFormat.RG32_FLOAT, GpuFormat.RGBA16_FLOAT, GpuFormat.R32_UINT};
    private static final int OPAQUE_BYTES_PER_TEXEL = 4 + 4 + 16 + 4;
    private static final int LAYERED_BYTES_PER_TEXEL = 8 + 8 + 16 + 8 + 8 + 4;
    // Shelf heights in units; a rect takes the lowest that holds it.
    private static final int[] CLASSES = {1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024};

    private final List<List<Shelf>> shelves = new ArrayList<>();
    private final IntArrayList tops = new IntArrayList();
    private final FarGpu.Atlas images;
    private final boolean layered;
    private final int alignment;
    private final int unitsPerLayer;
    private final int maxLayers;
    private int layers;

    FarAtlas(FarGpu gpu, boolean layered) {
        this.layered = layered;
        images = gpu.atlas(layered ? LAYERED_FORMATS : OPAQUE_FORMATS, LAYER_SIZE, layered ? 1 : LEVELS);
        alignment = layered ? 1 : ALIGN;
        unitsPerLayer = LAYER_SIZE / alignment;
        maxLayers = layered ? MAX_LAYERS * OPAQUE_BYTES_PER_TEXEL * 4 / (LAYERED_BYTES_PER_TEXEL * 3) : MAX_LAYERS;
        for (int i = 0; i < CLASSES.length; i++) {
            shelves.add(new ArrayList<>());
        }
    }

    FarGpu.Atlas images() {
        return images;
    }

    FarGpu.Image plane(int index) {
        return images.plane(index);
    }

    /**
     * A rect of {@code width} by {@code height} texels (opaque rects align to {@link #ALIGN}), or {@code null} once the atlas
     * is full.
     */
    @Nullable Rect allocate(int width, int height) {
        int units = width / alignment;
        int cls = 0;
        while (CLASSES[cls] < height / alignment) {
            cls++;
        }
        for (Shelf shelf : shelves.get(cls)) {
            int x = shelf.take(units);
            if (x >= 0) {
                return new Rect(shelf, x, units);
            }
        }
        int layer = 0;
        while (layer < layers && tops.getInt(layer) + CLASSES[cls] > unitsPerLayer) {
            layer++;
        }
        if (layer == layers) {
            if (layers == maxLayers) {
                return null;
            }
            grow(Math.min(Math.max(layers * 2, 1), maxLayers));
        }
        Shelf shelf = new Shelf(layer, tops.getInt(layer), alignment, unitsPerLayer);
        tops.set(layer, shelf.y + CLASSES[cls]);
        shelves.get(cls).add(shelf);
        return new Rect(shelf, shelf.take(units), units);
    }

    void free(Rect rect) {
        rect.shelf.give(rect.x, rect.units);
    }

    void delete() {
        if (layers > 0) {
            images.delete();
            FlwMemoryTracker._freeGpuMemory(bytes(layers));
        }
        layers = 0;
        tops.clear();
        shelves.forEach(List::clear);
    }

    boolean allocated() {
        return layers > 0;
    }

    private void grow(int newLayers) {
        images.grow(newLayers, layers);
        if (layers > 0) FlwMemoryTracker._freeGpuMemory(bytes(layers));
        while (tops.size() < newLayers) {
            tops.add(0);
        }
        layers = newLayers;
        FlwMemoryTracker._allocGpuMemory(bytes(layers));
    }

    private long bytes(int layers) {
        return (long) LAYER_SIZE * LAYER_SIZE * layers
                * (layered ? LAYERED_BYTES_PER_TEXEL * 3 : OPAQUE_BYTES_PER_TEXEL * 4) / 3;
    }

    /**
     * Texel origin {@code x | y << 10 | layer << 20}, as {@code FarTile.pairs} holds it.
     */
    record Rect(Shelf shelf, int x, int units) {
        int packed() {
            return x * shelf.alignment | shelf.y * shelf.alignment << 10 | shelf.layer << 20;
        }
    }

    static final class Shelf {
        private final int layer;
        private final int y;
        private final int alignment;
        // Free runs as start, end pairs in units, ascending.
        private final IntArrayList free;

        private Shelf(int layer, int y, int alignment, int units) {
            this.layer = layer;
            this.y = y;
            this.alignment = alignment;
            free = IntArrayList.of(0, units);
        }

        private int take(int units) {
            for (int i = 0; i < free.size(); i += 2) {
                int start = free.getInt(i);
                int end = free.getInt(i + 1);
                if (end - start >= units) {
                    if (end - start == units) {
                        free.removeElements(i, i + 2);
                    } else {
                        free.set(i, start + units);
                    }
                    return start;
                }
            }
            return -1;
        }

        private void give(int start, int units) {
            int end = start + units;
            int i = 0;
            while (i < free.size() && free.getInt(i) < start) {
                i += 2;
            }
            boolean joinsPrevious = i > 0 && free.getInt(i - 1) == start;
            boolean joinsNext = i < free.size() && free.getInt(i) == end;
            if (joinsPrevious && joinsNext) {
                free.set(i - 1, free.getInt(i + 1));
                free.removeElements(i, i + 2);
            } else if (joinsPrevious) {
                free.set(i - 1, end);
            } else if (joinsNext) {
                free.set(i, start);
            } else {
                free.add(i, end);
                free.add(i, start);
            }
        }
    }
}
