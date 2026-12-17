package dev.engine_room.flywheel.impl.mixin;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.render.renderer.LodRenderer;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.impl.compat.DhStaticVisuals;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LodRenderer.class)
abstract class DhLodOpaqueMixin {
    // Both DH engines have closed their terrain pass at RETURN. OPAQUE_WITHOUT_SSAO is the last opaque terrain pass:
    // its depth excludes water, and generic objects unless SSAO is on, which draws them before it. An API render
    // definition may close the seam earlier (DistantHorizonsCompat.opaqueClosed).
    @Inject(method = "renderTerrain(Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParam;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainRenderPass;)V",
            at = @At("HEAD"))
    private void flywheel$beginOpaque(IDhApiTerrainRenderer renderer, RenderBufferHandler buffers, RenderParam params,
                                      EDhApiTerrainRenderPass pass, CallbackInfo ci) {
        if (pass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO) {
            DistantHorizonsCompat.beginOpaque(() -> flywheel$opaqueClosed(params, buffers));
        }
    }

    @Inject(method = "renderTerrain(Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParam;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainRenderPass;)V",
            at = @At("RETURN"))
    private void flywheel$afterOpaque(IDhApiTerrainRenderer renderer, RenderBufferHandler buffers, RenderParam params,
                                      EDhApiTerrainRenderPass pass, CallbackInfo ci) {
        if (pass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO) DistantHorizonsCompat.opaqueClosed();
    }

    @Unique
    private static void flywheel$opaqueClosed(DhApiRenderParam params, RenderBufferHandler buffers) {
        if (GuestTerrainGate.renderingShadow()) return;
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        if (manager != null) manager.prepareFarFrame();
        DhStaticVisuals.draw(params, buffers);
        DistantHorizonsCompat.afterOpaque(params);
    }
}
