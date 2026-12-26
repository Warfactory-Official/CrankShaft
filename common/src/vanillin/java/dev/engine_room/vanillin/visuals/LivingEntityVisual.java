package dev.engine_room.vanillin.visuals;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.engine_room.flywheel.api.material.CardinalLightingMode;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.material.WriteMask;
import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.compat.lib.PoseStackOps;
import dev.engine_room.flywheel.impl.compat.EntityFeatureCompat;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import dev.engine_room.flywheel.lib.material.CutoutShaders;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.model.Models;
import dev.engine_room.flywheel.lib.model.PackIdentity;
import dev.engine_room.flywheel.lib.model.PackTaggedModel;
import dev.engine_room.flywheel.lib.model.part.InstanceTree;
import dev.engine_room.flywheel.lib.model.part.ModelTree;
import dev.engine_room.flywheel.lib.model.part.ModelTrees;
import dev.engine_room.flywheel.lib.visual.component.FireComponent;
import dev.engine_room.flywheel.lib.visual.component.NameTagComponent;
import dev.engine_room.flywheel.lib.visual.component.ShadowComponent;
import dev.engine_room.flywheel.lib.visual.util.HeldItemPoses;
import dev.engine_room.flywheel.lib.visual.util.ItemStackSlot;
import dev.engine_room.vanillin.item.ItemModels;
import dev.engine_room.vanillin.item.SpecialItemModels;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ArmedModel;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.HeadedModel;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.model.object.equipment.ElytraModel;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.entity.ArmorModelSet;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.layers.CustomHeadLayer;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.EquipmentAssetManager;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.*;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.equipment.EquipmentAsset;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Instanced equivalent of vanilla {@code LivingEntityRenderer}: the baked {@link ModelPart} tree as one
 * {@link InstanceTree}, reposed off a render-thread snapshot; protected per-mob hooks come via {@link Config}.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class LivingEntityVisual<T extends LivingEntity> extends EntityModelVisual<T, LivingEntityRenderState> {
    private static final Logger LOGGER = LoggerFactory.getLogger(LivingEntityVisual.class);
    private static final Set<EntityType<?>> MISMATCH_WARNED = ConcurrentHashMap.newKeySet();
    // Body-equipment base material, polygon-offset so coplanar equipment (strider saddle) wins the depth test.
    private static final Map<Identifier, Material> EQUIPMENT_MATERIALS = new ConcurrentHashMap<>();
    #if MC >= 26.3
    private static final Map<Identifier, Material> EQUIPMENT_CRACK_MATERIALS = new ConcurrentHashMap<>();
    #endif
    // WingsLayer pushes the elytra 0.125 behind the body before rendering.
    private static final Matrix4fc WINGS_OFFSET = new Matrix4f().translate(0.0F, 0.0F, 0.125F);
    private static final Map<Identifier, Material> TRANSLUCENT_BODY_MATERIALS = new ConcurrentHashMap<>();
    private static final Map<DynamicKey, Material> DYNAMIC_OVERLAY_MATERIALS = new ConcurrentHashMap<>();
    private static final Map<Material, PackIdentity> IRIS_ROUTES = new ConcurrentHashMap<>();
    private final Config config;
    private final PoseStack handPose = new PoseStack();
    private final boolean heldItemsActive;
    @Nullable
    private final HandSlot rightSlot;
    @Nullable
    private final HandSlot leftSlot;
    private final boolean customHeldActive;
    @Nullable
    private final HandSlot[] customSlots;
    private final boolean headItemActive;
    @Nullable
    private final HandSlot headSlot;
    private final boolean armorActive;
    @Nullable
    private final InstancedArmorLayer armor;
    private final boolean bodyEquipmentActive;
    @Nullable
    private final InstancedEquipmentLayer[] bodyEquip;
    private final EntityModelVisual.Rigs @Nullable [] equipSelfRigs;
    private final boolean overlaysActive;
    @Nullable
    private final Map<String, Integer> boneIndex;
    private final boolean blockDecorationsActive;
    private final boolean dynamicBlocksActive;
    @Nullable
    private InstancedSpecialItem wornHead;
    @Nullable
    private InstancedOverlayLayer overlayLayer;
    @Nullable
    private InstancedBlockDecorations blockDecos;
    @Nullable
    private InstancedDynamicBlocks blockDynamics;
    @Nullable
    private FireComponent fire;
    @Nullable
    private ShadowComponent shadow;
    @Nullable
    private NameTagComponent nameTag;

    public LivingEntityVisual(VisualizationContext ctx, T entity, float partialTick, Config config) {
        super(ctx, entity, partialTick, modelLayers(config), modelFactories(config),
                renderer -> (EntityModel) ((LivingEntityRenderer) renderer).getModel());
        this.config = config;

        // ItemInHandLayer exists only on ArmedModel/ArmedEntityRenderState renderers; gate on both so the capture cast is safe.
        this.heldItemsActive = config.heldItems && model(
                0) instanceof ArmedModel && state instanceof ArmedEntityRenderState;
        this.rightSlot = heldItemsActive ? new HandSlot() : null;
        this.leftSlot = heldItemsActive ? new HandSlot() : null;

        this.customHeldActive = !config.customHeldItems.isEmpty();
        if (customHeldActive) {
            this.customSlots = new HandSlot[config.customHeldItems.size()];
            for (int i = 0; i < customSlots.length; i++) {
                customSlots[i] = new HandSlot();
            }
        } else {
            this.customSlots = null;
        }

        this.headItemActive = config.headTransforms != null && model(0) instanceof HeadedModel;
        this.headSlot = headItemActive ? new HandSlot() : null;

        this.armorActive = config.armorSet != null && state instanceof HumanoidRenderState;
        this.overlaysActive = !config.overlays.isEmpty();
        this.blockDecorationsActive = !config.blockDecorations.isEmpty();
        this.dynamicBlocksActive = !config.dynamicBlocks.isEmpty();
        this.bodyEquipmentActive = !config.bodyEquipment.isEmpty();
        if (EntityFeatureCompat.ACTIVE) {
            for (Overlay overlay : config.overlays) {
                if (overlay.material() != null) {
                    EntityFeatureCompat.observeTexture(entity.getType(), overlay.material().texture());
                }
            }
        }
        if (config.modelVariants != null && (heldItemsActive || customHeldActive || armorActive || overlaysActive
                || blockDecorationsActive || dynamicBlocksActive || bodyEquipmentActive)) {
            // The decoration layers pose off a single bone-name map; per-variant bone maps are not wired.
            throw new IllegalArgumentException("model variants do not compose with decoration layers");
        }
        float[] bodyRest = null;
        if (armorActive || overlaysActive || blockDecorationsActive || dynamicBlocksActive || bodyEquipmentActive) {
            Map<String, Integer> index = new HashMap<>();
            String[] names = partNames(0);
            for (int i = 0; i < names.length; i++) {
                index.putIfAbsent(names[i], i);
            }
            this.boneIndex = index;
            // Body rest poses: equipment poses as rest_layer + (captured - rest_body), since vanilla's layer
            // setupAnim writes angles absolutely but leaves pivots at the layer bake's rest.
            bodyRest = restPoses(parts(0));
        } else {
            this.boneIndex = null;
        }
        EquipmentAssetManager assets = (armorActive || bodyEquipmentActive)
                ? Minecraft.getInstance().getEntityRenderDispatcher().equipmentAssets : null;
        this.armor = armorActive ? new InstancedArmorLayer(instancerProvider(), assets, config.armorSet,
                config.armorBaby, boneIndex, bodyRest, entity.getType()) : null;
        if (bodyEquipmentActive) {
            this.bodyEquip = new InstancedEquipmentLayer[config.bodyEquipment.size()];
            EntityModelVisual.Rigs[] selfRigs = null;
            for (int i = 0; i < bodyEquip.length; i++) {
                BodyEquipment be = config.bodyEquipment.get(i);
                bodyEquip[i] = new InstancedEquipmentLayer(instancerProvider(), assets, be, boneIndex, bodyRest,
                        entity.getType());
                if (be.selfAnimated() != null) {
                    if (selfRigs == null) {
                        selfRigs = new EntityModelVisual.Rigs[bodyEquip.length];
                    }
                    selfRigs[i] = EntityModelVisual.rigs(be.modelLayer(), be.selfAnimated());
                }
            }
            this.equipSelfRigs = selfRigs;
        } else {
            this.bodyEquip = null;
            this.equipSelfRigs = null;
        }

        createComponents();
    }

    /**
     * Registers the armor layer's shader variants for warm-up. Before the resource-apply warm-up (client
     * initialization); any thread.
     */
    public static void registerWarmupVariants() {
        InstancedArmorLayer.registerWarmupVariants();
    }

    static Material materialFor(Identifier texture) {
        return EntityModelVisual.materialFor(texture);
    }

    static Material equipmentMaterial(Identifier texture) {
        return EQUIPMENT_MATERIALS.computeIfAbsent(texture, tex -> SimpleMaterial.builderOf(materialFor(tex))
                                                                                 .polygonOffset(true)
                                                                                 .build());
    }

    #if MC >= 26.3
    static Material equipmentCrackMaterial(Identifier texture) {
        // 26.3: WolfArmorLayer gives translucent cracks the equipment's view offset and alpha cutout.
        return EQUIPMENT_CRACK_MATERIALS.computeIfAbsent(texture, tex -> irisRouted(SimpleMaterial.builderOf(
                dynamicOverlayMaterial(tex, OverlayKind.TRANSLUCENT))
                .polygonOffset(true)
                .cutout(CutoutShaders.ONE_TENTH)
                .build(), PackIdentity.ENTITIES_TRANSLUCENT));
    }
    #endif

    static Material translucentBodyMaterial(Identifier texture) {
        return TRANSLUCENT_BODY_MATERIALS.computeIfAbsent(texture, tex -> SimpleMaterial.builder()
                                                                                        .transparency(
                                                                                                Transparency.ORDER_INDEPENDENT)
                                                                                        .backfaceCulling(false)
                                                                                        .mipmap(false)
                                                                                        .texture(tex)
                                                                                        .build());
    }

    static Material overlayMaterial(Identifier texture, OverlayKind kind) {
        SimpleMaterial.Builder builder = SimpleMaterial.builder()
                                                       .backfaceCulling(false)
                                                       .mipmap(false)
                                                       .texture(texture);
        switch (kind) {
            case CUTOUT -> builder.cutout(CutoutShaders.ONE_TENTH);
            case COPLANAR -> builder.cutout(CutoutShaders.ONE_TENTH)
                                    .polygonOffset(true);
            case TRANSLUCENT -> builder.transparency(Transparency.ORDER_INDEPENDENT);
            // EYES pipeline: no cardinal lighting. entityTranslucentEmissive keeps it (per-face).
            // 26.2: EYES blends TRANSLUCENT (1.21.1 additive).
            case EMISSIVE -> builder.transparency(Transparency.TRANSLUCENT)
                                    .writeMask(WriteMask.COLOR)
                                    .cardinalLightingMode(CardinalLightingMode.OFF);
            case EMISSIVE_TRANSLUCENT -> builder.transparency(Transparency.ORDER_INDEPENDENT)
                                                .writeMask(WriteMask.COLOR)
                                                .cutout(CutoutShaders.ONE_TENTH);
        }
        Material material = builder.build();
        switch (kind) {
            case EMISSIVE, EMISSIVE_TRANSLUCENT -> irisRouted(material, PackIdentity.SPIDER_EYES);
            case TRANSLUCENT -> irisRouted(material, PackIdentity.ENTITIES_TRANSLUCENT);
            default -> {
            }
        }
        return material;
    }

    /**
     * Under a shaderpack, overlays drawn with {@code material} take {@code route}: the program Iris draws the vanilla
     * layer through. Register while configuring visualizers.
     */
    public static Material irisRouted(Material material, PackIdentity route) {
        IRIS_ROUTES.put(material, route);
        return material;
    }

    static ModelTree overlayTree(ModelLayerLocation layer, Material material) {
        ModelTree tree = ModelTrees.of(layer, material);
        PackIdentity route = IRIS_ROUTES.get(material);
        return route == null ? tree : PackTaggedModel.tag(tree, List.of(route));
    }

    static Material dynamicOverlayMaterial(Identifier texture, OverlayKind kind) {
        return DYNAMIC_OVERLAY_MATERIALS.computeIfAbsent(new DynamicKey(texture, kind),
                k -> overlayMaterial(k.texture(), k.kind()));
    }

    private static ModelLayerLocation[] modelLayers(Config config) {
        if (config.modelVariants == null) {
            return new ModelLayerLocation[]{config.layer};
        }
        ModelLayerLocation[] layers = new ModelLayerLocation[config.modelVariants.size()];
        for (int i = 0; i < layers.length; i++) {
            layers[i] = config.modelVariants.get(i).layer();
        }
        return layers;
    }

    private static Function<ModelPart, ? extends EntityModel<LivingEntityRenderState>>[] modelFactories(Config config) {
        Function<ModelPart, ? extends EntityModel<LivingEntityRenderState>>[] factories = new Function[
                config.modelVariants == null ? 1 : config.modelVariants.size()];
        if (config.modelVariants == null) {
            factories[0] = (Function) config.modelFactory;
        } else {
            for (int i = 0; i < factories.length; i++) {
                factories[i] = (Function) config.modelVariants.get(i).factory();
            }
        }
        return factories;
    }

    static float[] posedFloats(ModelPart[] parts) {
        float[] out = new float[parts.length * 9];
        writePoses(parts, out);
        return out;
    }

    private static void writePoses(ModelPart[] parts, float[] out) {
        for (int i = 0; i < parts.length; i++) {
            writePose(out, i * 9, parts[i]);
        }
    }

    static float[] layerRestPoses(ModelLayerLocation layer) {
        return EntityModelVisual.layerRestPoses(layer);
    }

    static int[] resolveBonePath(@Nullable String path, Map<String, Integer> boneIndex) {
        if (path == null) {
            return new int[0];
        }
        String[] segments = path.split("/", -1);
        int[] chain = new int[segments.length];
        for (int i = 0; i < segments.length; i++) {
            Integer index = boneIndex.get(segments[i]);
            if (index == null) {
                return new int[0];
            }
            chain[i] = index;
        }
        return chain;
    }

    private static void hideSlot(@Nullable HandSlot slot) {
        if (slot == null) {
            return;
        }
        if (slot.instance != null && slot.visible) {
            slot.instance.setVisible(false);
            slot.visible = false;
        }
        hideSpecial(slot);
        slot.visual.hide();
    }

    private static void hideSpecial(HandSlot slot) {
        if (slot.special != null) {
            slot.special.hide();
        }
    }

    private static void deleteSlot(@Nullable HandSlot slot) {
        if (slot == null) {
            return;
        }
        if (slot.instance != null) {
            slot.instance.delete();
            slot.instance = null;
        }
        if (slot.special != null) {
            slot.special.delete();
            slot.special = null;
        }
        slot.visual.delete();
    }

    // Port: inline of protected setupRotations (can't AT-widen without breaking subclass overrides); public so per-mob rotation overrides can reuse it as their base.
    public static void baseRotations(PoseStack pose, LivingEntityRenderState s, float bodyRot, float entityScale,
                                     float flipDegrees) {
        baseRotations(pose, s, bodyRot, entityScale, flipDegrees, s.isFullyFrozen);
    }

    public static void baseRotations(PoseStack pose, LivingEntityRenderState s, float bodyRot, float entityScale,
                                     float flipDegrees, boolean shaking) {
        if (shaking) {
            bodyRot += (float) (Math.cos(Mth.floor(s.ageInTicks) * 3.25F) * Math.PI * 0.4F);
        }
        if (!s.hasPose(Pose.SLEEPING)) {
            PoseStackOps.rotateDegrees(pose, Axis.YP, 180.0F - bodyRot);
        }
        if (s.deathTime > 0.0F) {
            float fall = (s.deathTime - 1.0F) / 20.0F * 1.6F;
            fall = Mth.sqrt(fall);
            if (fall > 1.0F) {
                fall = 1.0F;
            }
            PoseStackOps.rotateDegrees(pose, Axis.ZP, fall * flipDegrees);
        } else if (s.isAutoSpinAttack) {
            PoseStackOps.rotateDegrees(pose, Axis.XP, -90.0F - s.xRot);
            PoseStackOps.rotateDegrees(pose, Axis.YP, s.ageInTicks * -75.0F);
        } else if (s.hasPose(Pose.SLEEPING)) {
            Direction bed = s.bedOrientation;
            float angle = bed != null ? sleepDirectionToRotation(bed) : bodyRot;
            PoseStackOps.rotateDegrees(pose, Axis.YP, angle);
            PoseStackOps.rotateDegrees(pose, Axis.ZP, flipDegrees);
            PoseStackOps.rotateDegrees(pose, Axis.YP, 270.0F);
        } else if (s.isUpsideDown) {
            pose.translate(0.0F, (s.boundingBoxHeight + 0.1F) / entityScale, 0.0F);
            PoseStackOps.rotateDegrees(pose, Axis.ZP, 180.0F);
        }
    }

    private static float sleepDirectionToRotation(Direction direction) {
        return switch (direction) {
            case SOUTH -> 90.0F;
            case WEST -> 0.0F;
            case NORTH -> 270.0F;
            case EAST -> 180.0F;
            default -> 0.0F;
        };
    }

    @Override
    public void beginFrame(DynamicVisual.Context ctx) {
        if (config.vanillaHandles(entity)) {
            hideBody();
            deleteComponents();
            return;
        }
        if (fire == null) {
            createComponents();
        }

        double shadowDistSq = entity.distanceToSqr(ctx.camera().position());
        shadow.radius(config.shadowRadius != null ? config.shadowRadius.radius(entity)
                : renderer.shadowRadius * entity.getScale() * entity.getAgeScale());
        shadow.strength(EntityFeatureCompat.shadowStrength((float) (1.0 - shadowDistSq / 256.0)));

        fire.beginFrame(ctx);
        shadow.beginFrame(ctx);
        nameTag.beginFrame(ctx);

        super.beginFrame(ctx);
    }

    @Override
    protected void setupRootPose(PoseStack pose, LivingEntityRenderState state) {
        if (state.hasPose(Pose.SLEEPING) && state.bedOrientation != null) {
            float headOffset = state.eyeHeight - 0.1F;
            pose.translate(-state.bedOrientation.getStepX() * headOffset, 0.0F,
                    -state.bedOrientation.getStepZ() * headOffset);
        }
        float scale = state.scale;
        pose.scale(scale, scale, scale);
        if (config.rotations != null) {
            config.rotations.apply(pose, state, state.bodyRot, scale);
        } else {
            boolean shaking = config.shaking != null ? config.shaking.shaking(state) : state.isFullyFrozen;
            baseRotations(pose, state, state.bodyRot, scale, config.flipDegrees, shaking);
        }
        pose.scale(-1.0F, -1.0F, 1.0F);
        if (config.scale != null) {
            config.scale.apply(state, pose);
        }
        pose.translate(0.0F, -1.501F, 0.0F);
    }

    @Override
    protected int modelVariant(LivingEntityRenderState state) {
        return config.variantSelector == null ? 0 : config.variantSelector.applyAsInt(state);
    }

    @Override
    protected Material material(Identifier texture) {
        return config.translucentBody ? translucentBodyMaterial(texture) : materialFor(texture);
    }

    @Override
    protected Identifier texture(LivingEntityRenderState state) {
        Identifier texture = config.bodyTexture == null ? null : config.bodyTexture.apply(state);
        if (texture == null) {
            texture = ((LivingEntityRenderer) renderer).getTextureLocation(state);
        }
        return texture;
    }

    @Override
    protected int overlay(LivingEntityRenderState state) {
        float whiteProgress = config.whiteOverlay == null ? 0.0F : config.whiteOverlay.apply(state);
        return LivingEntityRenderer.getOverlayCoords(state, whiteProgress);
    }

    @Override
    protected int bodyColor(LivingEntityRenderState state) {
        return config.bodyColor == null ? -1 : config.bodyColor.applyAsInt(state);
    }

    @Override
    @Nullable
    protected Object captureExtra(LivingEntityRenderState state, EntityModel<LivingEntityRenderState> model,
                                  Matrix4fc _) {
        var extra = (LivingExtra) reusableExtra();
        if (extra == null) extra = new LivingExtra(this);

        if (heldItemsActive) {
            var armed = (ArmedEntityRenderState) state;
            captureHand(extra.right, HumanoidArm.RIGHT, armed, model);
            captureHand(extra.left, HumanoidArm.LEFT, armed, model);
        }

        if (armorActive) {
            var humanoid = (HumanoidRenderState) state;
            extra.helmet = humanoid.headEquipment;
            extra.chest = humanoid.chestEquipment;
            extra.legs = humanoid.legsEquipment;
            extra.feet = humanoid.feetEquipment;
        }

        if (dynamicBlocksActive) {
            for (int i = 0; i < extra.dynamicBlocks.length; i++) {
                extra.dynamicBlocks[i] = config.dynamicBlocks.get(i).state().apply(entity);
            }
        }
        extra.heldItemsShown = config.heldItemsVisible == null || config.heldItemsVisible.test(state);

        if (overlaysActive) {
            for (int i = 0; i < extra.overlayColors.length; i++) {
                Overlay overlay = config.overlays.get(i);
                extra.overlayColors[i] = overlay.color() == null ? -1 : overlay.color().applyAsInt(state);
                extra.overlayTextures[i] = overlay.textureResolver() == null ? null : overlay.textureResolver().apply(state);
                EntityFeatureCompat.observeTexture(entity.getType(), extra.overlayTextures[i]);
            }
        }

        if (customHeldActive) {
            for (int i = 0; i < extra.customHeld.length; i++) {
                CustomHeldItem item = config.customHeldItems.get(i);
                HandCapture hand = extra.customHeld[i];
                hand.stack = item.stack().apply(entity);
                boolean visible = item.visible() == null || item.visible().test(state);
                hand.local = visible && !hand.stack.isEmpty() ? item.pose().pose(model, state) : null;
            }
        }

        if (bodyEquipmentActive) {
            for (int i = 0; i < extra.bodyEquipItems.length; i++) {
                BodyEquipment equipment = config.bodyEquipment.get(i);
                extra.bodyEquipItems[i] = equipment.item().apply(entity);
                extra.bodyEquipRidden[i] = equipment.ridden() == null || equipment.ridden().test(state);
                extra.bodyEquipFallback[i] = equipment.fallbackAsset() != null
                        && (equipment.fallbackWhen() == null || equipment.fallbackWhen().test(state));
                if (equipSelfRigs != null && equipSelfRigs[i] != null) {
                    EntityModelVisual.Rig rig = equipSelfRigs[i].get();
                    ((EntityModel<LivingEntityRenderState>) rig.model()).setupAnim(state);
                    if (extra.bodyEquipSelfPose[i] == null) {
                        extra.bodyEquipSelfPose[i] = new float[rig.parts().length * 9];
                    }
                    writePoses(rig.parts(), extra.bodyEquipSelfPose[i]);
                }
            }
        }

        extra.conditionMask = evaluateConditions(state);
        extra.ageInTicks = state.ageInTicks;
        if (headItemActive) extra.head = captureHead(model, extra.head);
        return extra;
    }

    @Nullable
    private HeadCapture captureHead(EntityModel<LivingEntityRenderState> model, @Nullable HeadCapture head) {
        ItemStack stack = entity.getItemBySlot(EquipmentSlot.HEAD);
        if (stack.isEmpty()) {
            return null;
        }
        CustomHeadLayer.Transforms transforms = config.headTransforms;
        if (stack.getItem() instanceof BlockItem block && block.getBlock() instanceof AbstractSkullBlock skull) {
            var previous = head != null && head.skull != null ? head.skull.getFirst().key() : null;
            var key = SpecialItemModels.skullKey(skull.getType(), stack.get(DataComponents.PROFILE), previous);
            if (key == null) {
                // Modded skull type: no known bake, and vanilla is suppressed -- hidden.
                return null;
            }
            PoseStack ps = handPose;
            ps.setIdentity();
            ps.scale(transforms.horizontalScale(), 1.0F, transforms.horizontalScale());
            model.root().translateAndRotate(ps);
            ((HeadedModel) model).translateToHead(ps);
            ps.translate(0.0F, transforms.skullYOffset(), 0.0F);
            ps.scale(1.1875F, 1.1875F, 1.1875F);
            if (head == null) head = new HeadCapture();
            if (key != previous) {
                head.skull = List.of(new SpecialItemModels.Resolved(key, new Matrix4f()));
            }
            head.stack = ItemStack.EMPTY;
            head.skullAnimation = state.wornHeadAnimationPos;
            head.local.set(ps.last().pose());
            return head;
        }
        if (HumanoidArmorLayer.shouldRender(stack, EquipmentSlot.HEAD)) {
            return null;
        }
        PoseStack ps = handPose;
        ps.setIdentity();
        ps.scale(transforms.horizontalScale(), 1.0F, transforms.horizontalScale());
        model.root().translateAndRotate(ps);
        ((HeadedModel) model).translateToHead(ps);
        CustomHeadLayer.translateToHead(ps, transforms);
        if (head == null) head = new HeadCapture();
        head.skull = null;
        head.stack = stack;
        head.local.set(ps.last().pose());
        return head;
    }

    private long evaluateConditions(LivingEntityRenderState state) {
        long mask = 0L;
        int overlayCount = config.overlays.size();
        for (int i = 0; i < overlayCount; i++) {
            Overlay overlay = config.overlays.get(i);
            if (overlay.visible() == null || overlay.visible().test(state)) {
                mask |= 1L << i;
            }
        }
        for (int i = 0; i < config.blockDecorations.size(); i++) {
            BlockDecoration decoration = config.blockDecorations.get(i);
            if (decoration.visible() == null || decoration.visible().test(state)) {
                mask |= 1L << (overlayCount + i);
            }
        }
        return mask;
    }

    // Reproduce submitArmWithItem's prologue. Each capture slot owns its hand matrices.
    private void captureHand(HandCapture hand, HumanoidArm arm, ArmedEntityRenderState state, EntityModel<?> posed) {
        hand.stack = arm == HumanoidArm.RIGHT ? state.rightHandItemStack : state.leftHandItemStack;
        if (hand.stack.isEmpty()) {
            hand.local = null;
            return;
        }
        handPose.setIdentity();
        HeldItemPoses.thirdPersonHand(state, arm, (ArmedModel) posed, hand.stack, handPose);
        if (hand.local == null) hand.local = new Matrix4f();
        hand.local.set(handPose.last().pose());
    }

    @Override
    protected void applyExtra(@Nullable Object captured, int _, float[] t, boolean[] draw, Matrix4f root,
                              int light, int overlay) {
        LivingExtra snapshot = (LivingExtra) captured;
        if (heldItemsActive) {
            if (snapshot.heldItemsShown) {
                applyHand(rightSlot, ItemDisplayContext.THIRD_PERSON_RIGHT_HAND, snapshot.right.local, snapshot.right.stack,
                        entity.getItemHeldByArm(HumanoidArm.RIGHT), root, light);
                applyHand(leftSlot, ItemDisplayContext.THIRD_PERSON_LEFT_HAND, snapshot.left.local, snapshot.left.stack,
                        entity.getItemHeldByArm(HumanoidArm.LEFT), root, light);
            } else {
                hideSlot(rightSlot);
                hideSlot(leftSlot);
            }
        }

        if (customHeldActive) {
            for (int i = 0; i < customSlots.length; i++) {
                HandCapture hand = snapshot.customHeld[i];
                applyHand(customSlots[i], config.customHeldItems.get(i).context(), hand.local, hand.stack, hand.stack,
                        root, light);
            }
        }

        if (headItemActive) {
            HeadCapture head = snapshot.head;
            if (head == null) {
                hideSlot(headSlot);
                hideWornHead();
            } else if (head.skull != null) {
                hideSlot(headSlot);
                if (wornHead == null) {
                    wornHead = new InstancedSpecialItem(instancerProvider());
                }
                // CustomHeadLayer submits worn skulls + head items with NO_OVERLAY.
                wornHead.apply(head.skull, head.skullAnimation, headSlot.world.set(root).mul(head.local), light,
                        OverlayTexture.NO_OVERLAY);
            } else {
                hideWornHead();
                applyHand(headSlot, ItemDisplayContext.HEAD, head.local, head.stack, head.stack, root, light);
            }
        }

        if (armorActive) {
            armor.apply(snapshot.helmet, snapshot.chest, snapshot.legs, snapshot.feet, t, root, light);
        }

        if (bodyEquipmentActive) {
            float[][] selfPose = snapshot.bodyEquipSelfPose;
            for (int i = 0; i < bodyEquip.length; i++) {
                bodyEquip[i].apply(snapshot.bodyEquipItems[i], snapshot.bodyEquipRidden[i], snapshot.bodyEquipFallback[i],
                        selfPose == null ? null : selfPose[i], t, draw, root, light);
            }
        }

        if (overlayLayer != null) {
            overlayLayer.apply(snapshot.conditionMask, snapshot.overlayColors, snapshot.overlayTextures,
                    snapshot.ageInTicks, t, root, light, overlay);
        }

        if (blockDecos != null) {
            blockDecos.apply(snapshot.conditionMask, config.overlays.size(), t, root, light, overlay);
        }

        if (blockDynamics != null) {
            blockDynamics.apply(snapshot.dynamicBlocks, t, root, light, overlay);
        }
    }

    @Override
    protected void onBodyCreated(int variant, InstanceTree[] nodesInOrder) {
        if (overlaysActive && overlayLayer == null) {
            overlayLayer = new InstancedOverlayLayer(instancerProvider(), boneIndex, config.overlays);
        }
        if (blockDecorationsActive && blockDecos == null) {
            blockDecos = new InstancedBlockDecorations(instancerProvider(), entity, boneIndex, config.blockDecorations);
        }
        if (dynamicBlocksActive && blockDynamics == null) {
            int[][] bones = new int[config.dynamicBlocks.size()][];
            Matrix4fc[] offsets = new Matrix4fc[config.dynamicBlocks.size()];
            BlockDisplayContext[] contexts = new BlockDisplayContext[config.dynamicBlocks.size()];
            for (int i = 0; i < bones.length; i++) {
                DynamicBlock db = config.dynamicBlocks.get(i);
                bones[i] = resolveBonePath(db.bone(), boneIndex);
                offsets[i] = db.offset();
                contexts[i] = db.context();
            }
            blockDynamics = new InstancedDynamicBlocks(instancerProvider(), bones, offsets, contexts);
        }

        int missing = 0;
        for (InstanceTree node : nodesInOrder) {
            if (node == null) {
                missing++;
            }
        }
        if (missing > 0 && MISMATCH_WARNED.add(entity.getType())) {
            LOGGER.warn(
                    "[living-visual] {}: {}/{} live bones have no matching baked instance node (layer {}) -- those parts won't render",
                    entity.getType().getDescriptionId(), missing, nodesInOrder.length, layer(variant));
        }
    }

    // live: the holder's own instance (use properties test identity); stack: the captured copy.
    private void applyHand(HandSlot slot, ItemDisplayContext ctx, @Nullable Matrix4f local, ItemStack stack,
                           ItemStack live, Matrix4f root, int light) {
        if (local == null || stack.isEmpty()) {
            hideSlot(slot);
            return;
        }
        Matrix4f world = slot.world.set(root).mul(local);
        if (slot.visual.draw(visualizationContext, stack, ctx, entity, entity.getId(), world,
                light, OverlayTexture.NO_OVERLAY, partialTick)) {
            if (slot.instance != null && slot.visible) {
                slot.instance.setVisible(false);
                slot.visible = false;
            }
            hideSpecial(slot);
            return;
        }
        if (!ItemStack.matches(slot.stack, stack) || slot.baked.ownerIdentity() != null
                && ItemModels.moved(slot.baked, slot.resolution(), live, ctx, entity, entity.getId())) {
            slot.baked = ItemModels.bake(live, ctx, entity, entity.getId());
            slot.instance = ItemModels.rebake(instancerProvider(), slot.instance, slot.baked);
            slot.stack = stack;
            slot.visible = slot.instance != null;
        }
        TransformedInstance inst = slot.instance;
        if (inst == null) {
            // Re-resolved per frame like vanilla (also picks up async player-skin loads).
            if (slot.specials == null) {
                slot.specials = new SpecialItemModels.Resolution();
            }
            var layers = slot.specials.resolve(live, ctx, entity, entity.getId());
            if (layers.isEmpty()) {
                hideSpecial(slot);
                return;
            }
            if (slot.special == null) {
                slot.special = new InstancedSpecialItem(instancerProvider());
            }
            slot.special.apply(layers, 0.0F, world, light, OverlayTexture.NO_OVERLAY);
            return;
        }
        hideSpecial(slot);
        if (!slot.visible) {
            inst.setVisible(true);
            slot.visible = true;
        }
        inst.setTransform(world);
        inst.light(light);
        inst.overlay(OverlayTexture.NO_OVERLAY);
        inst.setChanged();
    }

    private void hideWornHead() {
        if (wornHead != null) {
            wornHead.hide();
        }
    }

    @Override
    protected void hideExtra() {
        hideSlot(rightSlot);
        hideSlot(leftSlot);
        if (customSlots != null) {
            for (HandSlot slot : customSlots) {
                hideSlot(slot);
            }
        }
        hideSlot(headSlot);
        hideWornHead();
        if (armor != null) {
            armor.hide();
        }
        if (bodyEquip != null) {
            for (InstancedEquipmentLayer eq : bodyEquip) {
                eq.hide();
            }
        }
        if (overlayLayer != null) {
            overlayLayer.hide();
        }
        if (blockDecos != null) {
            blockDecos.hide();
        }
        if (blockDynamics != null) {
            blockDynamics.hide();
        }
    }

    private void createComponents() {
        fire = new FireComponent(visualizationContext, entity);
        shadow = new ShadowComponent(visualizationContext, entity).radius(renderer.shadowRadius);
        nameTag = new NameTagComponent(visualizationContext, entity);
    }

    private void deleteComponents() {
        if (fire != null) {
            fire.delete();
            fire = null;
        }
        if (shadow != null) {
            shadow.delete();
            shadow = null;
        }
        if (nameTag != null) {
            nameTag.delete();
            nameTag = null;
        }
    }

    @Override
    protected void _delete() {
        super._delete();
        deleteSlot(rightSlot);
        deleteSlot(leftSlot);
        if (customSlots != null) {
            for (HandSlot slot : customSlots) {
                deleteSlot(slot);
            }
        }
        deleteSlot(headSlot);
        if (wornHead != null) {
            wornHead.delete();
        }
        if (armor != null) {
            armor.delete();
        }
        if (bodyEquip != null) {
            for (InstancedEquipmentLayer eq : bodyEquip) {
                eq.delete();
            }
        }
        if (overlayLayer != null) {
            overlayLayer.delete();
        }
        if (blockDecos != null) {
            blockDecos.delete();
        }
        if (blockDynamics != null) {
            blockDynamics.delete();
        }
        deleteComponents();
    }

    enum OverlayKind {
        CUTOUT,
        COPLANAR,
        TRANSLUCENT,
        EMISSIVE,
        EMISSIVE_TRANSLUCENT
    }

    /**
     * Reproduces a mob's {@code scale()} hook on the root pose, post the {@code (-1,-1,1)} flip.
     */
    @FunctionalInterface
    public interface RootScale {
        void apply(LivingEntityRenderState state, PoseStack pose);
    }

    /**
     * Replaces the base {@code setupRotations} for mobs that override it; extend via {@link #baseRotations} first.
     */
    @FunctionalInterface
    public interface Rotations {
        void apply(PoseStack pose, LivingEntityRenderState state, float bodyRot, float entityScale);
    }

    /**
     * Reproduces {@code getWhiteOverlayProgress} (the creeper pre-explosion flash).
     */
    @FunctionalInterface
    public interface WhiteOverlay {
        float apply(LivingEntityRenderState state);
    }

    /**
     * Reproduces a per-state {@code getShadowRadius} override (pufferfish puff size).
     */
    @FunctionalInterface
    public interface ShadowRadius {
        float radius(LivingEntity entity);
    }

    /**
     * Reproduces a mob's {@code isShaking} override. Returns the FULL condition vanilla's method returns --
     * additive overrides include {@code state.isFullyFrozen}; the skeleton family replaces it outright.
     */
    @FunctionalInterface
    public interface Shaking {
        boolean shaking(LivingEntityRenderState state);
    }

    /**
     * Computes a custom held item's model-space transform from the freshly-posed model + render state. Walk the
     * bone chain with {@code model.root().getChild(name).translateAndRotate(poseStack)} and return the final matrix.
     */
    @FunctionalInterface
    public interface ItemPose {
        Matrix4f pose(EntityModel model, LivingEntityRenderState state);
    }

    // Dynamic overlay materials must be shared per (texture, kind) -- an unshared SimpleMaterial cache-misses per entity.
    private record DynamicKey(Identifier texture, OverlayKind kind) {
    }

    public record ModelVariant(ModelLayerLocation layer, Function<ModelPart, ? extends EntityModel<?>> factory) {
    }

    // scrollU/V: texture offset per ageInTicks (vanilla OffsetTextureTransform); nonzero => UV_TRANSFORMED tree.
    public record Overlay(ModelLayerLocation layer, @Nullable Material material, boolean emissive,
                          @Nullable Predicate<LivingEntityRenderState> visible,
                          @Nullable ToIntFunction<LivingEntityRenderState> color,
                          @Nullable Function<LivingEntityRenderState, Identifier> textureResolver,
                          @Nullable OverlayKind dynamicKind, float scrollU, float scrollV) {
        boolean scrolls() {
            return scrollU != 0.0F || scrollV != 0.0F;
        }
    }

    public record CustomHeldItem(Function<LivingEntity, ItemStack> stack, ItemPose pose,
                                 ItemDisplayContext context, @Nullable Predicate<LivingEntityRenderState> visible) {
    }

    private static final class HandCapture {
        @Nullable Matrix4f local;
        ItemStack stack;
    }

    // context: the vanilla renderer's BLOCK_DISPLAY_CONTEXT (Models.displayBlock).
    public record BlockDecoration(BlockDisplayContext context, Function<LivingEntity, BlockState> state,
                                  List<BlockPlacement> placements,
                                  @Nullable Predicate<LivingEntityRenderState> visible) {
    }

    public record BlockPlacement(@Nullable String bone, Matrix4fc offset) {
    }

    public record DynamicBlock(BlockDisplayContext context, Function<LivingEntity, BlockState> state,
                               @Nullable String bone, Matrix4fc offset) {
    }

    public record BodyEquipment(Function<LivingEntity, ItemStack> item, EquipmentClientInfo.LayerType layerType,
                                ModelLayerLocation modelLayer, @Nullable Predicate<LivingEntityRenderState> ridden,
                                @Nullable Function<ItemStack, Identifier> crackTexture,
                                @Nullable ResourceKey<EquipmentAsset> fallbackAsset,
                                @Nullable Predicate<LivingEntityRenderState> fallbackWhen,
                                RiddenPose @Nullable [] riddenPoses,
                                @Nullable Function<ModelPart, ? extends EntityModel<?>> selfAnimated,
                                @Nullable Matrix4fc rootOffset) {
    }

    public record RiddenPose(String bone, PartPose ridden, PartPose notRidden) {
    }

    private static final class HandSlot {
        final ItemStackSlot visual = new ItemStackSlot();
        final Matrix4f world = new Matrix4f();
        @Nullable
        TransformedInstance instance;
        ItemStack stack = ItemStack.EMPTY;
        ItemModels.Baked baked = ItemModels.EMPTY_BAKED;
        ItemModels.@Nullable Resolution resolution;
        boolean visible;
        SpecialItemModels.@Nullable Resolution specials;
        @Nullable
        InstancedSpecialItem special;

        ItemModels.Resolution resolution() {
            if (resolution == null) {
                resolution = new ItemModels.Resolution();
            }
            return resolution;
        }
    }

    private static final class LivingExtra {
        final @Nullable HandCapture right;
        final @Nullable HandCapture left;
        boolean heldItemsShown;
        @Nullable HeadCapture head;
        ItemStack helmet;
        ItemStack chest;
        ItemStack legs;
        ItemStack feet;
        long conditionMask;
        float ageInTicks;
        final BlockState @Nullable [] dynamicBlocks;
        final int @Nullable [] overlayColors;
        final Identifier @Nullable [] overlayTextures;
        final HandCapture @Nullable [] customHeld;
        final ItemStack @Nullable [] bodyEquipItems;
        final boolean @Nullable [] bodyEquipRidden;
        final boolean @Nullable [] bodyEquipFallback;
        final float @Nullable [] @Nullable [] bodyEquipSelfPose;

        LivingExtra(LivingEntityVisual<?> visual) {
            Config config = visual.config;
            right = visual.heldItemsActive ? new HandCapture() : null;
            left = visual.heldItemsActive ? new HandCapture() : null;
            dynamicBlocks = visual.dynamicBlocksActive ? new BlockState[config.dynamicBlocks.size()] : null;
            overlayColors = visual.overlaysActive ? new int[config.overlays.size()] : null;
            overlayTextures = visual.overlaysActive ? new Identifier[config.overlays.size()] : null;

            if (visual.customHeldActive) {
                customHeld = new HandCapture[config.customHeldItems.size()];
                for (int i = 0; i < customHeld.length; i++) customHeld[i] = new HandCapture();
            } else {
                customHeld = null;
            }

            int equipmentCount = config.bodyEquipment.size();
            bodyEquipItems = visual.bodyEquipmentActive ? new ItemStack[equipmentCount] : null;
            bodyEquipRidden = visual.bodyEquipmentActive ? new boolean[equipmentCount] : null;
            bodyEquipFallback = visual.bodyEquipmentActive ? new boolean[equipmentCount] : null;
            bodyEquipSelfPose = visual.equipSelfRigs != null ? new float[equipmentCount][] : null;
        }
    }

    private static final class HeadCapture {
        final Matrix4f local = new Matrix4f();
        ItemStack stack;
        @Nullable List<SpecialItemModels.Resolved> skull;
        float skullAnimation;
    }

    /**
     * Per-registration description of a living-entity visual; built via {@link #builder}.
     */
    public static final class Config {
        final ModelLayerLocation layer;
        @Nullable
        final Function<ModelPart, ? extends EntityModel<?>> modelFactory;
        @Nullable
        final List<ModelVariant> modelVariants;
        @Nullable
        final ToIntFunction<LivingEntityRenderState> variantSelector;
        @Nullable
        final ToIntFunction<LivingEntityRenderState> bodyColor;
        @Nullable
        final ShadowRadius shadowRadius;
        @Nullable
        final Function<LivingEntityRenderState, Identifier> bodyTexture;
        final boolean handlesBaby;
        @Nullable
        final Predicate<LivingEntity> vanillaFallback;
        final boolean translucentBody;
        final float flipDegrees;
        @Nullable
        final RootScale scale;
        @Nullable
        final Rotations rotations;
        @Nullable
        final Shaking shaking;
        @Nullable
        final WhiteOverlay whiteOverlay;
        final boolean heldItems;
        @Nullable
        final Predicate<LivingEntityRenderState> heldItemsVisible;
        final CustomHeadLayer.@Nullable Transforms headTransforms;
        @Nullable
        final ArmorModelSet<ModelLayerLocation> armorSet;
        final boolean armorBaby;
        final List<Overlay> overlays;
        final List<BlockDecoration> blockDecorations;
        final List<DynamicBlock> dynamicBlocks;
        final List<CustomHeldItem> customHeldItems;
        final List<BodyEquipment> bodyEquipment;

        private Config(Builder b) {
            this.layer = b.layer;
            this.modelFactory = b.modelFactory;
            this.modelVariants = b.modelVariants == null ? null : List.copyOf(b.modelVariants);
            this.variantSelector = b.variantSelector;
            this.bodyColor = b.bodyColor;
            this.shadowRadius = b.shadowRadius;
            this.bodyTexture = b.bodyTexture;
            this.handlesBaby = b.handlesBaby;
            this.vanillaFallback = b.vanillaFallback;
            this.translucentBody = b.translucentBody;
            this.flipDegrees = b.flipDegrees;
            this.scale = b.scale;
            this.rotations = b.rotations;
            this.shaking = b.shaking;
            this.whiteOverlay = b.whiteOverlay;
            this.heldItems = b.heldItems;
            this.heldItemsVisible = b.heldItemsVisible;
            this.headTransforms = b.headTransforms;
            this.armorSet = b.armorSet;
            this.armorBaby = b.armorBaby;
            this.overlays = List.copyOf(b.overlays);
            this.blockDecorations = List.copyOf(b.blockDecorations);
            this.dynamicBlocks = List.copyOf(b.dynamicBlocks);
            this.customHeldItems = List.copyOf(b.customHeldItems);
            this.bodyEquipment = List.copyOf(b.bodyEquipment);
        }

        public static Builder builder(ModelLayerLocation layer) {
            return new Builder(layer);
        }

        private static boolean drawable(ItemStack stack, ItemDisplayContext context, LivingEntity owner) {
            return stack.isEmpty() || ItemStackSlot.isVisualized(stack, context, owner)
                    || ItemModels.isSupported(stack, context, owner, owner.getId())
                    || SpecialItemModels.isSupported(stack, context, owner, owner.getId());
        }

        /**
         * True on frames vanilla must draw this entity whole: babies unless {@link Builder#handlesBaby}, invisible
         * entities, leashed entities (the rope is part of the leashed entity's render), the per-mob fallback, and a
         * dynamic block drawn by a special renderer.
         * {@code skipVanillaRender} must be its exact complement.
         */
        public boolean vanillaHandles(LivingEntity entity) {
            return (!handlesBaby && entity.isBaby()) || entity.isInvisible()
                    || (entity instanceof Leashable leashable && leashable.getLeashHolder() != null)
                    || (vanillaFallback != null && vanillaFallback.test(entity)) || specialDynamicBlock(entity)
                    || EntityFeatureCompat.vanillaOwns(entity.getType()) || unrenderableItem(entity);
        }

        // Vanilla is skipped whole: an item no slot path draws would vanish.
        private boolean unrenderableItem(LivingEntity entity) {
            if (heldItems && (!drawable(entity.getItemHeldByArm(HumanoidArm.RIGHT),
                    ItemDisplayContext.THIRD_PERSON_RIGHT_HAND, entity)
                    || !drawable(entity.getItemHeldByArm(HumanoidArm.LEFT), ItemDisplayContext.THIRD_PERSON_LEFT_HAND,
                    entity))) {
                return true;
            }
            for (int i = 0; i < customHeldItems.size(); i++) {
                CustomHeldItem held = customHeldItems.get(i);
                if (!drawable(held.stack().apply(entity), held.context(), entity)) {
                    return true;
                }
            }
            if (headTransforms == null) {
                return false;
            }
            ItemStack head = entity.getItemBySlot(EquipmentSlot.HEAD);
            if (head.getItem() instanceof BlockItem block && block.getBlock() instanceof AbstractSkullBlock skull) {
                return SpecialItemModels.skullTexture(skull.getType(), head.get(DataComponents.PROFILE)) == null;
            }
            return !HumanoidArmorLayer.shouldRender(head, EquipmentSlot.HEAD)
                    && !drawable(head, ItemDisplayContext.HEAD, entity);
        }

        private boolean specialDynamicBlock(LivingEntity entity) {
            for (int i = 0; i < dynamicBlocks.size(); i++) {
                DynamicBlock block = dynamicBlocks.get(i);
                BlockState state = block.state().apply(entity);
                if (state != null && Models.displayBlock(state, block.context()) == null) {
                    return true;
                }
            }
            return false;
        }

        public static final class Builder {
            private final ModelLayerLocation layer;
            private final List<Overlay> overlays = new ArrayList<>();
            private final List<BlockDecoration> blockDecorations = new ArrayList<>();
            private final List<DynamicBlock> dynamicBlocks = new ArrayList<>();
            private final List<CustomHeldItem> customHeldItems = new ArrayList<>();
            private final List<BodyEquipment> bodyEquipment = new ArrayList<>();
            @Nullable
            private Function<ModelPart, ? extends EntityModel<?>> modelFactory;
            @Nullable
            private List<ModelVariant> modelVariants;
            @Nullable
            private ToIntFunction<LivingEntityRenderState> variantSelector;
            @Nullable
            private ToIntFunction<LivingEntityRenderState> bodyColor;
            @Nullable
            private ShadowRadius shadowRadius;
            @Nullable
            private Function<LivingEntityRenderState, Identifier> bodyTexture;
            private boolean handlesBaby;
            @Nullable
            private Predicate<LivingEntity> vanillaFallback;
            private boolean translucentBody;
            private float flipDegrees = 90.0F;
            @Nullable
            private RootScale scale;
            @Nullable
            private Rotations rotations;
            @Nullable
            private Shaking shaking;
            @Nullable
            private WhiteOverlay whiteOverlay;
            private boolean heldItems;
            @Nullable
            private Predicate<LivingEntityRenderState> heldItemsVisible;
            private CustomHeadLayer.@Nullable Transforms headTransforms;
            @Nullable
            private ArmorModelSet<ModelLayerLocation> armorSet;
            private boolean armorBaby;

            private Builder(ModelLayerLocation layer) {
                this.layer = layer;
            }

            public Builder flipDegrees(float flipDegrees) {
                this.flipDegrees = flipDegrees;
                return this;
            }

            /**
             * Build the body model from the config's layer bake instead of {@code renderer.getModel()}. REQUIRED for
             * mobs whose renderer swaps {@code this.model} per submit.
             */
            public Builder modelFactory(Function<ModelPart, ? extends EntityModel<?>> factory) {
                this.modelFactory = factory;
                return this;
            }

            /**
             * Swap-model mob: the selector picks the active body variant per frame (pufferfish puff states); the
             * body InstanceTree rebuilds on change. Does not compose with decoration layers.
             */
            public Builder modelVariants(ToIntFunction<LivingEntityRenderState> selector, ModelVariant... variants) {
                this.variantSelector = selector;
                this.modelVariants = List.of(variants);
                return this;
            }

            public Builder bodyColor(ToIntFunction<LivingEntityRenderState> color) {
                this.bodyColor = color;
                return this;
            }

            public Builder shadowRadius(ShadowRadius radius) {
                this.shadowRadius = radius;
                return this;
            }

            /**
             * Override the body texture (default: the renderer's {@code getTextureLocation}); a null result falls
             * back to the renderer's.
             */
            public Builder bodyTexture(Function<LivingEntityRenderState, Identifier> bodyTexture) {
                this.bodyTexture = bodyTexture;
                return this;
            }

            public Builder handlesBaby() {
                this.handlesBaby = true;
                return this;
            }

            /**
             * Frames where the entity keeps vanilla rendering entirely (a beaming guardian's beam is custom
             * non-instanceable geometry); {@code living()} folds this into {@code skipVanillaRender}.
             */
            public Builder vanillaFallback(Predicate<LivingEntity> fallback) {
                this.vanillaFallback = fallback;
                return this;
            }

            public Builder translucentBody() {
                this.translucentBody = true;
                return this;
            }

            public Builder scale(RootScale scale) {
                this.scale = scale;
                return this;
            }

            public Builder rotations(Rotations rotations) {
                this.rotations = rotations;
                return this;
            }

            public Builder shaking(Shaking shaking) {
                this.shaking = shaking;
                return this;
            }

            public Builder whiteOverlay(WhiteOverlay whiteOverlay) {
                this.whiteOverlay = whiteOverlay;
                return this;
            }

            public Builder heldItems() {
                this.heldItems = true;
                return this;
            }

            public Builder heldItems(Predicate<LivingEntityRenderState> visibleWhen) {
                this.heldItems = true;
                this.heldItemsVisible = visibleWhen;
                return this;
            }

            public Builder headItem() {
                return headItem(CustomHeadLayer.Transforms.DEFAULT);
            }

            public Builder headItem(CustomHeadLayer.Transforms transforms) {
                this.headTransforms = transforms;
                return this;
            }

            public Builder dynamicBlock(BlockDisplayContext context, Function<LivingEntity, BlockState> state,
                                        @Nullable String bone, Matrix4fc offset) {
                dynamicBlocks.add(new DynamicBlock(context, state, bone, offset));
                return this;
            }

            public Builder armor(ArmorModelSet<ModelLayerLocation> armorSet) {
                this.armorSet = armorSet;
                return this;
            }

            public Builder babyArmor(ArmorModelSet<ModelLayerLocation> armorSet) {
                this.armorSet = armorSet;
                this.armorBaby = true;
                return this;
            }

            private Builder addOverlay(ModelLayerLocation layer, Material material, boolean emissive,
                                       @Nullable Predicate<LivingEntityRenderState> visibleWhen,
                                       @Nullable ToIntFunction<LivingEntityRenderState> color) {
                overlays.add(new Overlay(layer, material, emissive, visibleWhen, color, null, null, 0.0F, 0.0F));
                return this;
            }

            public Builder texturedCoplanarOverlay(ModelLayerLocation layer,
                                                   Function<LivingEntityRenderState, Identifier> texture,
                                                   @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                overlays.add(new Overlay(layer, null, false, visibleWhen, null, texture, OverlayKind.COPLANAR, 0.0F,
                        0.0F));
                return this;
            }

            public Builder texturedTranslucentOverlay(ModelLayerLocation layer,
                                                      Function<LivingEntityRenderState, Identifier> texture,
                                                      @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                overlays.add(new Overlay(layer, null, false, visibleWhen, null, texture, OverlayKind.TRANSLUCENT, 0.0F,
                        0.0F));
                return this;
            }

            public Builder texturedColoredCoplanarOverlay(ModelLayerLocation layer,
                                                          Function<LivingEntityRenderState, Identifier> texture,
                                                          ToIntFunction<LivingEntityRenderState> color,
                                                          @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                overlays.add(new Overlay(layer, null, false, visibleWhen, color, texture, OverlayKind.COPLANAR, 0.0F,
                        0.0F));
                return this;
            }

            private Builder addOverlay(ModelLayerLocation layer, Identifier texture, OverlayKind kind, boolean emissive,
                                       @Nullable Predicate<LivingEntityRenderState> visibleWhen,
                                       @Nullable ToIntFunction<LivingEntityRenderState> color) {
                return addOverlay(layer, overlayMaterial(texture, kind), emissive, visibleWhen, color);
            }

            public Builder overlay(ModelLayerLocation layer, Identifier texture) {
                return addOverlay(layer, texture, OverlayKind.CUTOUT, false, null, null);
            }

            public Builder overlay(ModelLayerLocation layer, Identifier texture,
                                   Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.CUTOUT, false, visibleWhen, null);
            }

            public Builder coplanarOverlay(ModelLayerLocation layer, Identifier texture,
                                           Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.COPLANAR, false, visibleWhen, null);
            }

            public Builder translucentOverlay(ModelLayerLocation layer, Identifier texture) {
                return addOverlay(layer, texture, OverlayKind.TRANSLUCENT, false, null, null);
            }

            public Builder translucentOverlay(ModelLayerLocation layer, Identifier texture,
                                              Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.TRANSLUCENT, false, visibleWhen, null);
            }

            public Builder emissiveOverlay(ModelLayerLocation layer, Identifier texture) {
                return addOverlay(layer, texture, OverlayKind.EMISSIVE, true, null, null);
            }

            public Builder emissiveOverlay(ModelLayerLocation layer, Identifier texture,
                                           Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.EMISSIVE, true, visibleWhen, null);
            }

            public Builder texturedEmissiveOverlay(ModelLayerLocation layer,
                                                   Function<LivingEntityRenderState, Identifier> texture,
                                                   @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                overlays.add(new Overlay(layer, null, true, visibleWhen, null, texture, OverlayKind.EMISSIVE, 0.0F,
                        0.0F));
                return this;
            }

            public Builder coloredOverlay(ModelLayerLocation layer, Identifier texture,
                                          ToIntFunction<LivingEntityRenderState> color,
                                          @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.CUTOUT, false, visibleWhen, color);
            }

            public Builder coloredCoplanarOverlay(ModelLayerLocation layer, Identifier texture,
                                                  ToIntFunction<LivingEntityRenderState> color,
                                                  @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.COPLANAR, false, visibleWhen, color);
            }

            public Builder emissiveTranslucentOverlay(ModelLayerLocation layer, Identifier texture,
                                                      ToIntFunction<LivingEntityRenderState> color,
                                                      @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                return addOverlay(layer, texture, OverlayKind.EMISSIVE_TRANSLUCENT, true, visibleWhen, color);
            }

            public Builder scrollOverlay(ModelLayerLocation layer, Material material, float scrollU, float scrollV,
                                         @Nullable ToIntFunction<LivingEntityRenderState> color,
                                         @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                overlays.add(new Overlay(layer, material, false, visibleWhen, color, null, null, scrollU, scrollV));
                return this;
            }

            public Builder customHeldItem(Function<LivingEntity, ItemStack> stack, ItemPose pose,
                                          ItemDisplayContext context,
                                          @Nullable Predicate<LivingEntityRenderState> visibleWhen) {
                customHeldItems.add(new CustomHeldItem(stack, pose, context, visibleWhen));
                return this;
            }

            public Builder bodyEquipment(Function<LivingEntity, ItemStack> item,
                                         EquipmentClientInfo.LayerType layerType,
                                         ModelLayerLocation modelLayer) {
                bodyEquipment.add(
                        new BodyEquipment(item, layerType, modelLayer, null, null, null, null, null, null, null));
                return this;
            }

            public Builder bodyEquipment(Function<LivingEntity, ItemStack> item,
                                         EquipmentClientInfo.LayerType layerType,
                                         ModelLayerLocation modelLayer,
                                         @Nullable Predicate<LivingEntityRenderState> ridden,
                                         @Nullable Function<ItemStack, Identifier> crackTexture) {
                bodyEquipment.add(
                        new BodyEquipment(item, layerType, modelLayer, ridden, crackTexture, null, null, null, null,
                                null));
                return this;
            }

            public Builder bodyEquipmentPosed(Function<LivingEntity, ItemStack> item,
                                              EquipmentClientInfo.LayerType layerType,
                                              ModelLayerLocation modelLayer, Predicate<LivingEntityRenderState> ridden,
                                              RiddenPose... riddenPoses) {
                bodyEquipment.add(
                        new BodyEquipment(item, layerType, modelLayer, ridden, null, null, null, riddenPoses, null,
                                null));
                return this;
            }

            public Builder bodyEquipment(Function<LivingEntity, ItemStack> item,
                                         EquipmentClientInfo.LayerType layerType,
                                         ModelLayerLocation modelLayer, ResourceKey<EquipmentAsset> fallbackAsset,
                                         @Nullable Predicate<LivingEntityRenderState> fallbackWhen) {
                bodyEquipment.add(
                        new BodyEquipment(item, layerType, modelLayer, null, null, fallbackAsset, fallbackWhen, null,
                                null, null));
                return this;
            }

            public Builder bodyEquipmentSelfAnimated(Function<LivingEntity, ItemStack> item,
                                                     EquipmentClientInfo.LayerType layerType,
                                                     ModelLayerLocation modelLayer,
                                                     Function<ModelPart, ? extends EntityModel<?>> model,
                                                     @Nullable Matrix4fc rootOffset) {
                bodyEquipment.add(new BodyEquipment(item, layerType, modelLayer, null, null, null, null, null, model,
                        rootOffset));
                return this;
            }

            public Builder elytra() {
                return elytra(ModelLayers.ELYTRA);
            }

            public Builder elytra(ModelLayerLocation elytraLayer) {
                return bodyEquipmentSelfAnimated(e -> e.getItemBySlot(EquipmentSlot.CHEST),
                        EquipmentClientInfo.LayerType.WINGS,
                        elytraLayer, ElytraModel::new, WINGS_OFFSET);
            }

            public Builder blockDecoration(BlockDisplayContext context, Function<LivingEntity, BlockState> state,
                                           BlockPlacement... placements) {
                blockDecorations.add(new BlockDecoration(context, state, List.of(placements), null));
                return this;
            }

            public Builder blockDecoration(Predicate<LivingEntityRenderState> visibleWhen, BlockDisplayContext context,
                                           Function<LivingEntity, BlockState> state, BlockPlacement... placements) {
                blockDecorations.add(new BlockDecoration(context, state, List.of(placements), visibleWhen));
                return this;
            }

            public Config build() {
                return new Config(this);
            }
        }
    }
}
