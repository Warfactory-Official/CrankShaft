package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.render.renderer.LodRenderer;
import dev.engine_room.flywheel.backend.engine.far.NativeLayerDraws;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.NativeLodWater;
import dev.engine_room.flywheel.impl.compat.NativeWaterRenderer;
import dev.engine_room.flywheel.impl.compat.NativeWaterReplay;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Objects;

@Mixin(LodRenderer.class)
abstract class DhLodWaterMixin {
    // The shared terrain seam preserves both native engines' buffer selection and precedes fog/TAA/final blit.
    @WrapOperation(method = "renderTerrain(Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParam;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainRenderPass;)V",
            at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;render(Lcom/seibel/distanthorizons/api/methods/events/sharedParameterObjects/DhApiRenderParam;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainRenderPass;Lcom/seibel/distanthorizons/api/objects/util/IDhApiReadOnlyList;)V"))
    private void flywheel$water(IDhApiTerrainRenderer renderer, DhApiRenderParam params, EDhApiTerrainRenderPass pass,
                                IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> buffers,
                                Operation<Void> original, @Local(argsOnly = true) RenderParam frame) {
        if (!flywheel$replay(renderer, frame.apiCopy, pass != EDhApiTerrainRenderPass.TRANSPARENT,
                () -> original.call(renderer, params, pass, buffers))) {
            original.call(renderer, params, pass, buffers);
        }
    }

    /**
     * Replays the native transparent draw into the shared OIT producers, or under a shaderpack its registered host;
     * {@code false} leaves the draw to DH.
     */
    @Unique
    private static boolean flywheel$replay(Object renderer, DhApiRenderParam params, boolean opaque,
                                           Runnable transparent) {
        if (ShadersModHelper.isShaderPackInUse()) {
            return !opaque && DistantHorizonsCompat.replayShaderpackWater(params, transparent);
        }
        if (!(renderer instanceof NativeWaterRenderer nativeWater)) return false;
        NativeLodWater.observeDh(nativeWater);
        if (opaque) return false;
        return NativeLodWater.render(() -> DistantHorizonsCompat.farHost(params), new NativeWaterReplay.Layer() {
            @Override
            public boolean ready() {
                return nativeWater.flywheel$waterReady();
            }

            @Override
            public void draw() {
                transparent.run();
            }

            @Override
            public NativeLayerDraws capture() {
                return NativeLodWater.capture(Objects.requireNonNull(nativeWater.flywheel$layerSource()), transparent);
            }
        });
    }
}
