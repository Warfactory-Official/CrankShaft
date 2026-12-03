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

@Mixin(UniformBufferManager.class)
abstract class UniformBufferManagerMixin implements UniformBufferManagerExtension {
    @Shadow
    public abstract void update(ChunkRenderMatrices matrices, FogParameters fogParameters,
                                CameraTransform cameraTransform);

    @Shadow
    public abstract GpuBufferSlice getUniformBuffer();

    @Shadow
    public abstract GpuBuffer getSectionTimeInfo();

    @Override
    public void flywheel$publish(ChunkRenderMatrices matrices, FogParameters fog, CameraTransform camera) {
        update(matrices, fog, camera);
        // The region translation is integral; Sodium-patched programs subtract the fraction from u_Globals.
        GuestTerrainGate.setSodiumCamera(camera.intX, camera.intY, camera.intZ, 0.0f, 0.0f, 0.0f);
        GuestTerrainGate.setSodiumUniforms(getUniformBuffer(), getSectionTimeInfo());
    }
}
