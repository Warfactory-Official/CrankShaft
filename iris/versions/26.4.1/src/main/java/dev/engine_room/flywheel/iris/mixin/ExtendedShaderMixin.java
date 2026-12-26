package dev.engine_room.flywheel.iris.mixin;

import com.mojang.renderpearl.util.TextureViewAndSampler;
import net.irisshaders.iris.pipeline.programs.ExtendedShader;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;
import java.util.Map;

@Mixin(ExtendedShader.class)
abstract class ExtendedShaderMixin {
    @Unique
    private static final String[] flywheel$mainTexture = {"Sampler0", "u_BlockTex", "u_MainSampler"};
    @Unique
    private static final String[] flywheel$overlayTexture = {"Sampler1"};
    @Unique
    private static final String[] flywheel$lightTexture = {"Sampler2", "u_LightTex", "u_Lightmap"};

    @Shadow
    @Final
    private String name;
    @Shadow
    private Map<String, Object> drawResources;

    /**
     * @author CrankShaft contributors
     * @reason Iris's texture and sampler suppliers independently resolve these aliases on every bind.
     * Reuse the names in lookup order and read the live draw resources for each request.
     */
    @Overwrite
    private @Nullable TextureViewAndSampler texture(int unit) {
        String[] names = switch (unit) {
            case 0 -> flywheel$mainTexture;
            case 1 -> flywheel$overlayTexture;
            case 2 -> flywheel$lightTexture;
            default -> throw new IllegalArgumentException("unknown world sampler unit " + unit);
        };
        for (String key : names) {
            if (drawResources.get(key) instanceof TextureViewAndSampler texture) return texture;
        }
        if (unit != 0) return null;
        throw new IllegalStateException("missing world texture for " + name + ": " + Arrays.toString(names));
    }
}
