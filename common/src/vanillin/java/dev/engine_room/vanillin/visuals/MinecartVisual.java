package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visual.TickableVisual;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.impl.compat.EntityFeatureCompat;
import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.model.Models;
import dev.engine_room.flywheel.lib.model.part.InstanceTree;
import dev.engine_room.flywheel.lib.model.part.ModelTrees;
import dev.engine_room.flywheel.lib.visual.SimpleDynamicVisual;
import dev.engine_room.flywheel.lib.visual.SimpleTickableVisual;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.renderer.entity.AbstractMinecartRenderer;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartBehavior;
import net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior;
import net.minecraft.world.entity.vehicle.minecart.OldMinecartBehavior;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

public class MinecartVisual<T extends AbstractMinecart> extends VanillinEntityVisual<T> implements SimpleTickableVisual, SimpleDynamicVisual {
    private static final Identifier TEXTURE = Identifier.withDefaultNamespace("textures/entity/minecart/minecart.png");
    private static final Material MATERIAL = SimpleMaterial.builder()
                                                           .texture(TEXTURE)
                                                           .mipmap(false)
                                                           .build();

    private final InstanceTree instances;
    private final Matrix4fStack stack = new Matrix4fStack(2);
    @Nullable
    private TransformedInstance contents;
    private BlockState blockState;

    public MinecartVisual(VisualizationContext ctx, T entity, float partialTick, ModelLayerLocation layerLocation) {
        super(ctx, entity, partialTick);
        EntityFeatureCompat.observeTexture(entity.getType(), TEXTURE);

        instances = InstanceTree.create(instancerProvider(), ModelTrees.of(layerLocation, MATERIAL));
        // 26.2: Tick-plan construction overlaps vanilla's interpolation-list updates; pose in beginFrame.
        instances.visible(false);
        blockState = entity.getDisplayBlockState();
        contents = createContentsInstance();
    }

    /**
     * 26.2: contents drawn by a special renderer (chests) leave the whole cart to vanilla, as upstream's
     * {@code ENTITYBLOCK_ANIMATED} check did.
     */
    public static boolean isSupported(AbstractMinecart minecart) {
        return Models.displayBlock(minecart.getDisplayBlockState(), AbstractMinecartRenderer.BLOCK_DISPLAY_CONTEXT)
                != null;
    }

    @Nullable
    private TransformedInstance createContentsInstance() {
        if (blockState.isAir()) {
            return null;
        }

        TransformedInstance instance = instancerProvider().instancer(InstanceTypes.TRANSFORMED,
                Objects.requireNonNull(Models.displayBlock(blockState, AbstractMinecartRenderer.BLOCK_DISPLAY_CONTEXT)))
                .createInstance();
        instance.setVisible(false);
        return instance;
    }

    @Override
    public void tick(TickableVisual.Context _) {
        BlockState displayBlockState = entity.getDisplayBlockState();

        if (displayBlockState != blockState) {
            blockState = displayBlockState;
            if (contents != null) {
                contents.delete();
            }
            contents = createContentsInstance();
        }
    }

    @Override
    public void beginFrame(DynamicVisual.Context context) {
        if (!shouldUpdate(context.frustum())) {
            return;
        }

        updateInstances(context.partialTick());
    }

    @Override
    protected void setCameraVisible(boolean visible) {
        if (!visible) {
            instances.visible(false);
            if (contents != null) {
                contents.setVisible(false);
            }
        }
    }

    private void updateInstances(float partialTick) {
        stack.identity();

        MinecartBehavior behavior = entity.getBehavior();
        boolean newRender = behavior instanceof NewMinecartBehavior;

        double entityX = Mth.lerp(partialTick, entity.xOld, entity.getX());
        double entityY = Mth.lerp(partialTick, entity.yOld, entity.getY());
        double entityZ = Mth.lerp(partialTick, entity.zOld, entity.getZ());

        float xRot;
        float yRot;
        Vec3 renderPos = null;
        if (behavior instanceof NewMinecartBehavior newBehavior && newBehavior.cartHasPosRotLerp()) {
            renderPos = newBehavior.getCartLerpPosition(partialTick);
            xRot = newBehavior.getCartLerpXRot(partialTick);
            yRot = newBehavior.getCartLerpYRot(partialTick);
        } else if (newRender) {
            xRot = entity.getXRot();
            yRot = entity.getYRot();
        } else {
            xRot = entity.getXRot(partialTick);
            yRot = entity.getYRot(partialTick);
        }

        double baseX = renderPos != null ? renderPos.x : entityX;
        double baseY = renderPos != null ? renderPos.y : entityY;
        double baseZ = renderPos != null ? renderPos.z : entityZ;

        var renderOrigin = renderOrigin();
        stack.translate((float) (baseX - renderOrigin.getX()), (float) (baseY - renderOrigin.getY()),
                (float) (baseZ - renderOrigin.getZ()));

        long randomBits = entity.getId() * 493286711L;
        randomBits = randomBits * randomBits * 4392167121L + randomBits * 98761L;
        float nudgeX = (((float) (randomBits >> 16 & 7L) + 0.5f) / 8.0f - 0.5F) * 0.004f;
        float nudgeY = (((float) (randomBits >> 20 & 7L) + 0.5f) / 8.0f - 0.5F) * 0.004f;
        float nudgeZ = (((float) (randomBits >> 24 & 7L) + 0.5f) / 8.0f - 0.5F) * 0.004f;
        stack.translate(nudgeX, nudgeY, nudgeZ);

        if (newRender) {
            stack.rotateY(yRot * Mth.DEG_TO_RAD);
            stack.rotateZ(-xRot * Mth.DEG_TO_RAD);
            stack.translate(0.0F, 0.375F, 0.0F);
        } else {
            float rotation = yRot;
            float pitch = xRot;
            if (behavior instanceof OldMinecartBehavior oldBehavior) {
                Vec3 pos = oldBehavior.getPos(entityX, entityY, entityZ);
                if (pos != null) {
                    Vec3 offset1 = Objects.requireNonNullElse(oldBehavior.getPosOffs(entityX, entityY, entityZ, 0.3D),
                            pos);
                    Vec3 offset2 = Objects.requireNonNullElse(oldBehavior.getPosOffs(entityX, entityY, entityZ, -0.3D),
                            pos);

                    stack.translate((float) (pos.x - entityX), (float) ((offset1.y + offset2.y) / 2.0D - entityY),
                            (float) (pos.z - entityZ));
                    Vec3 direction = offset2.add(-offset1.x, -offset1.y, -offset1.z);
                    if (direction.length() != 0.0D) {
                        direction = direction.normalize();
                        rotation = (float) (Math.atan2(direction.z, direction.x) * 180.0D / Math.PI);
                        pitch = (float) (Math.atan(direction.y) * 73.0D);
                    }
                }
            }

            stack.translate(0.0F, 0.375F, 0.0F);
            stack.rotateY((180.0F - rotation) * Mth.DEG_TO_RAD);
            stack.rotateZ(-pitch * Mth.DEG_TO_RAD);
        }

        float hurtTime = entity.getHurtTime() - partialTick;
        float damage = Math.max(entity.getDamage() - partialTick, 0.0F);
        if (hurtTime > 0) {
            stack.rotateX(
                    (Mth.sin(hurtTime) * hurtTime * damage / 10.0F * (float) entity.getHurtDir()) * Mth.DEG_TO_RAD);
        }

        if (contents != null) {
            int displayOffset = entity.getDisplayOffset();
            stack.pushMatrix();
            stack.scale(0.75F, 0.75F, 0.75F);
            stack.translate(-0.5F, (float) (displayOffset - 8) / 16, 0.5F);
            stack.rotateY(90 * Mth.DEG_TO_RAD);
            contents.setVisible(true);
            updateContents(contents, stack, partialTick);
            stack.popMatrix();
        }

        stack.scale(-1.0F, -1.0F, 1.0F);
        if (!instances.visible()) instances.visible(true);
        instances.updateInstances(stack);

        // TODO: Use LightUpdatedVisual/ShaderLightVisual if possible.
        updateLight(partialTick);
    }

    protected void updateContents(TransformedInstance contents, Matrix4f pose, float _) {
        contents.setTransform(pose)
                .setChanged();
    }

    public void updateLight(float partialTick) {
        int packedLight = computePackedLight(partialTick);
        instances.traverse(packedLight, (instance, light) -> instance.light(light).setChanged());
        if (contents != null) {
            int displayLight = LightCoordsUtil.max(packedLight, Models.displayBlockLight(blockState));
            contents.light(displayLight).setChanged();
        }
    }

    @Override
    protected void _delete() {
        instances.delete();
        if (contents != null) {
            contents.delete();
        }
    }
}
