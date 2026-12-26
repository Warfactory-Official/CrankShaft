package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.visual.FarVisualState;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.model.part.InstanceTree;
import dev.engine_room.flywheel.lib.model.part.ModelTree;
import dev.engine_room.flywheel.lib.model.part.ModelTrees;
import dev.engine_room.flywheel.lib.visual.FarVisualStates;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.animal.golem.CopperGolemOxidationLevels;
import net.minecraft.world.level.block.CopperGolemStatueBlock;
import net.minecraft.world.level.block.WeatheringCopper;
import net.minecraft.world.level.block.entity.CopperGolemStatueBlockEntity;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

public class CopperGolemStatueVisual extends ModelTreeBlockEntityVisual<CopperGolemStatueBlockEntity> {
    private static final Map<CopperGolemStatueBlock.Pose, ModelLayerLocation> POSE_LAYERS = new EnumMap<>(
            CopperGolemStatueBlock.Pose.class);
    private static final Map<WeatheringCopper.WeatherState, Material> MATERIALS = new EnumMap<>(
            WeatheringCopper.WeatherState.class);

    static {
        POSE_LAYERS.put(CopperGolemStatueBlock.Pose.STANDING, ModelLayers.COPPER_GOLEM);
        POSE_LAYERS.put(CopperGolemStatueBlock.Pose.RUNNING, ModelLayers.COPPER_GOLEM_RUNNING);
        POSE_LAYERS.put(CopperGolemStatueBlock.Pose.SITTING, ModelLayers.COPPER_GOLEM_SITTING);
        POSE_LAYERS.put(CopperGolemStatueBlock.Pose.STAR, ModelLayers.COPPER_GOLEM_STAR);
    }

    private final ModelTree model;
    private final InstanceTree instances;
    private final PartPose retainedRootPose;
    private int packedLight;

    public CopperGolemStatueVisual(VisualizationContext ctx, CopperGolemStatueBlockEntity blockEntity,
                                   float partialTick) {
        super(ctx, blockEntity, partialTick);

        CopperGolemStatueBlock.Pose pose = blockState.getValue(CopperGolemStatueBlock.POSE);
        WeatheringCopper.WeatherState oxidation = blockState.getBlock() instanceof CopperGolemStatueBlock block
                ? block.getWeatheringState()
                : WeatheringCopper.WeatherState.UNAFFECTED;

        model = ModelTrees.of(POSE_LAYERS.get(pose), materialFor(oxidation));
        instances = InstanceTree.create(instancerProvider(), model);
        setInitialPose();
        // CopperGolemStatueModel.setupAnim.
        instances.yPos(0.0F);
        instances.zRot(Mth.PI);
        instances.updateInstancesStatic(initialPose);
        var rootPose = model.initialPose();
        retainedRootPose = new PartPose(rootPose.x(), 0, rootPose.z(), rootPose.xRot(), rootPose.yRot(), Mth.PI,
                rootPose.xScale(), rootPose.yScale(), rootPose.zScale());
    }

    private static Material materialFor(WeatheringCopper.WeatherState state) {
        return MATERIALS.computeIfAbsent(state, s -> {
            Identifier texture = CopperGolemOxidationLevels.getOxidationLevel(s).texture();
            return SimpleMaterial.builder()
                                 .texture(texture)
                                 .mipmap(false)
                                 .build();
        });
    }

    private void setInitialPose() {
        Direction facing = blockState.getValue(CopperGolemStatueBlock.FACING);
        initialPose.translation(visualPos.getX(), visualPos.getY(), visualPos.getZ())
                   .translate(0.5F, 0.0F, 0.5F)
                   .rotateY(-facing.getOpposite().toYRot() * Mth.DEG_TO_RAD);
    }

    @Override
    protected void rebaseModel(float _) {
        setInitialPose();
        instances.rebase(initialPose);
    }

    @Override
    public void updateLight(float _) {
        packedLight = computePackedLight();
        instances.traverse(instance -> {
            instance.light(packedLight)
                    .setChanged();
        });
    }

    @Override
    public void collectCrumblingInstances(Consumer<Instance> consumer) {
        instances.traverse(consumer);
    }

    @Override
    public FarVisualState retainedState() {
        return FarVisualStates.modelTree(visualizationContext, model, initialPose, retainedRootPose,
                FarVisualState.Appearance.lit(packedLight));
    }

    @Override
    protected void _delete() {
        instances.delete();
    }
}
