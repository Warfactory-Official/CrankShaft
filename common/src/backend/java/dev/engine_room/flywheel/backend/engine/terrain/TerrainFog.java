package dev.engine_room.flywheel.backend.engine.terrain;

import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gui.SodiumOptions;

/**
 * Render-distance fog shape of the terrain drawn in Sodium's place, which follows Sodium's spherical render fog
 * option (Sodium 0.9.4-beta.1 on 26.2, 0.9.3-beta.5 on 26.3, and later) as Sodium's own terrain program does; inert
 * under a shader pack, whose programs replace Sodium's and the engine's. Terrain program caches key on {@link #spherical()}; Sodium publishes a
 * change without a renderer reload, so its options apply runs the configuration warm-up for it.
 */
public final class TerrainFog {
    private static final String SPHERICAL_DEFINE = "_FLW_TERRAIN_SPHERICAL_FOG";
    // Compat with Sodium 0.9.2 (26.2) and 0.9.3-beta.1 to beta.4 (26.3), which lack the option.
    private static final boolean OPTION = optionPresent();

    private TerrainFog() {
    }

    private static boolean optionPresent() {
        try {
            SodiumOptions.PerformanceSettings.class.getField("useSphericalRenderFog");
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    public static boolean spherical() {
        return OPTION && SodiumClientMod.options().performance.useSphericalRenderFog
                && !ShadersModHelper.isShaderPackInUse();
    }

    /**
     * Pipeline location suffix of the fog shape.
     */
    public static String suffix() {
        return spherical() ? "_spherical_fog" : "";
    }

    public static void appendDefines(Compilation ctx) {
        if (spherical()) {
            ctx.define(SPHERICAL_DEFINE);
        }
    }
}
