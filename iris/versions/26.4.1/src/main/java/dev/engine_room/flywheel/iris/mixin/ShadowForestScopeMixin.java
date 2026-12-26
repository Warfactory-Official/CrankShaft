package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.iris.engine.ShadowForestLease;
import net.irisshaders.iris.shadows.ShadowRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShadowRenderer.class)
abstract class ShadowForestScopeMixin {
    // Keep the renderer and its world out of the render thread's cached forest.
    @Unique
    private final Object flywheel$shadowForestOwner = new Object();

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/irisshaders/iris/mixinterface/ShadowRenderListAccess;iris$beginShadowRenderListScope()V"))
    private void flywheel$beginShadowForest(CallbackInfo _) {
        ShadowForestLease.begin(flywheel$shadowForestOwner);
    }

    // Iris restores Sodium's regular tree in the finally block before the bitmap becomes reusable.
    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/irisshaders/iris/mixinterface/ShadowRenderListAccess;iris$endShadowRenderListScope()V"))
    private void flywheel$endShadowForest(CallbackInfo _) {
        ShadowForestLease.end();
    }
}
