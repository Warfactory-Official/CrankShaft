package dev.engine_room.flywheel.iris;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Carrier pipelines whose Vulkan pipelines clamp fragment depth instead of clipping at the depth range, as GL sets
 * {@code GL_DEPTH_CLAMP} around their draws. Iris builds pipelines on its workers: any thread.
 */
public final class DepthClamps {
    private static final Set<RenderPipeline> CARRIERS = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    private DepthClamps() {
    }

    public static void add(RenderPipeline carrier) {
        CARRIERS.add(carrier);
    }

    public static boolean clamps(@Nullable RenderPipeline carrier) {
        return carrier != null && CARRIERS.contains(carrier);
    }
}
