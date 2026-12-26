package dev.engine_room.flywheel.impl.mixin;

import dev.engine_room.flywheel.impl.ParticleRotation;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(QuadParticleRenderState.class)
abstract class QuadParticleRenderStateMixin implements ParticleRotation {
    @Unique private final Quaternionf flywheel$rotation = new Quaternionf();

    @Override
    public Quaternionf flywheel$resetRotation() {
        return flywheel$rotation.identity();
    }
}
