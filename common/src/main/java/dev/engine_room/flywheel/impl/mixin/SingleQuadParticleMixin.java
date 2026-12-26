package dev.engine_room.flywheel.impl.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SingleQuadParticle.class)
abstract class SingleQuadParticleMixin {
    // extractRotatedQuad copies all four components into the group's storage before the next particle.
    @Redirect(method = "extract", at = @At(value = "NEW", target = "Lorg/joml/Quaternionf;"))
    private Quaternionf flywheel$particleRotation(QuadParticleRenderState state, Camera _, float _) {
        return state.flywheel$resetRotation();
    }
}
