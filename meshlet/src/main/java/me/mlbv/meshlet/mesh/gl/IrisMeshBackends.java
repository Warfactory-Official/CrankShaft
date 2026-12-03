// SPDX-License-Identifier: MIT OR LGPL-3.0-only
// Copyright (C) 2026 movblock
package me.mlbv.meshlet.mesh.gl;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.iris.IrisRuntime;
import dev.engine_room.flywheel.iris.engine.GuestEngine;
import dev.engine_room.flywheel.iris.engine.GuestIndirectDrawManager;
import dev.engine_room.flywheel.lib.backend.SimpleBackend;
import net.irisshaders.iris.Iris;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.LevelAccessor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.KHRShaderSubgroup;
import org.lwjgl.opengl.NVMeshShader;

final class IrisMeshBackends {
    static final Backend MESH = SimpleBackend.builder()
                                             .engineFactory(MeshGuest::new)
                                             .priority(895)
                                             .automaticSelection(false)
                                             .gpuDriven(true)
                                             .supported(
                                                     () -> !IrisRuntime.EXPERIMENTAL && GuestTerrainGate.meshEnabled() && !VkContext.isVulkanHost()
                                                             && GlCompat.SUPPORTS_TERRAIN_MESH && GL.getCapabilities().glMultiDrawMeshTasksIndirectCountNV != 0
                                                             && ProgramAvailability.allows(ProgramAvailability.Feature.MESH)
                                                             && GL.getCapabilities().GL_KHR_shader_subgroup && GlCompat.SUBGROUP_SIZE == 32
                                                             && (GL11C.glGetInteger(
                                                             KHRShaderSubgroup.GL_SUBGROUP_SUPPORTED_FEATURES_KHR)
                                                             & KHRShaderSubgroup.GL_SUBGROUP_FEATURE_ARITHMETIC_BIT_KHR) != 0
                                                             && (GL11C.glGetInteger(
                                                             KHRShaderSubgroup.GL_SUBGROUP_SUPPORTED_STAGES_KHR)
                                                             & NVMeshShader.GL_TASK_SHADER_BIT_NV) != 0
                                                             && IndirectPrograms.allLoaded() && Iris.isPackInUseQuick())
                                             .register(Backends.IRIS_MESH_SHADER_ID);

    static void init() {
    }

    private static final class MeshGuest extends GuestEngine {
        private final @Nullable TerrainMeshDrawStrategy terrain;

        MeshGuest(LevelAccessor level) {
            this(level, IndirectPrograms.get());
        }

        private MeshGuest(LevelAccessor level, IndirectPrograms programs) {
            super(level, new GuestIndirectDrawManager(programs));
            // Auxiliary VisualizationLevels own visuals, not Sodium's main-world terrain arena.
            terrain = level == Minecraft.getInstance().level ? programs.meshTerrain().guestStrategy() : null;
            if (terrain != null) TerrainDrawDispatcher.installGuestMeshDrawStrategy(terrain);
        }

        @Override
        public void delete() {
            if (terrain != null) {
                TerrainDrawDispatcher.releaseMeshDrawStrategies(terrain);
                terrain.delete();
            }
            super.delete();
        }
    }
}
