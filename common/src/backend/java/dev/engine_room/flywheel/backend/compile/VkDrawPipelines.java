package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.LightShader;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.MaterialShaders;
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Render-thread solid pipeline lookup. Only a new variant needs an immutable key for the compiler workers.
 * The uber shader covers all instance types, so its type is null.
 */
final class VkDrawPipelines {
    private final Int2ObjectOpenHashMap<Entry> entries = new Int2ObjectOpenHashMap<>();
    private final BiFunction<Key, ProgramGeneration, VkAsyncBuilds.Build<?>> request;

    VkDrawPipelines(BiFunction<Key, ProgramGeneration, VkAsyncBuilds.Build<?>> request) {
        this.request = request;
    }

    VkAsyncBuilds.@Nullable Build<?> select(@Nullable InstanceType<?> type, Material material, boolean embedded,
                                           LightSmoothness smoothness, int colorFormat, int depthFormat,
                                           ProgramGeneration generation) {
        var shaders = material.shaders();
        var light = material.light();
        var blend = VkGraphicsPipeline.bakedBlend(material);
        var debug = FrameUniforms.debugMode();
        int hash = Objects.hashCode(type);
        hash = 31 * hash + shaders.hashCode();
        hash = 31 * hash + light.hashCode();
        hash = 31 * hash + Objects.hashCode(blend);
        hash = 31 * hash + debug.ordinal();
        hash = 31 * hash + smoothness.ordinal();
        hash = 31 * hash + colorFormat;
        hash = 31 * hash + depthFormat;
        hash = 31 * hash + Boolean.hashCode(embedded);

        var first = entries.get(hash);
        for (var entry = first; entry != null; entry = entry.next) {
            var key = entry.key;
            if (key.embedded == embedded && key.colorFormat == colorFormat && key.depthFormat == depthFormat
                    && key.debug == debug && key.smoothness == smoothness && Objects.equals(key.type, type)
                    && Objects.equals(key.materialShaders, shaders) && Objects.equals(key.light, light)
                    && Objects.equals(key.blend, blend)) {
                return entry.versions.selectWithGeneration(generation, key, request);
            }
        }

        var key = new Key(type, shaders, light, smoothness, debug, colorFormat, depthFormat, blend, embedded);
        var versions = new ProgramVersions<>(VkAsyncBuilds.TRACKER);
        entries.put(hash, new Entry(key, versions, first));
        return versions.selectWithGeneration(generation, key, request);
    }

    void release() {
        for (var first : entries.values()) {
            for (var entry = first; entry != null; entry = entry.next) {
                entry.versions.release();
            }
        }
        entries.clear();
    }

    private record Entry(Key key, ProgramVersions<VkAsyncBuilds.Build<?>> versions, @Nullable Entry next) {
    }

    record Key(@Nullable InstanceType<?> type, MaterialShaders materialShaders, LightShader light,
               LightSmoothness smoothness, DebugMode debug, int colorFormat, int depthFormat,
               VkGraphicsPipeline.@Nullable Blend blend, boolean embedded) {
    }
}
