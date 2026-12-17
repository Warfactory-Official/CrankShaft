package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.iris.compile.FarDhOit;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(IrisDhProgram.class)
abstract class FarDhOitMixin {
    @Inject(method = "drawBatch", at = @At("HEAD"), cancellable = true)
    private void flywheel$recordWater(List<IrisDhProgram.Draw> draws, CallbackInfo ci) {
        if (FarDhOit.take(draws)) ci.cancel();
    }
}
