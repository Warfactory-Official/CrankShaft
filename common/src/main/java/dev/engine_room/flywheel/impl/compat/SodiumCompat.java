package dev.engine_room.flywheel.impl.compat;

#if MC >= 26.3
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.engine_room.flywheel.impl.extension.SodiumChunkSectionExtension;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
#endif
import dev.engine_room.flywheel.api.visualization.BlockEntityVisualizer;
import dev.engine_room.flywheel.impl.FlwImpl;
import dev.engine_room.flywheel.lib.util.AnimatedSprites;
import dev.engine_room.flywheel.lib.visualization.VisualizationHelper;
import net.caffeinemc.mods.sodium.api.blockentity.BlockEntityRenderHandler;
import net.caffeinemc.mods.sodium.api.blockentity.BlockEntityRenderPredicate;
import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.jspecify.annotations.Nullable;

// References to sodium.api are confined to Internals so a missing Sodium doesn't classload.
public final class SodiumCompat {
    public static final boolean ACTIVE = CompatMod.SODIUM.isLoaded;

    static {
        if (ACTIVE) {
            FlwImpl.LOGGER.debug("Detected Sodium");
        }
    }

    private SodiumCompat() {
    }

    public static void markAnimatedSprites() {
        if (ACTIVE) {
            Internals.markAnimatedSprites();
        }
    }

    #if MC >= 26.3
    /** Render thread; producers require a closed host pass, while mode OFF only withdraws the CPU registry. */
    public static void renderOpaqueTerrain(VisualizationManagerImpl manager, ChunkSectionsToRender chunks) {
        ((SodiumChunkSectionExtension) chunks).flywheel$prepareOpaque(manager);
    }

    /** Iris's shadow carrier owns a distinct supplied pass and its shadow-scoped Sodium uniforms. */
    public static void renderShadowTerrain(VisualizationManagerImpl manager, ChunkSectionsToRender chunks) {
        ((SodiumChunkSectionExtension) chunks).flywheel$prepareShadow(manager);
    }

    /** Render thread, with the host pass closed; the manager rotates the terrain ring after this replay. */
    public static void renderTranslucentTerrain(VisualizationManagerImpl manager, ChunkSectionsToRender chunks,
                                               GpuSampler sampler) {
        ((SodiumChunkSectionExtension) chunks).flywheel$renderTranslucent(manager, sampler);
    }
    #endif

    #if MC >= 26.4
    /**
     * Render thread, before vanilla's Improved Transparency pass: the engine draws this frame's Sodium translucent
     * terrain through its producer replay, so Sodium's own stage draws are skipped.
     */
    public static void claimTranslucentTerrain(ChunkSectionsToRender chunks) {
        ((SodiumChunkSectionExtension) chunks).flywheel$claimTranslucent();
    }
    #endif

    @Nullable
    public static <T extends BlockEntity> Object onSetBlockEntityVisualizer(BlockEntityType<T> type,
                                                                            @Nullable BlockEntityVisualizer<? super T> oldVisualizer,
                                                                            @Nullable BlockEntityVisualizer<? super T> newVisualizer,
                                                                            @Nullable Object predicate) {
        if (!ACTIVE) {
            return null;
        }

        if (oldVisualizer == null && newVisualizer != null) {
            if (predicate != null) {
                throw new IllegalArgumentException("Sodium predicate must be null when old visualizer is null");
            }

            return Internals.addPredicate(type);
        } else if (oldVisualizer != null && newVisualizer == null) {
            if (predicate == null) {
                throw new IllegalArgumentException("Sodium predicate must not be null when old visualizer is not null");
            }

            Internals.removePredicate(type, predicate);
            return null;
        }

        return predicate;
    }

    private static final class Internals {
        static <T extends BlockEntity> Object addPredicate(BlockEntityType<T> type) {
            BlockEntityRenderPredicate<T> predicate = (_, _, be) -> !VisualizationHelper.tryAddBlockEntity(be);
            BlockEntityRenderHandler.instance().addRenderPredicate(type, predicate);
            return predicate;
        }

        static <T extends BlockEntity> void removePredicate(BlockEntityType<T> type, Object predicate) {
            BlockEntityRenderHandler.instance().removeRenderPredicate(type, (BlockEntityRenderPredicate<T>) predicate);
        }

        static void markAnimatedSprites() {
            AnimatedSprites.forEach(SpriteUtil.INSTANCE::markSpriteActive);
        }
    }
}
