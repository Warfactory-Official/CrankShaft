package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.visual.RenderOriginAwareVisual;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.visual.AbstractEntityVisual;
import net.minecraft.world.entity.Entity;
import org.joml.FrustumIntersection;

/** Built-in visuals that place their instances relative to the current origin in beginFrame. */
abstract class VanillinEntityVisual<T extends Entity> extends AbstractEntityVisual<T> implements RenderOriginAwareVisual {
    private boolean hiddenForCamera;

    VanillinEntityVisual(VisualizationContext ctx, T entity, float partialTick) {
        super(ctx, entity, partialTick);
    }

    @Override
    public void onRenderOriginChanged(float _) {
        resetRenderOrigin();
    }

    // Frustum-culled visuals can keep their last pose. The first-person camera entity can stay suppressed
    // across an origin change, so its old instances must be hidden until we can publish a new pose.
    protected final boolean shouldUpdate(FrustumIntersection frustum) {
        if (!isVisible(frustum)) {
            if (!hiddenForCamera && isFirstPersonCameraEntity()) {
                setCameraVisible(false);
                hiddenForCamera = true;
            }
            return false;
        }
        if (hiddenForCamera) {
            setCameraVisible(true);
            hiddenForCamera = false;
        }
        return true;
    }

    protected void setCameraVisible(boolean visible) {
    }
}
