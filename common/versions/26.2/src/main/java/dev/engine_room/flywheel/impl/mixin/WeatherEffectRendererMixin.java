package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.impl.FabulousReroute;
import net.minecraft.client.renderer.WeatherEffectRenderer;
#if NEOFORGE
import net.minecraft.client.renderer.state.level.LevelRenderState;
#endif
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WeatherEffectRenderer.class)
abstract class WeatherEffectRendererMixin {
    #if NEOFORGE
    private static final String RENDER = "render(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V";
    #else
    private static final String RENDER = "render(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;)V";
    #endif

    @Shadow
    private @Nullable GpuBuffer vertexBuffer;

    @Inject(method = RENDER, at = @At("HEAD"), cancellable = true)
    private void flywheel$suppressVanillaWeather(CallbackInfo ci) {
        if (FabulousReroute.consumeSuppressWeather()) {
            ci.cancel();
        }
    }

    @Inject(method = RENDER,
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;getDynamicUniforms()Lnet/minecraft/client/renderer/DynamicUniforms;"),
            cancellable = true)
    private void flywheel$captureWeather(Vec3 _, WeatherRenderState renderState,
                                         #if NEOFORGE @Nullable LevelRenderState _, #endif CallbackInfo ci) {
        if (FabulousReroute.captureWeather(vertexBuffer, renderState.rainColumns.size(),
                renderState.snowColumns.size())) {
            ci.cancel();
        }
    }
}
