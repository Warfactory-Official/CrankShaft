package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.minecraft.client.Minecraft;

import java.util.Objects;

public final class TerrainAtlasFilter {
    // Injected into a terrain fragment's preamble (absent when crisp); gates flw_sampleAtlas in texel_filter.glsl.
    public static final String LINEAR_DEFINE = "FLW_PIXEL_FILTER_LINEAR";

    private TerrainAtlasFilter() {
    }

    // Under a shader pack Iris samples Sodium's terrain NEAREST (see sampler()); guest terrain matches it.
    public static boolean linear() {
        return SodiumClassLoadCheck.PRESENT && !ShadersModHelper.isShaderPackInUse()
                && SodiumClientMod.options().quality.pixelFilteringMode == FilterMode.LINEAR;
    }

    // Iris's MixinDefaultChunkRenderer.iris$forceNearest substitutes clamp-to-edge NEAREST into
    // ShaderChunkRenderer.begin, which discards the argument; Sodium 0.9.2 draws with the sampler the caller passed.
    // A guest terrain draw therefore uses the same one every other path does.
    public static GpuSampler sampler() {
        return Objects.requireNonNull(Minecraft.getInstance().levelRenderer.chunkLayerSampler);
    }
}
