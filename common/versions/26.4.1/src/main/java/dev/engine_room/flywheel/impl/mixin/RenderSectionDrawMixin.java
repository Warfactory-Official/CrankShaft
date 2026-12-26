package dev.engine_room.flywheel.impl.mixin;

import dev.engine_room.flywheel.impl.SectionDrawCache;
import dev.engine_room.flywheel.impl.SectionDrawCache.Layer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionDrawMixin implements SectionDrawCache.Revision {
    @Unique
    private long flywheel$drawRevision;
    @Unique private @Nullable Layer flywheel$solid;
    @Unique private @Nullable Layer flywheel$cutout;
    @Unique private @Nullable Layer flywheel$translucent;

    // A translucent resort can replace the index allocation without replacing the section mesh.
    @Inject(method = {"vertexBufferUploadCallback", "indexBufferUploadCallback", "releaseSectionMesh"},
            at = @At("HEAD"), require = 3)
    private void flywheel$allocationChanged(CallbackInfo _) {
        flywheel$drawRevision++;
        flywheel$clearDrawLayers();
    }

    @Override
    public long flywheel$drawRevision() {
        return flywheel$drawRevision;
    }

    @Override
    public @Nullable Layer flywheel$drawLayer(ChunkSectionLayer layer) {
        return switch (layer) {
            case SOLID -> flywheel$solid;
            case CUTOUT -> flywheel$cutout;
            case TRANSLUCENT -> flywheel$translucent;
        };
    }

    @Override
    public void flywheel$drawLayer(ChunkSectionLayer layer, Layer data) {
        switch (layer) {
            case SOLID -> flywheel$solid = data;
            case CUTOUT -> flywheel$cutout = data;
            case TRANSLUCENT -> flywheel$translucent = data;
        }
    }

    @Override
    public void flywheel$clearDrawLayers() {
        flywheel$solid = null;
        flywheel$cutout = null;
        flywheel$translucent = null;
    }
}
