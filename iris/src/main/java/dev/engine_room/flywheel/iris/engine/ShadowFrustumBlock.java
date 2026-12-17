package dev.engine_room.flywheel.iris.engine;

import dev.engine_room.flywheel.iris.mixin.ShadowFrustumAccessors;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.shadows.frustum.BoxCuller;
import net.irisshaders.iris.shadows.frustum.CullEverythingFrustum;
import net.irisshaders.iris.shadows.frustum.advanced.AdvancedShadowCullingFrustum;
import net.irisshaders.iris.shadows.frustum.advanced.SafeZoneCullingFrustum;
import net.irisshaders.iris.shadows.frustum.fallback.BoxCullingFrustum;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Iris's light frustum ({@link ShadowRenderer#FRUSTUM}) as the std140 {@code _FlwShadowCull} block of
 * {@code iris/shadow_frustum.glsl}, for GPU caster culls. Render thread.
 */
public final class ShadowFrustumBlock {
    private static final int MAX_PLANES = 13;
    // vec4[13], vec3 + int, float, float.
    public static final int SIZE = 16 * MAX_PLANES + 24;

    private ShadowFrustumBlock() {
    }

    private static double maxDistance(@Nullable BoxCuller culler) {
        return culler == null ? 0 : ((ShadowFrustumAccessors.Culler) culler).flywheel$maxDistance();
    }

    /**
     * Writes this frame's frustum to {@link #SIZE} bytes at {@code pointer}; false when Iris culls everything.
     * {@code retainedDistance}: the distance box Iris may omit when vanilla's loaded range already bounds it, which
     * retained casters exceed; 0 for none.
     */
    public static boolean write(long pointer, Vec3i renderOrigin, Vec3 camera, double retainedDistance) {
        Frustum frustum = ShadowRenderer.FRUSTUM;
        if (frustum instanceof CullEverythingFrustum) {
            return false;
        }

        MemoryUtil.memSet(pointer, 0, SIZE);
        int planeCount = 0;
        double distance = 0;
        double safeZone = 0;
        if (frustum instanceof AdvancedShadowCullingFrustum advanced) {
            float[][] planes = ((ShadowFrustumAccessors.Advanced) advanced).flywheel$planes();
            planeCount = ((ShadowFrustumAccessors.Advanced) advanced).flywheel$planeCount();
            for (int i = 0; i < planeCount; i++) {
                for (int c = 0; c < 4; c++) {
                    MemoryUtil.memPutFloat(pointer + 16L * i + 4L * c, planes[i][c]);
                }
            }
            if (frustum instanceof SafeZoneCullingFrustum safe) {
                distance = maxDistance(((ShadowFrustumAccessors.SafeZone) safe).flywheel$distanceCuller());
                safeZone = maxDistance(((ShadowFrustumAccessors.Advanced) advanced).flywheel$boxCuller());
            } else {
                distance = maxDistance(((ShadowFrustumAccessors.Advanced) advanced).flywheel$boxCuller());
            }
        } else if (frustum instanceof BoxCullingFrustum box) {
            distance = maxDistance(((ShadowFrustumAccessors.Box) box).flywheel$boxCuller());
        }
        if (distance == 0) distance = retainedDistance;

        long tail = pointer + 16L * MAX_PLANES;
        MemoryUtil.memPutFloat(tail, (float) (renderOrigin.getX() - camera.x));
        MemoryUtil.memPutFloat(tail + 4, (float) (renderOrigin.getY() - camera.y));
        MemoryUtil.memPutFloat(tail + 8, (float) (renderOrigin.getZ() - camera.z));
        MemoryUtil.memPutInt(tail + 12, planeCount);
        MemoryUtil.memPutFloat(tail + 16, (float) distance);
        MemoryUtil.memPutFloat(tail + 20, (float) safeZone);
        return true;
    }
}
