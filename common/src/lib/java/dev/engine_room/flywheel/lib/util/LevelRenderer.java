package dev.engine_room.flywheel.lib.util;

import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Flywheel's stand-in for vanilla's removed {@code LevelRenderer.getLightColor}.
 */
public final class LevelRenderer {
    // Compat with LambDynamicLights: it adds its lights to BrightnessGetter.DEFAULT, but a visual keeps this value until
    // its next relight and the shaders add dynamic lights every frame.
    private static final LightCoordsUtil.BrightnessGetter LEVEL_LIGHT = (level, pos) -> LightCoordsUtil.pack(
            level.getBrightness(LightLayer.BLOCK, pos), level.getBrightness(LightLayer.SKY, pos));

    private LevelRenderer() {
    }

    public static int getLightColor(Level level, BlockPos pos) {
        return getLightColor(level, level.getBlockState(pos), pos);
    }

    public static int getLightColor(Level level, BlockState state, BlockPos pos) {
        return LightCoordsUtil.getLightCoords(LEVEL_LIGHT, level, state, pos);
    }
}
