// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock
package me.mlbv.meshlet.mesh.gl;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.engine.EngineImpl;
import dev.engine_room.flywheel.backend.engine.indirect.MeshVisualDrawManager;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainTranslucentMeshDrawStrategy;
import dev.engine_room.flywheel.backend.gl.GlCompat;
#if MC < 26.3
import dev.engine_room.flywheel.impl.compat.CompatMod;
#endif
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.lib.backend.SimpleBackend;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.LevelAccessor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

public final class MeshShaderBackends {
    public static final Backend GL_MESH_SHADER = register();
    private static final int PRIORITY = 900;

    private MeshShaderBackends() {
    }

    private static Backend register() {
        #if MC < 26.3
        // Iris 1.12 (26.3) has no mesh guest.
        if (CompatMod.IRIS.isLoaded) {
            IrisMeshBackends.init();
        }
        #endif
        IndirectPrograms.registerMeshTerrain(_ -> new GlMeshPipelines());
        return SimpleBackend.builder()
                            .engineFactory(MeshEngine::new)
                            .priority(PRIORITY)
                            .supported(MeshShaderBackends::isSupported)
                            .gpuDriven(true)
                            .register(Backends.GL_MESH_SHADER_ID);
    }

    private static boolean isSupported() {
        // Sodium is mandatory: the terrain tier consumes Sodium's live geometry arena and the rasterizers reference
        // its classes -- without it createEngine() would NoClassDefFoundError, so never select this backend.
        return GlCompat.SUPPORTS_TERRAIN_MESH && ProgramAvailability.allows(ProgramAvailability.Feature.MESH)
                && GL.getCapabilities().glMultiDrawMeshTasksIndirectNV != MemoryUtil.NULL
                && IndirectPrograms.allLoaded() && SodiumCompat.ACTIVE && !ShadersModHelper.isShaderPackInUse();
    }

    private static final class MeshEngine extends EngineImpl {
        private final @Nullable TerrainMeshDrawStrategy opaque;
        private final @Nullable TerrainTranslucentMeshDrawStrategy translucent;

        MeshEngine(LevelAccessor level) {
            this(level, IndirectPrograms.get());
        }

        private MeshEngine(LevelAccessor level, IndirectPrograms programs) {
            super(level, new MeshVisualDrawManager(programs), Backends.MAX_ORIGIN_DISTANCE);
            // Auxiliary VisualizationLevels own visuals, not Sodium's main-world terrain arena.
            if (level == Minecraft.getInstance().level) {
                var terrain = programs.meshTerrain();
                opaque = terrain.opaqueStrategy();
                translucent = terrain.translucentStrategy();
                TerrainDrawDispatcher.installMeshDrawStrategies(opaque, translucent);
            } else {
                opaque = null;
                translucent = null;
            }
        }

        @Override
        public void delete() {
            if (opaque != null) {
                TerrainDrawDispatcher.releaseMeshDrawStrategies(opaque);
                opaque.delete();
                translucent.delete();
            }
            super.delete();
        }
    }
}
