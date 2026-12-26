package dev.engine_room.flywheel.iris.mixin;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.QueuedSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(QueuedSectionStorage.class)
public interface ShadowQueuedSectionStorageAccessor {
    @Accessor("queuedPuts")
    Long2ReferenceMap<RenderSection> flywheel$getQueuedPuts();

    @Accessor("queuedRemovals")
    LongSet flywheel$getQueuedRemovals();
}
