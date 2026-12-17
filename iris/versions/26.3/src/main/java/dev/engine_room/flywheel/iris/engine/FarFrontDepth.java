package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.iris.compile.NativeDepth;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.targets.RenderTargets;
import org.joml.Vector4f;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Canonical depth of the native LoD front, owned by its Iris render targets. Render-thread calls only.
 * Sampler registration supplies a texture without a front at current target size.
 */
public final class FarFrontDepth {
    /**
     * No published front. Forward canonical 0.0 is the near plane; raw reversed depth of any point in front of the
     * camera exceeds -near / (far - near), so -1.0 is unreachable where raw 0.0 is the far plane.
     */
    public static final float NONE = 0, REVERSED_NONE = -1;
    private static final Map<RenderTargets, State> STATES = new IdentityHashMap<>();

    private FarFrontDepth() {
    }

    /**
     * Called once at the capture-frame boundary, after Iris resizes its targets. Profiles without a registered
     * consumer allocate no storage.
     * Resizing replaces the texture; sampler suppliers must obtain its current view.
     */
    public static void begin(RenderTargets targets) {
        var state = STATES.get(targets);
        if (state == null) return;
        int width = targets.getCurrentWidth();
        int height = targets.getCurrentHeight();
        if (state.view.getWidth(0) != width || state.view.getHeight(0) != height) {
            retire(state.view);
            state.view = create(width, height);
        }
        Iris.getRenderBackend().clearColors(List.of(state.view),
                new Vector4f(NativeDepth.active() ? REVERSED_NONE : NONE, 0, 0, 0));
    }

    /**
     * Registered samplers consume this render target's current texture.
     */
    public static GpuTextureView texture(RenderTargets targets) {
        return STATES.computeIfAbsent(targets,
                target -> new State(create(target.getCurrentWidth(), target.getCurrentHeight()))).view;
    }

    /**
     * Called by RenderTargets.destroy(), including teardown of a partially constructed Iris pipeline.
     */
    public static void close(RenderTargets targets) {
        var state = STATES.remove(targets);
        if (state != null) retire(state.view);
    }

    private static GpuTextureView create(int width, int height) {
        var device = RenderSystem.getDevice();
        return device.createTextureView(device.createTexture("flywheel far front depth",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                GpuFormat.R32_FLOAT, width, height, 1, 1));
    }

    private static void retire(GpuTextureView view) {
        var texture = view.texture();
        Iris.getRenderBackend().retire(() -> {
            view.close();
            texture.close();
        });
    }

    private static final class State {
        private GpuTextureView view;

        private State(GpuTextureView view) {
            this.view = view;
        }
    }
}
