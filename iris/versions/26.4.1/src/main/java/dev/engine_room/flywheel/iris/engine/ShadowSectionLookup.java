package dev.engine_room.flywheel.iris.engine;

import dev.engine_room.flywheel.iris.mixin.ShadowQueuedSectionStorageAccessor;
import dev.engine_room.flywheel.iris.mixin.ShadowRenderRegionAccessor;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.QueuedSectionStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import org.jspecify.annotations.Nullable;

/**
 * One synchronous Iris shadow traversal. Sodium's forest visits nearby sections together, so the first
 * lookup in a region supplies the existing section array for subsequent visits.
 */
public final class ShadowSectionLookup {
    private final boolean regionsCurrent;
    private RenderSection @Nullable [] sections;
    private int originX;
    private int originY;
    private int originZ;

    public ShadowSectionLookup(SectionStorage storage) {
        // During an async cull, the render thread mutates regions immediately but queues map updates.
        // Only that thread changes either collection, so their agreement holds throughout this traversal.
        regionsCurrent = storage.getClass() == QueuedSectionStorage.class
                && ((ShadowQueuedSectionStorageAccessor) storage).flywheel$getQueuedPuts().isEmpty()
                && ((ShadowQueuedSectionStorageAccessor) storage).flywheel$getQueuedRemovals().isEmpty();
    }

    public @Nullable RenderSection getCurrent(SectionStorage storage, int x, int y, int z) {
        if (!regionsCurrent) return storage.getCurrent(x, y, z);

        int regionX = x & ~RenderRegion.REGION_WIDTH_M;
        int regionY = y & ~RenderRegion.REGION_HEIGHT_M;
        int regionZ = z & ~RenderRegion.REGION_LENGTH_M;
        if (sections != null && originX == regionX && originY == regionY && originZ == regionZ) {
            return sections[LocalSectionIndex.pack(x, y, z)];
        }

        var section = storage.getCurrent(x, y, z);
        if (section != null) {
            sections = ((ShadowRenderRegionAccessor) section.getRegion()).flywheel$getSections();
            originX = regionX;
            originY = regionY;
            originZ = regionZ;
        }
        return section;
    }
}
