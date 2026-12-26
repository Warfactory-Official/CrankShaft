// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock
package me.mlbv.meshlet.mesh.gl;

import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;

public final class MeshFeatureConfig {
    private static final int BIT_RGSS = 1;
    private static final int BIT_BARYCENTRIC = 1 << 1;
    private static final int BIT_LINEAR = 1 << 2;

    // OFF by default: benchmarking found it neutral-to-regression. A future config option flips this.
    private static volatile boolean barycentricEnabled = false;

    private MeshFeatureConfig() {
    }

    public static void setBarycentricEnabled(boolean enabled) {
        barycentricEnabled = enabled;
    }

    public static int currentKey() {
        int key = baseKey();
        if ((key & BIT_LINEAR) != 0) return key;
        if (Minecraft.getInstance().options.textureFiltering().get() == TextureFilteringMethod.RGSS) return key | BIT_RGSS;
        return key;
    }

    static int baseKey() {
        int key = TerrainAtlasFilter.linear() ? BIT_LINEAR : 0;
        if (barycentricEnabled) key |= BIT_BARYCENTRIC;
        return key;
    }

    static int rgssKey(int base) {
        return (base & BIT_LINEAR) != 0 ? base : base | BIT_RGSS;
    }

    public static void applyFeatureDefines(Compilation ctx, int key) {
        if ((key & BIT_RGSS) != 0) {
            ctx.define("MESHLET_RGSS");
        }
        if ((key & BIT_BARYCENTRIC) != 0) {
            ctx.define("MESHLET_BARYCENTRIC");
        }
        if ((key & BIT_LINEAR) != 0) {
            ctx.define(TerrainAtlasFilter.LINEAR_DEFINE);
        }
    }

    public static void applyFragExtensions(Compilation ctx, int key) {
        if ((key & BIT_BARYCENTRIC) != 0) {
            ctx.requireExtension("GL_NV_fragment_shader_barycentric");
            ctx.requireExtension("GL_NV_gpu_shader5");
            ctx.requireExtension("GL_NV_shader_buffer_load");
        }
    }
}
