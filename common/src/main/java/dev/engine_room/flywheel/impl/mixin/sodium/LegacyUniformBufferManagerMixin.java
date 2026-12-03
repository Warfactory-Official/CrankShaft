package dev.engine_room.flywheel.impl.mixin.sodium;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.impl.extension.UniformBufferManagerExtension;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

// Compat with Sodium 0.9.2 (26.2) and 0.9.3-beta.1 (26.3), which mainline Iris requires: the region translation
// carries the camera fraction.
@Mixin(UniformBufferManager.class)
abstract class LegacyUniformBufferManagerMixin implements UniformBufferManagerExtension {
    @Shadow
    public abstract void update(ChunkRenderMatrices matrices, FogParameters fogParameters);

    @Shadow
    public abstract GpuBufferSlice getUniformBuffer();

    @Shadow
    public abstract GpuBuffer getSectionTimeInfo();

    @Override
    public void flywheel$publish(ChunkRenderMatrices matrices, FogParameters fog, CameraTransform camera) {
        update(matrices, fog);
        GuestTerrainGate.setSodiumCamera(camera.intX, camera.intY, camera.intZ, camera.fracX, camera.fracY,
                camera.fracZ);
        GuestTerrainGate.setSodiumUniforms(getUniformBuffer(), getSectionTimeInfo());
    }
}
