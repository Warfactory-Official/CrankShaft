package dev.engine_room.flywheel.iris.engine;

import net.caffeinemc.mods.sodium.client.render.chunk.tree.BaseBiForest;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.TraversableBiForest;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.TraversableForest;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.TraversableTree;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Iris keeps the synchronous collector's tree live for visibility queries until the shadow list scope ends.
 * Only the first fallback collector in an outer scope can acquire the previous scope's bitmap on this thread.
 */
public final class ShadowForestLease {
    private static final ThreadLocal<ShadowForestLease> LOCAL = ThreadLocal.withInitial(ShadowForestLease::new);

    private int depth;
    private @Nullable Object availableOwner;
    private @Nullable BitmapForest forest;

    private ShadowForestLease() {
    }

    public static void begin(Object owner) {
        var lease = LOCAL.get();
        lease.depth++;
        if (lease.depth == 1) lease.availableOwner = owner;
    }

    public static void end() {
        var lease = LOCAL.get();
        lease.depth--;
        if (lease.depth == 0) lease.availableOwner = null;
    }

    public static @Nullable TraversableForest<TraversableTree> acquire(int x, int y, int z, float distance, Level level) {
        var lease = LOCAL.get();
        if (lease.depth != 1 || lease.availableOwner == null) return null;

        Object owner = lease.availableOwner;
        lease.availableOwner = null;
        if (!BaseBiForest.checkApplicable(distance, level)) return null;

        if (lease.forest == null || !lease.forest.matches(owner, x, y, z, distance)) {
            lease.forest = new BitmapForest(owner, x, y, z, distance);
        } else {
            lease.forest.reset();
        }
        return lease.forest;
    }

    private static final class BitmapForest extends TraversableBiForest {
        private final Object owner;
        private final float distance;

        BitmapForest(Object owner, int x, int y, int z, float distance) {
            super(x, y, z, distance);
            this.owner = owner;
            this.distance = distance;
        }

        @Override
        protected BitmapTree makeTree(int x, int y, int z) {
            return new BitmapTree(x, y, z);
        }

        boolean matches(Object owner, int x, int y, int z, float distance) {
            return this.owner == owner && baseOffsetX == x && baseOffsetY == y && baseOffsetZ == z
                    && this.distance == distance;
        }

        void reset() {
            ((BitmapTree) mainTree).clear();
            // Sodium creates the offset tree lazily on the first out-of-bounds insertion.
            secondaryTree = null;
        }
    }

    private static final class BitmapTree extends TraversableTree {
        BitmapTree(int x, int y, int z) {
            super(x, y, z);
        }

        void clear() {
            Arrays.fill(tree, 0L);
            Arrays.fill(treeReduced, 0L);
            treeDoubleReduced = 0L;
        }
    }
}
