package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.impl.compat.EntityFeatureCompat;
import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import dev.engine_room.flywheel.lib.model.Models;
import dev.engine_room.flywheel.lib.visual.SimpleDynamicVisual;
import dev.engine_room.flywheel.lib.visual.component.ShadowComponent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.StagedVertexBuffer;
#if MC >= 26.3
import net.minecraft.client.renderer.extract.TransientBlock;
import net.minecraft.client.renderer.state.level.TransientBlockRenderState;
#else
import net.minecraft.client.renderer.block.MovingBlockRenderState;
#endif
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;

import java.util.List;

public class FallingBlockVisual extends VanillinEntityVisual<FallingBlockEntity> implements SimpleDynamicVisual {
    private final BlockState blockState;
    private final TransformedInstance instance;
    private final ShadowComponent shadowComponent;
    private final Matrix4f pose = new Matrix4f();

    /**
     * Warms both the instanced model and vanilla's moving-block renderer on the render thread after atlas reload.
     */
    public static void warmModel() {
        var state = Blocks.SAND.defaultBlockState();
        Models.block(state, state.getSeed(BlockPos.ZERO));
        warmMovingBlockRenderer(state);
    }

    private static void warmMovingBlockRenderer(BlockState state) {
        #if MC >= 26.3
        // Landings use a separate transient block even while the falling entity itself is instanced.
        var block = new TransientBlock(BlockPos.ZERO, state, TransientBlock.DEFAULT_TIME_TO_LIVE, 0L);
        var moving = new TransientBlockRenderState().movingBlockRenderState;
        moving.blockState = block.state();
        moving.blockPos = block.pos();
        moving.randomSeedPos = block.pos();
        #else
        var moving = new MovingBlockRenderState();
        moving.blockState = state;
        #endif
        var submit = new MovingBlockFeatureRenderer.Submit(new Matrix4f(), moving, 0 #if MC >= 26.3 , false #endif);
        var minecraft = Minecraft.getInstance();
        var gameRenderer = minecraft.gameRenderer;
        // Preparation runs the loader's quad consumer. Keep its vertices local and discard them before upload.
        try (var vertices = new StagedVertexBuffer(() -> "Moving block warm-up", 1024);
             var renderer = new MovingBlockFeatureRenderer()) {
            var context = new FeatureFrameContext(gameRenderer.gameRenderState().optionsRenderState, minecraft.font,
                    minecraft.getModelManager().getBlockStateModelSet(), minecraft.getBlockColors(),
                    minecraft.getTextureManager(), minecraft.getAtlasManager(), gameRenderer.lightmap(), vertices);
            renderer.prepareGroup(context, List.of(submit), false);
        }
    }

    public FallingBlockVisual(VisualizationContext ctx, FallingBlockEntity entity, float partialTick) {
        super(ctx, entity, partialTick);
        blockState = entity.getBlockState();
        instance = instancerProvider().instancer(InstanceTypes.TRANSFORMED,
                                              Models.block(blockState, blockState.getSeed(entity.getStartPos())))
                                      .createInstance();
        shadowComponent = new ShadowComponent(ctx, entity);
        animate(partialTick);
    }

    @Override
    public void beginFrame(DynamicVisual.Context ctx) {
        if (!shouldUpdate(ctx.frustum())) {
            return;
        }
        boolean draw = blockState.getRenderShape() == RenderShape.MODEL
                && blockState != level.getBlockState(entity.blockPosition());
        instance.setVisible(draw);
        if (!draw) {
            shadowComponent.radius(0.0f);
            shadowComponent.beginFrame(ctx);
            return;
        }
        animate(ctx.partialTick());
        shadowComponent.radius(0.5f);
        shadowComponent.strength(EntityFeatureCompat.shadowStrength(
                (float) (1.0 - entity.distanceToSqr(ctx.camera().position()) / 256.0)));
        shadowComponent.beginFrame(ctx);
    }

    @Override
    protected void setCameraVisible(boolean visible) {
        if (!visible) {
            instance.setVisible(false);
            shadowComponent.delete();
        }
    }

    private void animate(float partialTick) {
        var origin = renderOrigin();
        float x = (float) (Mth.lerp(partialTick, entity.xOld, entity.getX()) - origin.getX());
        float y = (float) (Mth.lerp(partialTick, entity.yOld, entity.getY()) - origin.getY());
        float z = (float) (Mth.lerp(partialTick, entity.zOld, entity.getZ()) - origin.getZ());
        pose.translation(x, y, z)
            .translate(-0.5f, 0.0f, -0.5f);
        instance.setTransform(pose)
                .light(computePackedLight(partialTick))
                .setChanged();
    }

    @Override
    protected void _delete() {
        instance.delete();
        shadowComponent.delete();
    }
}
