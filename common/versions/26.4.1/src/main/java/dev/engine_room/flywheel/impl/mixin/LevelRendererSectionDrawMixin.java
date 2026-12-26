package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.impl.SectionDrawCache;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Mixin(LevelRenderer.class)
abstract class LevelRendererSectionDrawMixin {
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Unique
    private static final ChunkSectionLayer[] flywheel$layers = ChunkSectionLayer.values();
    @Unique
    private SectionDrawCache flywheel$sectionDraws = new SectionDrawCache();

    @Inject(method = {"resetLevelRenderData", "invalidateCompiledGeometry"}, at = @At("HEAD"), require = 2)
    private void flywheel$discardDraws(CallbackInfo _) {
        flywheel$sectionDraws = new SectionDrawCache();
    }

    // Both strategies allocate the section-info list first. Reuse it directly so hits need no list copy.
    @WrapOperation(method = {"prepareChunkRenders", "prepareChunkRendersIndirect"},
            at = @At(value = "NEW", target = "Ljava/util/ArrayList;", ordinal = 0), require = 2)
    private ArrayList<DynamicGpuData.ChunkSectionInfo> flywheel$sectionInfos(
            Operation<ArrayList<DynamicGpuData.ChunkSectionInfo>> _) {
        return flywheel$sectionDraws.infos();
    }

    // The third ArrayList holds the ordered batches passed to writeChunkSectionCommands.
    @WrapOperation(method = "prepareChunkRendersIndirect",
            at = @At(value = "NEW", target = "Ljava/util/ArrayList;", ordinal = 2))
    private ArrayList<List<DynamicGpuData.IndexedDraw>> flywheel$commandBatches(
            Operation<ArrayList<List<DynamicGpuData.IndexedDraw>>> _) {
        return flywheel$sectionDraws.nextBatches();
    }

    @WrapOperation(method = "prepareChunkRenders", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/DynamicGpuData;writeChunkSections([Lnet/minecraft/client/renderer/DynamicGpuData$ChunkSectionInfo;)[Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private GpuBufferSlice[] flywheel$writeSections(DynamicGpuData data, DynamicGpuData.ChunkSectionInfo[] infos,
                                                   Operation<GpuBufferSlice[]> original) {
        if (!flywheel$sectionDraws.hasFades()) return original.call(data, infos);
        return flywheel$sectionDraws.withFades(() -> original.call(data, infos));
    }

    @WrapOperation(method = {"prepareChunkRenders", "prepareChunkRendersIndirect"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;extractSectionDrawGroups(ZLjava/util/List;Ljava/util/Map;)I"),
            require = 2)
    private int flywheel$extractDraws(LevelRenderer renderer, boolean ordered,
                                      List<DynamicGpuData.ChunkSectionInfo> infos, Map<ChunkSectionLayer, List<?>> groups,
                                      Operation<Integer> original) {
        int cached = flywheel$sectionDraws.prepare(renderer.sectionRenderDispatcher(), renderer.visibleSections(),
                ordered, Util.toMillis(optionsRenderState.chunkSectionFadeInTime), groups);
        if (cached >= 0) {
            return cached;
        }
        int largest = original.call(renderer, ordered, infos, groups);
        flywheel$sectionDraws.finish(groups, largest);
        return largest;
    }

    @ModifyExpressionValue(method = "extractSectionDrawGroups", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;getSectionMesh()Lnet/minecraft/client/renderer/chunk/SectionMesh;"))
    private SectionMesh flywheel$captureMesh(SectionMesh mesh, @Local SectionRenderDispatcher.RenderSection section) {
        flywheel$sectionDraws.capture(section, mesh);
        return mesh;
    }

    @Redirect(method = "extractSectionDrawGroups", at = @At(value = "NEW",
            target = "Lnet/minecraft/client/renderer/DynamicGpuData$ChunkSectionInfo;"))
    private DynamicGpuData.ChunkSectionInfo flywheel$sectionInfo(int x, int y, int z, float visibility,
                                                               int start, int baked) {
        flywheel$sectionDraws.visibility(visibility);
        return flywheel$sectionDraws.currentLayer.info(x, y, z, visibility, start, baked);
    }

    @Redirect(method = "extractSectionDrawGroups", at = @At(value = "NEW",
            target = "Lnet/minecraft/client/renderer/DynamicGpuData$IndexedDraw;"))
    private DynamicGpuData.IndexedDraw flywheel$indexedDraw(int indices, int instances, int firstIndex,
                                                         int baseVertex, int baseInstance) {
        return flywheel$sectionDraws.currentLayer.command(indices, instances, firstIndex, baseVertex, baseInstance);
    }

    @Redirect(method = "extractSectionDrawGroups", at = @At(value = "NEW", target = "Ljava/util/ArrayList;"))
    private ArrayList<DynamicGpuData.IndexedDraw> flywheel$commands() {
        return flywheel$sectionDraws.nextCommands();
    }

    // The loop is read-only and visits the same layers for every visible section.
    @WrapOperation(method = "extractSectionDrawGroups", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;values()[Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;"))
    private ChunkSectionLayer[] flywheel$sectionLayers(Operation<ChunkSectionLayer[]> _) {
        return flywheel$layers;
    }

    // Vanilla discards a slice when there is no draw. Avoid probing the allocator for an absent layer.
    @WrapOperation(method = "extractSectionDrawGroups", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;getRenderSectionSlice(Lnet/minecraft/client/renderer/chunk/SectionMesh;Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;)Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSectionBufferSlice;"))
    private SectionRenderDispatcher.@Nullable RenderSectionBufferSlice flywheel$drawSlice(
            SectionRenderDispatcher dispatcher, SectionMesh mesh, ChunkSectionLayer layer,
            Operation<SectionRenderDispatcher.RenderSectionBufferSlice> original,
            @Local SectionMesh.@Nullable SectionDraw draw, @Local SectionRenderDispatcher.RenderSection section) {
        if (draw == null) return null;
        var data = section.flywheel$drawLayer(layer);
        if (data == null) {
            var slice = original.call(dispatcher, mesh, layer);
            if (slice == null) return null;
            data = new SectionDrawCache.Layer(slice);
            section.flywheel$drawLayer(layer, data);
        }
        // Vanilla constructs both records immediately after a successful slice lookup under the copy lock.
        flywheel$sectionDraws.currentLayer = data;
        return data.slice;
    }
}
