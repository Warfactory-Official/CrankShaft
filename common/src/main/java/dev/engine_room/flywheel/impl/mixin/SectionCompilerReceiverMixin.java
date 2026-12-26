package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainReceiverCompilation;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
#if NEOFORGE
import net.neoforged.neoforge.client.event.AddSectionGeometryEvent;
#endif
import org.spongepowered.asm.mixin.Mixin;
#if NEOFORGE

import java.util.List;
#endif

@Mixin(SectionCompiler.class)
abstract class SectionCompilerReceiverMixin {
    #if NEOFORGE
    // The overload vanilla's deprecated one forwards to, and the only one NeoForge calls.
    @WrapMethod(method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;")
    private SectionCompiler.Results flywheel$receiverScope(SectionPos section, RenderSectionRegion region,
                                                           VertexSorting sorting, SectionBufferBuilderPack builders,
                                                           List<AddSectionGeometryEvent.AdditionalSectionRenderer> additionalRenderers,
                                                           Operation<SectionCompiler.Results> original) {
    #else
    @WrapMethod(method = "compile")
    private SectionCompiler.Results flywheel$receiverScope(SectionPos section, RenderSectionRegion region,
                                                           VertexSorting sorting, SectionBufferBuilderPack builders,
                                                           Operation<SectionCompiler.Results> original) {
    #endif
        try (var _ = TerrainReceiverCompilation.begin(
                ((RenderSectionRegionReceiverAccessor) region).flywheel$receiverLevel(), section.asLong())) {
            return original.call(section, region, sorting, builders #if NEOFORGE , additionalRenderers #endif);
        }
    }
}
