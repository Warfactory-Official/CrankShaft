package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.iris.engine.ShadowSectionLookup;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.FallbackVisibleChunkCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FallbackVisibleChunkCollector.class)
abstract class FallbackVisibleChunkCollectorMixin {
    @Shadow
    @Final
    private SectionStorage sections;

    @Unique
    private @Nullable ShadowSectionLookup flywheel$shadowSections;

    // Iris runs renderOutOfGraph with a fresh collector for each synchronous shadow frustum.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$beginShadowTraversal(CallbackInfo _) {
        if (ShadowRenderingState.areShadowsCurrentlyBeingRendered()) {
            flywheel$shadowSections = new ShadowSectionLookup(sections);
        }
    }

    @Redirect(method = "visit(III)V", at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/storage/SectionStorage;getCurrent(III)Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;"))
    private @Nullable RenderSection flywheel$currentShadowSection(SectionStorage storage, int x, int y, int z) {
        if (flywheel$shadowSections == null) return storage.getCurrent(x, y, z);
        return flywheel$shadowSections.getCurrent(storage, x, y, z);
    }
}
