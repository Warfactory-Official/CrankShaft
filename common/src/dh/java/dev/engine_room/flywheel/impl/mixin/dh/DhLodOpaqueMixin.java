#if DH >= 3.3.5
package dev.engine_room.flywheel.impl.mixin.dh335;
#else
package dev.engine_room.flywheel.impl.mixin.dh334;
#endif

#if DH >= 3.3.5
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.core.render.RenderParam;
#else
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.render.renderPass.IDhTerrainRenderer;
#endif
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.renderer.LodRenderer;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.DhStaticVisuals;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LodRenderer.class)
abstract class DhLodOpaqueMixin {
    // Both DH engines have closed their terrain pass here; opaque depth excludes water and, but for DH 3.3.5 with SSAO,
    // generic objects.
    #if DH >= 3.3.5
    // Compat with DH 3.3.5: OPAQUE_WITHOUT_SSAO is the last opaque terrain pass; with SSAO on, the generic objects SSAO
    // shades precede it.
    @Inject(method = "renderTerrain(Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParam;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainRenderPass;)V",
            at = @At("RETURN"))
    private void flywheel$afterOpaque(IDhApiTerrainRenderer renderer, RenderBufferHandler buffers, RenderParam params,
                                      EDhApiTerrainRenderPass pass, CallbackInfo ci) {
        if (pass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO) flywheel$opaqueClosed(params, buffers);
    }
    #else
    @Inject(method = "renderTerrain(Lcom/seibel/distanthorizons/core/wrapperInterfaces/render/renderPass/IDhTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParams;ZLcom/seibel/distanthorizons/core/wrapperInterfaces/minecraft/IProfilerWrapper;)V",
            at = @At("RETURN"))
    private void flywheel$afterOpaque(IDhTerrainRenderer renderer, RenderBufferHandler buffers, RenderParams params,
                                      boolean opaque, IProfilerWrapper profiler, CallbackInfo ci) {
        if (opaque) flywheel$opaqueClosed(params, buffers);
    }
    #endif

    @Unique
    private static void flywheel$opaqueClosed(DhApiRenderParam params, RenderBufferHandler buffers) {
        if (GuestTerrainGate.renderingShadow()) return;
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        if (manager != null) manager.prepareFarFrame();
        DhStaticVisuals.draw(params, buffers);
        DistantHorizonsCompat.afterOpaque(params);
    }
}
