package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A LoD host's translucent draw calls of one frame, captured outside any pass for {@link NativeWaterLayer} to replay
 * with {@code source}'s pipeline: the resources bound by name at each draw, its vertex buffer and its 32-bit index
 * buffer. Render thread.
 */
public final class NativeLayerDraws {
    private final NativeLayerSource source;
    private final Map<String, GpuBuffer> uniforms = new HashMap<>();
    private final Map<String, Texture> textures = new HashMap<>();
    private final List<Draw> draws = new ArrayList<>();
    private @Nullable GpuBuffer vertices;
    private @Nullable GpuBuffer indices;

    public NativeLayerDraws(NativeLayerSource source) {
        this.source = source;
    }

    public NativeLayerSource source() {
        return source;
    }

    public void uniform(String name, GpuBuffer buffer) {
        uniforms.put(name, buffer);
    }

    public void texture(String name, GpuTextureView view, GpuSampler sampler) {
        textures.put(name, new Texture(view, sampler));
    }

    public void vertices(GpuBuffer buffer) {
        vertices = buffer;
    }

    public void indices(GpuBuffer buffer) {
        indices = buffer;
    }

    public void drawIndexed(int indexCount) {
        draws.add(new Draw(Map.copyOf(uniforms), Map.copyOf(textures), vertices, indices, indexCount));
    }

    List<Draw> draws() {
        return draws;
    }

    record Texture(GpuTextureView view, GpuSampler sampler) {
    }

    record Draw(Map<String, GpuBuffer> uniforms, Map<String, Texture> textures, GpuBuffer vertices,
                GpuBuffer indices, int indexCount) {
    }
}
