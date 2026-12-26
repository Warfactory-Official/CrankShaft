package dev.engine_room.flywheel.impl.light;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * The two vanilla storage constructors require concrete fastutil maps. Their private tables use
 * primitive get, containsKey, put, remove and clone only. Keep these implementations local to
 * those constructors. Iteration and collection views would require a different representation.
 *
 * The light worker publishes a shallow directory copy and detaches each touched shard once
 * before writing it again. Vanilla still owns the two-entry cache, the copy of each changed
 * DataLayer and the volatile publication of a complete block or sky snapshot.
 */
public final class LightStorageMaps {
    private LightStorageMaps() {
    }

    public static Long2ObjectOpenHashMap<DataLayer> sections() {
        return new LightSectionMap();
    }

    public static Long2IntOpenHashMap columns() {
        return new SkyColumnMap();
    }

    private static int shard(long section, int side, int shift) {
        int x = (SectionPos.x(section) >> shift) & (side - 1);
        int z = (SectionPos.z(section) >> shift) & (side - 1);
        return x + z * side;
    }

    private static final class LightSectionMap extends Long2ObjectOpenHashMap<DataLayer> {
        // Keep each column together. A border update spanning three adjacent columns in each
        // direction touches at most four shards, even at a negative section coordinate.
        private static final int SIDE = 16;
        private static final int COUNT = SIDE * SIDE;
        private static final Long2ObjectOpenHashMap<DataLayer> EMPTY = new Long2ObjectOpenHashMap<>();

        private final Long2ObjectOpenHashMap<DataLayer>[] shards;
        private final long[] owned = new long[COUNT / Long.SIZE];

        @SuppressWarnings("unchecked")
        LightSectionMap() {
            super(0);
            shards = new Long2ObjectOpenHashMap[COUNT];
            Arrays.fill(shards, EMPTY);
        }

        private LightSectionMap(LightSectionMap source) {
            super(0);
            shards = source.shards.clone();
            size = source.size;
            Arrays.fill(source.owned, 0L);
        }

        private Long2ObjectOpenHashMap<DataLayer> writable(int index) {
            int word = index >>> 6;
            long bit = 1L << index;
            if ((owned[word] & bit) == 0L) {
                shards[index] = shards[index].clone();
                owned[word] |= bit;
            }
            return shards[index];
        }

        @Override
        public @Nullable DataLayer get(long section) {
            return shards[shard(section, SIDE, 1)].get(section);
        }

        @Override
        public boolean containsKey(long section) {
            return shards[shard(section, SIDE, 1)].containsKey(section);
        }

        @Override
        public @Nullable DataLayer put(long section, DataLayer layer) {
            var previous = writable(shard(section, SIDE, 1)).put(section, layer);
            if (previous == null) size++;
            return previous;
        }

        @Override
        public @Nullable DataLayer remove(long section) {
            var previous = writable(shard(section, SIDE, 1)).remove(section);
            if (previous != null) size--;
            return previous;
        }

        @Override
        public LightSectionMap clone() {
            return new LightSectionMap(this);
        }
    }

    // One int per column instead of one layer per section. An 8 by 8 directory of 4 by 4
    // column tiles covers the same footprint as the section directory with one ownership word.
    private static final class SkyColumnMap extends Long2IntOpenHashMap {
        private static final int SIDE = 8;
        private static final Long2IntOpenHashMap EMPTY = new Long2IntOpenHashMap();

        private final Long2IntOpenHashMap[] shards;
        private long owned;

        SkyColumnMap() {
            super(0);
            shards = new Long2IntOpenHashMap[SIDE * SIDE];
            Arrays.fill(shards, EMPTY);
        }

        private SkyColumnMap(SkyColumnMap source) {
            super(0);
            shards = source.shards.clone();
            size = source.size;
            defRetValue = source.defRetValue;
            source.owned = 0L;
        }

        private Long2IntOpenHashMap writable(long column) {
            int index = shard(column, SIDE, 2);
            long bit = 1L << index;
            if ((owned & bit) == 0L) {
                shards[index] = shards[index].clone();
                owned |= bit;
            }
            return shards[index];
        }

        @Override
        public int get(long column) {
            // currentLowestY can change without a write to this shard. Missing columns
            // always use this snapshot's floor, including when the tile is shared.
            return shards[shard(column, SIDE, 2)].getOrDefault(column, defRetValue);
        }

        @Override
        public boolean containsKey(long column) {
            return shards[shard(column, SIDE, 2)].containsKey(column);
        }

        @Override
        public int put(long column, int height) {
            var tile = writable(column);
            int before = tile.size();
            int previous = tile.put(column, height);
            if (tile.size() == before) return previous;
            size++;
            return defRetValue;
        }

        @Override
        public int remove(long column) {
            var tile = writable(column);
            int before = tile.size();
            int previous = tile.remove(column);
            if (tile.size() == before) return defRetValue;
            size--;
            return previous;
        }

        @Override
        public SkyColumnMap clone() {
            return new SkyColumnMap(this);
        }
    }
}
