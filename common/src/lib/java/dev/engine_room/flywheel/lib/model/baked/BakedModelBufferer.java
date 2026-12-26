package dev.engine_room.flywheel.lib.model.baked;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.engine_room.flywheel.lib.util.ItemFoil;
#if FABRIC
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView;
import net.fabricmc.fabric.api.client.renderer.v1.render.AltModelBlockRenderer;
#endif
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.BlockModelLighter;
#if NEOFORGE
import net.minecraft.client.renderer.block.BlockQuadOutput;
#endif
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.item.*;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
#if FABRIC
import java.util.function.Consumer;
#endif

public final class BakedModelBufferer {
    private BakedModelBufferer() {
    }

    // cull=false: capture every face (occlusion applied via cullMask).
    private static #if FABRIC AltModelBlockRenderer #else ModelBlockRenderer #endif blockRenderer(
            boolean ambientOcclusion, BlockColors blockColors) {
        #if FABRIC
        return Renderer.get().altModelBlockRenderer(ambientOcclusion, false, blockColors);
        #else
        return new ModelBlockRenderer(ambientOcclusion, false, blockColors);
        #endif
    }

    private static EnumMap<ChunkSectionLayer, BakedMesh> build(EnumMap<ChunkSectionLayer, MeshEmitter> emitters,
                                                               @Nullable BlockState state) {
        EnumMap<ChunkSectionLayer, BakedMesh> result = new EnumMap<>(ChunkSectionLayer.class);
        for (var entry : emitters.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                result.put(entry.getKey(), entry.getValue().build(state));
            }
        }
        return result;
    }

    private static void emitParts(ItemMeshEmitter emitter, List<BlockStateModelPart> parts, PoseStack.Pose pose,
                                  int[] tints) {
        for (BlockStateModelPart part : parts) {
            for (Direction direction : Direction.VALUES) {
                emitQuads(emitter, part.getQuads(direction), pose, tints);
            }
            emitQuads(emitter, part.getQuads(null), pose, tints);
        }
    }

    // BlockModelFeatureRenderer.putQuad with the submit's -1 base tint.
    private static void emitQuads(ItemMeshEmitter emitter, List<BakedQuad> quads, PoseStack.Pose pose, int[] tints) {
        for (BakedQuad quad : quads) {
            int tintIndex = quad.materialInfo().tintIndex();
            int tint = tintIndex != -1 && tintIndex < tints.length ? tints[tintIndex] : -1;
            emitter.accept(pose, quad, tint);
        }
    }

    @Nullable
    private static ItemMeshes bufferItem(ItemStack stack, ItemDisplayContext displayContext, @Nullable ItemOwner owner,
                                         int seed, boolean visualFrame) {
        Minecraft minecraft = Minecraft.getInstance();
        // Fresh scratch state per bake (cached upstream by model identity); Tracking* captures the model-identity elements for the cache key.
        TrackingItemStackRenderState renderState = new TrackingItemStackRenderState();
        minecraft.getItemModelResolver()
                 .updateForTopItem(renderState, stack, displayContext, minecraft.level, owner, seed);
        if (renderState.activeLayerCount == 0) {
            return null;
        }

        EnumMap<ItemMeshKey, ItemMeshEmitter> emitters = new EnumMap<>(ItemMeshKey.class);
        boolean foil = ItemFoil.of(stack);
        // The combined display transform (ItemTransform + localTransform, incl. the -0.5 recenter) per layer.
        PoseStack.Pose pose = new PoseStack.Pose();
        @Nullable Matrix4f first = null;

        for (int i = 0; i < renderState.activeLayerCount; i++) {
            ItemStackRenderState.LayerRenderState layer = renderState.layers[i];
            if (layer.specialRenderer != null) {
                return null; // special / block-entity-renderer item (skull, banner, shield, ...) -> vanilla renders it
            }
            #if MC >= 26.3
            List<BakedQuad> quads = layer.quads.all();
            #else
            List<BakedQuad> quads = layer.prepareQuadList();
            #endif
            #if FABRIC
            MeshView mesh = layer.fabric_getMutableMesh();
            if (quads.isEmpty() && (mesh == null || mesh.size() == 0)) {
                continue;
            }
            #else
            if (quads.isEmpty()) {
                continue;
            }
            #endif
            // ItemMeshes has one foil flag; differently foiled layers stay native.
            if (layer.foilType != (foil ? ItemStackRenderState.FoilType.STANDARD
                    : ItemStackRenderState.FoilType.NONE)) {
                return null;
            }
            int[] tints = layer.tintLayers().toIntArray();

            pose.setIdentity();
            layer.applyTransform(pose);
            if (visualFrame) {
                if (first == null) {
                    first = new Matrix4f(pose.pose());
                } else if (!first.equals(pose.pose())) {
                    throw new IllegalStateException("layers of " + stack + " differ in display transform");
                }
                pose.setIdentity();
            }

            for (BakedQuad quad : quads) {
                int tintIndex = quad.materialInfo().tintIndex();
                int tint = tintIndex >= 0 && tintIndex < tints.length ? tints[tintIndex] : -1;
                #if MC >= 26.3
                ItemMeshKey key = ItemMeshKey.of(foil ? quad.materialInfo().itemGlintRenderType()
                        : quad.materialInfo().itemRenderType(), foil);
                #else
                ItemMeshKey key = ItemMeshKey.of(quad.materialInfo().itemRenderType(), foil);
                #endif
                if (key == null) return null;
                emitters.computeIfAbsent(key, _ -> new ItemMeshEmitter())
                        .accept(pose, quad, tint);
            }
            #if FABRIC
            if (mesh != null && mesh.size() > 0) {
                var consumer = new Consumer<QuadView>() {
                    boolean supported = true;

                    @Override
                    public void accept(QuadView quad) {
                        if (quad.foilType() != null && quad.foilType() != layer.foilType) {
                            supported = false;
                            return;
                        }
                        int tintIndex = quad.tintIndex();
                        int tint = tintIndex >= 0 && tintIndex < tints.length ? tints[tintIndex] : -1;
                        #if MC >= 26.3
                        ItemMeshKey key =
                                ItemMeshKey.of(foil ? quad.itemGlintRenderType() : quad.itemRenderType(), foil);
                        #else
                        ItemMeshKey key = ItemMeshKey.of(quad.itemRenderType(), foil);
                        #endif
                        if (key == null) {
                            supported = false;
                            return;
                        }
                        emitters.computeIfAbsent(key, _ -> new ItemMeshEmitter())
                                .accept(pose, quad, tint);
                    }
                };
                mesh.forEach(consumer);
                if (!consumer.supported) {
                    return null;
                }
            }
            #endif
        }

        EnumMap<ItemMeshKey, BakedMesh> meshes = new EnumMap<>(ItemMeshKey.class);
        for (var entry : emitters.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                meshes.put(entry.getKey(),
                        entry.getValue().build(stack.getItem(), stack.get(DataComponents.ITEM_MODEL)));
            }
        }
        if (meshes.isEmpty()) {
            return null;
        }
        var boundingBox = renderState.getModelBoundingBox();
        return new ItemMeshes(meshes, foil, (float) boundingBox.minY, (float) boundingBox.getZsize(),
                isStackDetermined(renderState), isOwnerDependent(renderState), renderState.getModelIdentity());
    }

    // The tracked identity IS the resolved path; it stays time-stable iff every on-path decision node selects by a stack-determined property.
    private static boolean isStackDetermined(TrackingItemStackRenderState renderState) {
        for (Object element : (List<?>) renderState.getModelIdentity()) {
            Object property = property(element);
            if (property != null && !ItemModelProperties.STACK_DETERMINED.contains(property.getClass())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isOwnerDependent(TrackingItemStackRenderState renderState) {
        for (Object element : (List<?>) renderState.getModelIdentity()) {
            Object property = property(element);
            if (property != null && ItemModelProperties.OWNER_STATE.contains(property.getClass())) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static Object property(Object element) {
        return switch (element) {
            case ConditionalItemModel model -> model.property;
            case SelectItemModel<?> model -> model.property;
            case RangeSelectItemModel model -> model.property;
            default -> null;
        };
    }

    /**
     * Bakes the same model context and layer choice used by Minecraft's moving-block feature renderer.
     */
    public static EnumMap<ChunkSectionLayer, BakedMesh> bufferMovingBlock(MovingBlockRenderState renderState) {
        Minecraft minecraft = Minecraft.getInstance();
        BlockState state = renderState.blockState;
        BlockStateModel model = minecraft.getModelManager().getBlockStateModelSet().get(state);
        boolean forceOpaque = ModelBlockRenderer.forceOpaque(minecraft.options.cutoutLeaves().get(), state);
        EnumMap<ChunkSectionLayer, MeshEmitter> emitters = new EnumMap<>(ChunkSectionLayer.class);
        #if FABRIC
        QuadEmitter output = Renderer.get().quadEmitter(quad ->
                emitters.computeIfAbsent(forceOpaque ? ChunkSectionLayer.SOLID : quad.chunkLayer(),
                        _ -> new MeshEmitter()).accept(quad));
        #else
        BlockQuadOutput output = (x, y, z, quad, instance) ->
                emitters.computeIfAbsent(forceOpaque ? ChunkSectionLayer.SOLID : quad.materialInfo().layer(),
                        _ -> new MeshEmitter()).accept(x, y, z, quad, instance);
        #endif
        var renderer = blockRenderer(minecraft.options.ambientOcclusion().get(), minecraft.getBlockColors());
        BlockModelLighter.enableCaching();
        try {
            renderer.tesselateBlock(output, 0.0f, 0.0f, 0.0f, renderState, renderState.blockPos, state, model,
                    state.getSeed(renderState.randomSeedPos));
        } finally {
            BlockModelLighter.clearCache();
        }
        return build(emitters, state);
    }

    /**
     * Bakes a block state's model into immutable meshes, one per non-empty {@link ChunkSectionLayer}.
     */
    public static EnumMap<ChunkSectionLayer, BakedMesh> bufferBlock(BlockState state, int cullMask, long seed) {
        Minecraft minecraft = Minecraft.getInstance();
        BlockStateModel model = minecraft.getModelManager()
                                         .getBlockStateModelSet()
                                         .get(state);
        BlockColors blockColors = minecraft.getBlockColors();
        SinglePosVirtualBlockGetter level = new SinglePosVirtualBlockGetter(state);

        EnumMap<ChunkSectionLayer, MeshEmitter> emitters = new EnumMap<>(ChunkSectionLayer.class);
        #if FABRIC
        QuadEmitter output = Renderer.get().quadEmitter(quad -> {
            if ((cullMask & 1 << quad.lightFace().ordinal()) != 0) {
                return;
            }
            emitters.computeIfAbsent(quad.chunkLayer(), _ -> new MeshEmitter())
                    .accept(quad);
        });
        #else
        BlockQuadOutput output = (x, y, z, quad, instance) -> {
            Direction direction = quad.direction();
            if (direction != null && (cullMask & (1 << direction.ordinal())) != 0) {
                return;
            }
            emitters.computeIfAbsent(quad.materialInfo().layer(), _ -> new MeshEmitter())
                    .accept(x, y, z, quad, instance);
        };
        #endif

        // ao=false: flat lighting (the virtual level has no light neighborhood).
        var renderer = blockRenderer(false, blockColors);

        BlockModelLighter.enableCaching();
        try {
            // Cancel the state's coordinate offset (flowers, dripstone): tesselateBlock bakes getOffset(pos)
            // into the mesh, but consumers draw in LOCAL 0..1 space where vanilla's paths apply no offset.
            var stateOffset = state.getOffset(BlockPos.ZERO);
            renderer.tesselateBlock(output, (float) -stateOffset.x, (float) -stateOffset.y, (float) -stateOffset.z,
                    level, BlockPos.ZERO, state, model, seed);
        } finally {
            BlockModelLighter.clearCache();
        }

        return build(emitters, state);
    }

    /**
     * Bakes a standalone {@link BlockStateModel} into immutable meshes, one per non-empty layer.
     */
    public static EnumMap<ChunkSectionLayer, BakedMesh> bufferModel(BlockStateModel model, @Nullable PoseStack poseStack) {
        Minecraft minecraft = Minecraft.getInstance();
        BlockColors blockColors = minecraft.getBlockColors();
        // The standalone model's geometry is state-independent; AIR gives it a neighbour-free (uncullable) context.
        BlockState state = Blocks.AIR.defaultBlockState();
        SinglePosVirtualBlockGetter level = new SinglePosVirtualBlockGetter(state);

        Matrix4fc pose = poseStack != null ? poseStack.last().pose() : null;
        Matrix3fc normalMatrix = poseStack != null ? poseStack.last().normal() : null;

        EnumMap<ChunkSectionLayer, MeshEmitter> emitters = new EnumMap<>(ChunkSectionLayer.class);
        #if FABRIC
        QuadEmitter output = Renderer.get().quadEmitter(quad ->
                emitters.computeIfAbsent(quad.chunkLayer(), _ -> new MeshEmitter(pose, normalMatrix))
                        .accept(quad));
        #else
        BlockQuadOutput output = (x, y, z, quad, instance) ->
                emitters.computeIfAbsent(quad.materialInfo().layer(), _ -> new MeshEmitter(pose, normalMatrix))
                        .accept(x, y, z, quad, instance);
        #endif
        var renderer = blockRenderer(false, blockColors);

        BlockModelLighter.enableCaching();
        try {
            renderer.tesselateBlock(output, 0.0f, 0.0f, 0.0f, level, BlockPos.ZERO, state, model,
                    state.getSeed(BlockPos.ZERO));
        } finally {
            BlockModelLighter.clearCache();
        }

        return build(emitters, null);
    }

    /**
     * Bakes vanilla's entity-context block draw ({@link DisplayBlockCapture}) as its renderer writes it: tint only, no
     * face shade or AO, one mesh per block-model submit. {@code null} when a special renderer draws the block.
     */
    @Nullable
    public static List<DisplayMesh> bufferDisplayBlock(BlockState state, BlockDisplayContext context, boolean zOffset) {
        var capture = new #if FABRIC FabricDisplayBlockCapture #else DisplayBlockCapture #endif();
        if (!capture.run(state, context, zOffset)) {
            return null;
        }
        List<DisplayMesh> meshes = new ArrayList<>();
        for (DisplayBlockCapture.Captured submit : capture.captured()) {
            ItemMeshEmitter emitter = new ItemMeshEmitter();
            emitParts(emitter, submit.parts(), submit.pose(), submit.tints());
            meshes.add(new DisplayMesh(submit.renderType(), emitter.build(state)));
        }
        #if FABRIC
        for (FabricDisplayBlockCapture.MeshSubmit submit : capture.meshes) {
            ItemMeshEmitter emitter = new ItemMeshEmitter();
            emitParts(emitter, submit.parts(), submit.pose(), submit.tints());
            if (submit.mesh() != null) {
                // Indigo ExtendedBlockModelFeatureRenderer.bufferQuad: color x tint layer, emissive => full bright.
                submit.mesh().forEach(quad -> {
                    int tintIndex = quad.tintIndex();
                    int tint = tintIndex != -1 && tintIndex < submit.tints().length ? submit.tints()[tintIndex] : -1;
                    emitter.accept(submit.pose(), quad, tint);
                });
            }
            meshes.add(new DisplayMesh(submit.renderType(), emitter.build(state)));
        }
        #endif
        return meshes;
    }

    /**
     * Bakes an item stack's resolved geometry into immutable meshes in the item's display space.
     */
    @Nullable
    public static ItemMeshes bufferItem(ItemStack stack, ItemDisplayContext displayContext, @Nullable ItemOwner owner,
                                        int seed) {
        return bufferItem(stack, displayContext, owner, seed, false);
    }

    /**
     * {@link #bufferItem} in the frame {@code ItemStackVisual.beginFrame}'s pose places: layer 0's display transform
     * left to that pose. Every layer must share it.
     */
    @Nullable
    public static ItemMeshes bufferItemInVisualFrame(ItemStack stack, ItemDisplayContext displayContext,
                                                     @Nullable ItemOwner owner, int seed) {
        return bufferItem(stack, displayContext, owner, seed, true);
    }

    public enum ItemMeshKey {
        CUTOUT_ITEMS_ATLAS(ChunkSectionLayer.CUTOUT, false),
        CUTOUT_BLOCKS_ATLAS(ChunkSectionLayer.CUTOUT, true),
        TRANSLUCENT_ITEMS_ATLAS(ChunkSectionLayer.TRANSLUCENT, false),
        TRANSLUCENT_BLOCKS_ATLAS(ChunkSectionLayer.TRANSLUCENT, true);

        private final ChunkSectionLayer layer;
        private final boolean blocksAtlas;

        ItemMeshKey(ChunkSectionLayer layer, boolean blocksAtlas) {
            this.layer = layer;
            this.blocksAtlas = blocksAtlas;
        }

        public static ItemMeshKey of(boolean translucent, boolean blocksAtlas) {
            if (translucent) {
                return blocksAtlas ? TRANSLUCENT_BLOCKS_ATLAS : TRANSLUCENT_ITEMS_ATLAS;
            }
            return blocksAtlas ? CUTOUT_BLOCKS_ATLAS : CUTOUT_ITEMS_ATLAS;
        }

        @Nullable
        public static ItemMeshKey of(RenderType renderType, boolean foil) {
            #if MC >= 26.3
            if (foil) {
                if (renderType == Sheets.cutoutItemGlintSheet()) return CUTOUT_ITEMS_ATLAS;
                if (renderType == Sheets.cutoutBlockItemGlintSheet()) return CUTOUT_BLOCKS_ATLAS;
                if (renderType == Sheets.translucentItemGlintSheet()) return TRANSLUCENT_ITEMS_ATLAS;
                if (renderType == Sheets.translucentBlockItemGlintSheet()) return TRANSLUCENT_BLOCKS_ATLAS;
                return null;
            }
            #endif
            if (renderType == Sheets.cutoutItemSheet()) return CUTOUT_ITEMS_ATLAS;
            if (renderType == Sheets.cutoutBlockItemSheet()) return CUTOUT_BLOCKS_ATLAS;
            if (renderType == Sheets.translucentItemSheet()) return TRANSLUCENT_ITEMS_ATLAS;
            if (renderType == Sheets.translucentBlockItemSheet()) return TRANSLUCENT_BLOCKS_ATLAS;
            return null;
        }

        public ChunkSectionLayer layer() {
            return layer;
        }

        public boolean blocksAtlas() {
            return blocksAtlas;
        }
    }

    public record DisplayMesh(RenderType renderType, BakedMesh mesh) {
    }

    /**
     * Result of {@link #bufferItem}: per-bucket meshes, glint flag, and the resolved model identity (the correct cache key).
     * {@code ownerDependent}: path reads holder state (use, pull, cooldown, main arm) => moves without a stack change.
     */
    public record ItemMeshes(Map<ItemMeshKey, BakedMesh> meshes, boolean foil, float modelMinY, float modelZSize,
                      boolean stackDetermined, boolean ownerDependent, Object identity) {
    }
}
