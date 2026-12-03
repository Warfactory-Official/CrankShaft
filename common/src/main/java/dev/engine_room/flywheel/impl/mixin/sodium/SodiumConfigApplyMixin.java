package dev.engine_room.flywheel.impl.mixin.sodium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainFog;
import dev.engine_room.flywheel.impl.FlwConfig;
import dev.engine_room.flywheel.impl.extension.ShaderChunkRendererExtension;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.config.structure.Config;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Terrain programs key on Sodium's pixel filter and fog shape, which its option bindings publish without a renderer
 * reload: a change runs the configuration warm-up before the next frame.
 */
@Mixin(Config.class)
abstract class SodiumConfigApplyMixin {
    // Sodium flushes storage before processing renderer flags. Validation writes outside Apply stay immediate.
    @WrapMethod(method = "applyAllOptions")
    private void flywheel$applyAll(Operation<Void> original) {
        flywheel$warmChanged(() -> {
            var config = FlwConfig.INSTANCE;
            config.beginBatch();
            try {
                original.call();
            } finally {
                // Input task failures can be caught by Minecraft's event loop while the screen stays alive.
                config.endBatch(false);
            }
        });
    }

    @WrapMethod(method = "applyOption")
    private void flywheel$apply(Identifier id, Operation<Void> original) {
        flywheel$warmChanged(() -> original.call(id));
    }

    @Unique
    private static void flywheel$warmChanged(Runnable apply) {
        boolean linear = TerrainAtlasFilter.linear();
        boolean spherical = TerrainFog.spherical();
        apply.run();
        if (linear == TerrainAtlasFilter.linear() && spherical == TerrainFog.spherical()) return;
        // Sodium replaces its programs for a new fog shape at its next pass; the warm-ups declare them from there.
        if (spherical != TerrainFog.spherical()) {
            var world = SodiumWorldRenderer.instanceNullable();
            var sections = world == null ? null
                    : ((SodiumWorldRendererAccessor) world).flywheel$getRenderSectionManager();
            if (sections != null) {
                ((ShaderChunkRendererExtension) sections.getChunkRenderer()).flywheel$prime();
                // Sodium terrain takes overlays with the backend off too, where configure warms nothing.
                if (!BackendManager.isBackendOn()) ShaderWarmup.overlayBasesChanged();
            }
        }
        ShaderWarmup.configure(() -> {
        });
    }
}
