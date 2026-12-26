package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.iris.engine.ShadowForestLease;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.FallbackVisibleChunkCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.SectionTree;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.TraversableForest;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.TraversableTree;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SectionTree.class)
abstract class ShadowSectionTreeMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/tree/TraversableForest;createTraversableForest(IIIFLnet/minecraft/world/level/Level;)Lnet/caffeinemc/mods/sodium/client/render/chunk/tree/TraversableForest;"))
    private TraversableForest<TraversableTree> flywheel$shadowForest(int x, int y, int z, float distance, Level level) {
        if ((Object) this instanceof FallbackVisibleChunkCollector) {
            var forest = ShadowForestLease.acquire(x, y, z, distance, level);
            if (forest != null) return forest;
        }
        return TraversableForest.createTraversableForest(x, y, z, distance, level);
    }
}
