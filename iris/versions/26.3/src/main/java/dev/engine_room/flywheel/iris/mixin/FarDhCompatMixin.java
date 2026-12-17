package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.iris.compile.FarDhOit;
import dev.engine_room.flywheel.iris.compile.FarDhProgram;
import dev.engine_room.flywheel.iris.compile.FarHostOit;
import dev.engine_room.flywheel.iris.compile.FarLayerDhProgram;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DHCompatInternal.class)
abstract class FarDhCompatMixin implements FarDhProgram.Owner, FarDhOit.Owner, FarLayerDhProgram.Owner,
        FarHostOit.Owner {
    @Shadow
    @Final
    private IrisRenderingPipeline pipeline;
    @Shadow
    private IrisDhProgram terrain;
    @Shadow
    private IrisDhProgram water;
    @Shadow
    private IrisDhProgram shadow;
    @Unique
    private @Nullable FarDhOit flywheel$water;
    @Unique
    private @Nullable FarLayerDhProgram flywheel$layers;
    @Unique
    private @Nullable FarLayerDhProgram flywheel$shadowLayers;
    @Unique
    private @Nullable FarHostOit flywheel$host;

    @Inject(method = "prepare", at = @At("RETURN"))
    private void flywheel$prepareFar(CallbackInfo ci) {
        var far = terrain == null ? null : terrain.flywheel$far();
        if (far != null) far.prepare();
        // Iris draws the transparent pass with the terrain program when the pack has no dh_water.
        if (water != null) {
            boolean translucent = water != terrain;
            var source = translucent ? pipeline.getDHWaterShader().orElseThrow()
                    : pipeline.getDHTerrainShader().orElseThrow();
            var compat = (DHCompatInternal) (Object) this;
            flywheel$water = FarDhOit.create(compat, pipeline, source, translucent);
            if (flywheel$water != null) flywheel$water.prepare();
            flywheel$layers = FarLayerDhProgram.create(compat, pipeline, source, translucent);
            if (flywheel$layers != null) flywheel$layers.prepare();
            flywheel$host = FarHostOit.create(compat, pipeline, source, water, translucent);
            if (flywheel$host != null) flywheel$host.prepare();
        }
        if (shadow != null) {
            flywheel$shadowLayers = FarLayerDhProgram.createShadow((DHCompatInternal) (Object) this, pipeline,
                    pipeline.getDHShadowShader().orElseThrow());
            if (flywheel$shadowLayers != null) flywheel$shadowLayers.prepare();
        }
    }

    // Iris copies the completed opaque depth for dhDepthTex1 here; retained surfaces join it first.
    @Inject(method = "renderTerrain", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;copyTextureToTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/textures/GpuTexture;IIIIIII)V",
            ordinal = 1))
    private void flywheel$closeOpaque(CallbackInfo ci) {
        DistantHorizonsCompat.opaqueClosed();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void flywheel$closeWater(CallbackInfo ci) {
        if (flywheel$water != null) flywheel$water.close();
        if (flywheel$layers != null) flywheel$layers.close();
        if (flywheel$shadowLayers != null) flywheel$shadowLayers.close();
        if (flywheel$host != null) flywheel$host.close();
        flywheel$water = null;
        flywheel$layers = null;
        flywheel$shadowLayers = null;
        flywheel$host = null;
    }

    @Override
    public @Nullable FarDhProgram flywheel$far() {
        var far = terrain == null ? null : terrain.flywheel$far();
        return far != null && far.prepared() ? far : null;
    }

    @Override
    public @Nullable FarDhOit flywheel$water() {
        return flywheel$water;
    }

    @Override
    public @Nullable FarLayerDhProgram flywheel$layers() {
        return flywheel$layers;
    }

    @Override
    public @Nullable FarLayerDhProgram flywheel$shadowLayers() {
        return flywheel$shadowLayers;
    }

    @Override
    public @Nullable FarHostOit flywheel$host() {
        return flywheel$host;
    }
}
