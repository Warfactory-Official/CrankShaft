package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.iris.compile.FarHostOit;
import dev.engine_room.flywheel.iris.compile.FarLayerDhProgram;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.compile.patches.GuestLodOcclusion;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PackSamplers.class)
abstract class PackSamplersMixin {
    // The heap is immutable after discovery; instance types may first appear after the world has loaded. The
    // no-argument constructor delegates here.
    @Inject(method = "<init>(Lnet/irisshaders/iris/gl/buffer/ShaderStorageBufferHolder;)V", at = @At("RETURN"))
    private void flywheel$registerGuestSamplers(CallbackInfo _) {
        PackSamplers pack = (PackSamplers) (Object) this;
        for (int unit = 0; unit < 3; unit++) {
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, "world/texture/" + unit, true);
        }
        pack.register(SamplerHeapLayout.Type.ISAMPLERBUFFER, "flywheel/u_SectionTimeInfo", true);
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/crumbling", true);
        pack.register(SamplerHeapLayout.Type.USAMPLERBUFFER, "flywheel/TerrainReceiverIds", true);
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/terrain_overlay/lightmap", true);
        for (int overlay = 0; overlay < GuestPipelines.MAX_OVERLAYS; overlay++) {
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/terrain_overlay/texture/" + overlay, true);
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/terrain_overlay/metadata/" + overlay, true);
        }
        if (DistantHorizonsCompat.ACTIVE)
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, GuestLodOcclusion.TERRAIN_DEPTH_KEY, true);
        // Far layer and deferred host DH programs build at DH prepare, after discovery.
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, FarLayerDhProgram.HOST_OPAQUE, true);
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, FarLayerDhProgram.MAIN_OPAQUE, true);
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, FarHostOit.HOST_OPAQUE, true);
        pack.register(SamplerHeapLayout.Type.SAMPLER2D, FarHostOit.MAIN_OPAQUE, true);
    }
}
