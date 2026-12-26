package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.visual.FarVisual;
import dev.engine_room.flywheel.api.visual.RenderOriginAwareVisual;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.visual.AbstractBlockEntityVisual;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Matrix4f;

/** A block model whose root pose can be reconstructed from its level position. */
abstract class ModelTreeBlockEntityVisual<T extends BlockEntity> extends AbstractBlockEntityVisual<T>
        implements RenderOriginAwareVisual, FarVisual {
    protected final Matrix4f initialPose = new Matrix4f();

    ModelTreeBlockEntityVisual(VisualizationContext ctx, T blockEntity, float partialTick) {
        super(ctx, blockEntity, partialTick, new BlockPos.MutableBlockPos());
        updatePosition();
    }

    private void updatePosition() {
        var origin = renderOrigin();
        ((BlockPos.MutableBlockPos) visualPos).set(pos.getX() - origin.getX(), pos.getY() - origin.getY(),
                pos.getZ() - origin.getZ());
    }

    @Override
    public final void onRenderOriginChanged(float partialTick) {
        updatePosition();
        rebaseModel(partialTick);
    }

    protected abstract void rebaseModel(float partialTick);
}
