// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock

package me.mlbv.meshlet.mesh.vk;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.EngineImpl;
import dev.engine_room.flywheel.backend.engine.indirect.VkMeshVisualDrawManager;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainDrawManager;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainTranslucentMeshDrawStrategy;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.lib.backend.SimpleBackend;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.LevelAccessor;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

public final class VkMeshShaderBackends {
    public static final Backend VK_MESH_SHADER = register();
    private static final int PRIORITY = 1900;

    private VkMeshShaderBackends() {
    }

    private static Backend register() {
        VkPrograms.registerMeshTerrain(VkMeshPipelines::new);
        return SimpleBackend.builder()
                            .engineFactory(VkMeshShaderBackends::createEngine)
                            .priority(PRIORITY)
                            .supported(VkMeshShaderBackends::isSupported)
                            .gpuDriven(true)
                            .register(Backends.VK_MESH_SHADER_ID);
    }

    private static boolean isSupported() {
        VkPrograms programs = VkPrograms.get();
        return VkContext.isVulkanHost()
                && !ShadersModHelper.isShaderPackInUse()
                && VkCaps.MESH_SHADER_NEGOTIATED
                && ProgramAvailability.allows(ProgramAvailability.Feature.MESH)
                && programs != null && programs.instanceRoute() == VkPrograms.InstanceRoute.INDIRECT
                && SodiumCompat.ACTIVE;
    }

    private static EngineImpl createEngine(LevelAccessor level) {
        return new MeshEngine(level, Objects.requireNonNull(VkPrograms.get()));
    }

    private static final class MeshEngine extends EngineImpl {
        private final @Nullable VkTerrainMeshDrawStrategy opaque;
        private final @Nullable VkTerrainTranslucentMeshDrawStrategy translucent;

        MeshEngine(LevelAccessor level, VkPrograms programs) {
            super(level, new VkMeshVisualDrawManager(programs), Backends.MAX_ORIGIN_DISTANCE);
            // Auxiliary VisualizationLevels own visuals, not Sodium's main-world terrain arena.
            if (level == Minecraft.getInstance().level) {
                var terrain = programs.meshTerrain();
                opaque = terrain.opaqueStrategy();
                translucent = terrain.translucentStrategy();
                VkTerrainDrawManager.installMeshDrawStrategies(opaque, translucent);
            } else {
                opaque = null;
                translucent = null;
            }
        }

        @Override
        public void delete() {
            if (opaque != null) {
                VkTerrainDrawManager.releaseMeshDrawStrategies(opaque);
                opaque.delete();
                translucent.delete();
            }
            super.delete();
        }
    }
}
