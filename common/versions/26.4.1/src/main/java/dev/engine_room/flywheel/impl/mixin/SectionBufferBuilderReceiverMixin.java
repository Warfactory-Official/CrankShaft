package dev.engine_room.flywheel.impl.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainReceiverCompilation;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionBufferBuilder.class)
abstract class SectionBufferBuilderReceiverMixin {
    @Shadow
    @Final
    private ChunkSectionLayer layer;

    @Inject(method = "build", at = @At("RETURN"))
    private void flywheel$captureReceivers(CallbackInfoReturnable<MeshData> cir) {
        var context = TerrainReceiverCompilation.current();
        var mesh = cir.getReturnValue();
        if (context == null || mesh == null) return;
        // The uber buffer allocates and moves terrain in texels; receivers follow the same units.
        mesh.flywheel$receiverIds(context.captureFaces(mesh.vertexBuffer(), mesh.drawState().vertexCount() / 4,
                layer.vertexBufferFaceSize(), layer.vertexBufferBakedFaceSize(),
                BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT.blockSize()));
    }
}
