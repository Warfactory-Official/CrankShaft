#if DH >= 3.3.5
package dev.engine_room.flywheel.impl.mixin.dh335;
#else
package dev.engine_room.flywheel.impl.mixin.dh334;
#endif

#if DH >= 3.3.5
import com.llamalad7.mixinextras.sugar.Local;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.core.render.RenderParam;
#else
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.util.objects.SortedArraySet;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.render.renderPass.IDhTerrainRenderer;
#endif
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.core.render.renderer.LodRenderer;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.NativeLodWater;
import dev.engine_room.flywheel.impl.compat.NativeWaterRenderer;
import dev.engine_room.flywheel.impl.compat.NativeWaterReplay;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LodRenderer.class)
abstract class DhLodWaterMixin {
    // The shared terrain seam preserves both native engines' buffer selection and precedes fog/TAA/final blit.
    #if DH >= 3.3.5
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
    #else
    @WrapOperation(method = "renderTerrain(Lcom/seibel/distanthorizons/core/wrapperInterfaces/render/renderPass/IDhTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParams;ZLcom/seibel/distanthorizons/core/wrapperInterfaces/minecraft/IProfilerWrapper;)V",
            at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/core/wrapperInterfaces/render/renderPass/IDhTerrainRenderer;render(Lcom/seibel/distanthorizons/core/render/RenderParams;ZLcom/seibel/distanthorizons/core/util/objects/SortedArraySet;Lcom/seibel/distanthorizons/core/wrapperInterfaces/minecraft/IProfilerWrapper;)V"))
    private void flywheel$water(IDhTerrainRenderer renderer, RenderParams params, boolean opaque,
                                SortedArraySet<LodBufferContainer> buffers, IProfilerWrapper profiler,
                                Operation<Void> original) {
        if (!flywheel$replay(renderer, params.apiCopy, opaque,
                () -> original.call(renderer, params, false, buffers, profiler))) {
            original.call(renderer, params, opaque, buffers, profiler);
        }
    }
    #endif

    /**
     * Replays the native transparent draw into the shared OIT producers; {@code false} leaves the draw to DH.
     */
    @Unique
    private static boolean flywheel$replay(Object renderer, DhApiRenderParam params, boolean opaque,
                                           Runnable transparent) {
        if (ShadersModHelper.isShaderPackInUse() || !(renderer instanceof NativeWaterRenderer nativeWater)) {
            return false;
        }
        NativeLodWater.observeDh(nativeWater);
        if (opaque) return false;
        boolean drawn = NativeLodWater.render(() -> DistantHorizonsCompat.farHost(params), new NativeWaterReplay() {
            @Override
            public boolean ready() {
                return nativeWater.flywheel$waterReady();
            }

            @Override
            public void draw(RawOitPass pass) {
                NativeLodWater.draw(nativeWater.flywheel$waterShaders(), pass, () -> {
                    nativeWater.flywheel$prepareWater(params);
                    transparent.run();
                });
            }
        });
        nativeWater.flywheel$finishWater();
        return drawn;
    }
}
