package dev.engine_room.flywheel.iris.mixin;

#if MC >= 26.4
import dev.engine_room.flywheel.iris.IrisPassDescriptors;
#endif
import dev.engine_room.flywheel.iris.compile.ParticleFlattenTargets;
import dev.engine_room.flywheel.iris.compile.GuestOit;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.compile.FarLayerIrisBridge;
import dev.engine_room.flywheel.iris.compile.patches.PhotonSharedMemory;
import dev.engine_room.flywheel.iris.engine.GuestWarmup;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(IrisRenderingPipeline.class)
abstract class IrisRenderingPipelineMixin {
    @Shadow
    @Final
    private CompositeRenderer compositeRenderer;

    // Resizing and setup have finished; the begin passes clear capture storage immediately afterward.
    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/CompositeRenderer;renderAll()V"))
    private void flywheel$beginDeferredCapture(CallbackInfo _) {
        compositeRenderer.flywheel$beginDeferredCapture();
    }

    @Inject(method = "<init>", at = @At(value = "FIELD",
            target = "Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;packSamplers:Lnet/irisshaders/iris/samplers/PackSamplers;",
            opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void flywheel$registerOitSamplers(CallbackInfo _) {
        GuestOit.registerSamplers((IrisRenderingPipeline) (Object) this);
        ParticleFlattenTargets.registerSamplers((IrisRenderingPipeline) (Object) this);
    }

    #if MC >= 26.4
    // Iris recalculates the swap passes when the size or depth target changes.
    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/FinalPassRenderer;recalculateSwapPassSize()V"))
    private void flywheel$discardResizedPasses(CallbackInfo _) {
        IrisPassDescriptors.clear();
    }
    #endif

    @Inject(method = "destroy", at = @At("HEAD"))
    private void flywheel$releaseGuestPrograms(CallbackInfo _) {
        GuestPipelines.release((IrisRenderingPipeline) (Object) this);
        GuestOit.release((IrisRenderingPipeline) (Object) this);
        FarLayerIrisBridge.release((IrisRenderingPipeline) (Object) this);
        ParticleFlattenTargets.release((IrisRenderingPipeline) (Object) this);
        GuestWarmup.released((IrisRenderingPipeline) (Object) this);
        PhotonSharedMemory.clear();
        #if MC >= 26.4
        IrisPassDescriptors.clear();
        #endif
    }
}
