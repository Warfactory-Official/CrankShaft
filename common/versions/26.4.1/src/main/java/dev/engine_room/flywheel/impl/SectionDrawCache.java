package dev.engine_room.flywheel.impl;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * One level renderer's CPU draw groups. The indirect path also retains their serialized bytes.
 * Every preparation still writes fresh GPU ranges and builds the frame's transforms and slices.
 */
public final class SectionDrawCache {
    private static final ScopedValue<SectionDrawCache> UPLOAD = ScopedValue.newInstance();
    private final ScopedValue.Carrier uploadScope = ScopedValue.where(UPLOAD, this);
    private int uploadIndex;
    private static final int VISIBILITY_OFFSET = 3 * Integer.BYTES;
    private final ArrayList<DynamicGpuData.ChunkSectionInfo> infos = new Rows<>(this);
    private final ArrayList<List<DynamicGpuData.IndexedDraw>> batches = new Rows<>(this);
    private @Nullable ByteBuffer packedInfos;
    private @Nullable ByteBuffer packedCommands;
    private boolean infosPacked;
    private boolean commandsPacked;
    private boolean reused;
    private final List<ArrayList<DynamicGpuData.IndexedDraw>> commands = new ArrayList<>();
    private int commandLists;
    public Layer currentLayer;
    private RenderSection[] sections = new RenderSection[0];
    private SectionMesh[] meshes = new SectionMesh[0];
    private long[] origins = new long[0];
    private long[] revisions = new long[0];
    private int count;
    private @Nullable SectionRenderDispatcher dispatcher;
    private boolean ordered;
    private long fadeDuration;
    private final LongArrayList fading = new LongArrayList();
    private float[] fadeValues = new float[0];
    private int largestIndexCount;
    private @Nullable Map<ChunkSectionLayer, List<?>> groups;

    // Both preparation strategies consume the draw lists before returning the frame's GPU slices.
    public ArrayList<DynamicGpuData.IndexedDraw> nextCommands() {
        if (commandLists == commands.size()) {
            commands.add(new ArrayList<>());
        }
        return commands.get(commandLists++);
    }

    public ArrayList<DynamicGpuData.ChunkSectionInfo> infos() {
        return infos;
    }

    // Write a new command list directly to the mapped buffer. Only pack a copy once there is a hit.
    public boolean reuseCommands() {
        return reused;
    }

    // Vanilla populates this list in submission order, reversing both groups and draws for sorted translucency.
    public ArrayList<List<DynamicGpuData.IndexedDraw>> nextBatches() {
        batches.clear();
        return batches;
    }

    /** Identifies this renderer's lists at the synchronous storage writes. Other callers use vanilla serialization. */
    public static final class Rows<T> extends ArrayList<T> {
        public final SectionDrawCache owner;

        private Rows(SectionDrawCache owner) {
            this.owner = owner;
        }
    }

    private static ByteBuffer packingBuffer(@Nullable ByteBuffer buffer, int bytes) {
        if (buffer == null || buffer.capacity() < bytes) {
            return ByteBuffer.allocate(Mth.smallestEncompassingPowerOfTwo(bytes)).order(ByteOrder.nativeOrder());
        }
        return buffer.clear();
    }

    /** Copy contiguous instanced section metadata into the current non-mapped storage's CPU staging range. */
    public void writeInfos(ByteBuffer destination, int offset, int stride) {
        int bytes = infos.size() * stride;
        if (!infosPacked) {
            packedInfos = packingBuffer(packedInfos, bytes);
            int fade = 0;
            for (int i = 0; i < infos.size(); i++) {
                var info = infos.get(i);
                float visibility = info.visibility() == 1.0f ? 1.0f : fadeValues[fade++];
                // DynamicGpuData.ChunkSectionInfo: ivec3 origin, float visibility, ivec2 vertex offsets.
                packedInfos.position(i * stride);
                packedInfos.putInt(info.x());
                packedInfos.putInt(info.y());
                packedInfos.putInt(info.z());
                packedInfos.putFloat(visibility);
                packedInfos.putInt(info.bufferStartOffset());
                packedInfos.putInt(info.bakedBufferOffset());
            }
            infosPacked = true;
        }
        destination.position(offset);
        destination.put(packedInfos.array(), 0, bytes);
    }

    /** Copy vanilla's ordered batches into the newly mapped range, whose position starts at zero. */
    public void writeCommands(ByteBuffer destination, int stride) {
        // Each extracted command refers to its own section-info row by baseInstance.
        int bytes = infos.size() * stride;
        if (!commandsPacked) {
            packedCommands = packingBuffer(packedCommands, bytes);
            for (int i = 0; i < batches.size(); i++) {
                var batch = batches.get(i);
                for (int j = 0; j < batch.size(); j++) {
                    batch.get(j).write(packedCommands);
                }
            }
            commandsPacked = true;
        }
        destination.position(0);
        destination.put(packedCommands.array(), 0, bytes);
    }

    /**
     * Returns the largest sequential index count on a hit, or -1 after preparing the next extraction.
     * The caller's map is fresh. Vanilla only reads the cached groups, including through reversed views.
     */
    public int prepare(@Nullable SectionRenderDispatcher dispatcher, List<RenderSection> visible,
                       boolean ordered, long fadeDuration, Map<ChunkSectionLayer, List<?>> destination) {
        if (groups != null && dispatcher != null && dispatcher == this.dispatcher && ordered == this.ordered
                && fadeDuration == this.fadeDuration && visible.size() == count && matches(dispatcher, visible)) {
            reused = true;
            destination.putAll(groups);
            return largestIndexCount;
        }

        groups = null;
        infos.clear();
        for (int i = 0; i < commandLists; i++) {
            commands.get(i).clear();
        }
        commandLists = 0;
        int size = visible.size();
        if (size > sections.length) {
            int capacity = Mth.smallestEncompassingPowerOfTwo(size);
            sections = new RenderSection[capacity];
            meshes = new SectionMesh[capacity];
            origins = new long[capacity];
            revisions = new long[capacity];
        } else if (size < count) {
            Arrays.fill(sections, size, count, null);
            Arrays.fill(meshes, size, count, null);
        }
        count = 0;
        this.dispatcher = dispatcher;
        this.ordered = ordered;
        this.fadeDuration = fadeDuration;
        fading.clear();
        return -1;
    }

    private boolean matches(SectionRenderDispatcher dispatcher, List<RenderSection> visible) {
        dispatcher.lock();
        try {
            for (int i = 0; i < count; i++) {
                RenderSection section = visible.get(i);
                if (section != sections[i] || section.getSectionMesh() != meshes[i]
                        || section.getRenderOrigin().asLong() != origins[i]
                        || section.flywheel$drawRevision() != revisions[i]) {
                    return false;
                }
            }
            if (!fading.isEmpty()) refreshFades(Util.getMillis());
            return true;
        } finally {
            dispatcher.unlock();
        }
    }

    // Capture the mesh vanilla actually read under the copy lock. A worker can publish an empty mesh
    // before acquiring that lock to release the previous allocation.
    public void capture(RenderSection section, SectionMesh mesh) {
        sections[count] = section;
        meshes[count] = mesh;
        origins[count] = section.getRenderOrigin().asLong();
        revisions[count] = section.flywheel$drawRevision();
        count++;
    }

    public void visibility(float visibility) {
        if (visibility != 1.0f) {
            // Capture runs once per section. Each layer appends one info after sampling visibility.
            int index = fading.size();
            if (index == fadeValues.length) {
                fadeValues = Arrays.copyOf(fadeValues, Math.max(16, index * 2));
            }
            fadeValues[index] = visibility;
            fading.add(((long) (count - 1) << 32) | infos.size());
        }
    }

    private void refreshFades(long now) {
        int pending = 0;
        for (int i = 0; i < fading.size(); i++) {
            long entry = fading.getLong(i);
            var section = sections[(int) (entry >>> 32)];
            int row = (int) entry;
            float visibility = section.getVisibility(now, fadeDuration);
            if (infosPacked) {
                packedInfos.putFloat(row * DynamicGpuData.CHUNK_SECTION_UBO_SIZE + VISIBILITY_OFFSET, visibility);
            }
            if (visibility != 1.0f) {
                if (pending != i) fading.set(pending, entry);
                fadeValues[pending] = visibility;
                pending++;
            } else {
                var info = infos.get(row);
                infos.set(row, new DynamicGpuData.ChunkSectionInfo(info.x(), info.y(), info.z(), visibility,
                        info.bufferStartOffset(), info.bakedBufferOffset()));
            }
        }
        fading.size(pending);
    }

    public boolean hasFades() {
        return !fading.isEmpty();
    }

    /**
     * Both vanilla section upload strategies serialize immediately in extraction order. Bind the sampled
     * visibilities for that write only, leaving the immutable rows and previously returned GPU slices alone.
     */
    public <T> T withFades(ScopedValue.CallableOp<T, RuntimeException> write) {
        int previous = uploadIndex;
        uploadIndex = 0;
        try {
            return uploadScope.call(write);
        } finally {
            uploadIndex = previous;
        }
    }

    public static float uploadVisibility(DynamicGpuData.ChunkSectionInfo info, float original) {
        if (original == 1.0f || !UPLOAD.isBound()) return original;
        return UPLOAD.get().nextVisibility(info, original);
    }

    private float nextVisibility(DynamicGpuData.ChunkSectionInfo info, float original) {
        // Only this upload's next fading row consumes a sample.
        if (uploadIndex == fading.size() || infos.get((int) fading.getLong(uploadIndex)) != info) return original;
        return fadeValues[uploadIndex++];
    }

    public void finish(Map<ChunkSectionLayer, List<?>> groups, int largestIndexCount) {
        currentLayer = null;
        infosPacked = false;
        commandsPacked = false;
        reused = false;
        this.groups = groups;
        this.largestIndexCount = largestIndexCount;
    }

    /** Geometry allocation changes on a render section, read and written under its dispatcher's copy lock. */
    public interface Revision {
        long flywheel$drawRevision();

        @Nullable Layer flywheel$drawLayer(ChunkSectionLayer layer);

        void flywheel$drawLayer(ChunkSectionLayer layer, Layer data);

        void flywheel$clearDrawLayers();
    }

    /** Stable until the owning section changes its allocation, even as the visible list rotates. */
    public static final class Layer {
        public final SectionRenderDispatcher.RenderSectionBufferSlice slice;
        private DynamicGpuData.@Nullable ChunkSectionInfo info;
        private DynamicGpuData.@Nullable IndexedDraw command;

        public Layer(SectionRenderDispatcher.RenderSectionBufferSlice slice) {
            this.slice = slice;
        }

        public DynamicGpuData.ChunkSectionInfo info(int x, int y, int z, float visibility, int start, int baked) {
            // During a fade only the sampled float changes. A settled row can serialize directly.
            if (info == null || (info.visibility() == 1.0f) != (visibility == 1.0f)
                    || info.x() != x || info.y() != y || info.z() != z) {
                info = new DynamicGpuData.ChunkSectionInfo(x, y, z, visibility, start, baked);
            }
            return info;
        }

        public DynamicGpuData.IndexedDraw command(int indices, int instances, int firstIndex, int baseVertex, int baseInstance) {
            // The section's position in the current metadata stream can change with the view.
            if (command == null || command.baseInstance() != baseInstance) {
                command = new DynamicGpuData.IndexedDraw(indices, instances, firstIndex, baseVertex, baseInstance);
            }
            return command;
        }
    }
}
