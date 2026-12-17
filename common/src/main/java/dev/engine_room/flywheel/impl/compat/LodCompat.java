package dev.engine_room.flywheel.impl.compat;

import dev.engine_room.flywheel.api.lod.LodSurface;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntConsumer;

public final class LodCompat {
    /**
     * Blocks {@link #vanillaRadius()} reaches past the render distance.
     */
    public static final float RADIUS_MARGIN = 2 * Mth.SQRT_OF_TWO * 16;
    private static final List<IntConsumer> LISTENERS = new CopyOnWriteArrayList<>();
    private static int observed = -1;
    private static boolean depthInitialized;

    private LodCompat() {
    }

    static void depthInitialized() {
        depthInitialized = true;
    }

    #if MC >= 26.3
    /**
     * Declares the active native LoD shaders in the loading batch, on the render thread after device creation.
     */
    public static void warmGpuResources() {
        if (DistantHorizonsCompat.ACTIVE && !ShadersModHelper.isShaderPackInUse()) {
            LodDepthPass.warm();
            if (FarVisuals.available()) FarVisuals.warmGpuResources();
        }
    }
    #endif

    /**
     * Releases device-lived LoD resources on the render thread, before the graphics device closes.
     */
    public static void destroyGpuResources() {
        if (depthInitialized) {
            LodDepthPass.close();
            depthInitialized = false;
        }
        FarVisuals.destroyGpuResources();
        DistantHorizonsCompat.destroyGpuResources();
        VoxyCompat.destroyGpuResources();
    }

    public static int distance() {
        return Math.max(DistantHorizonsCompat.distance(), VoxyCompat.distance());
    }

    /**
     * Horizontal distance from the camera, in blocks, covering every vanilla and Sodium section: LoD terrain occludes
     * only past it. Render thread.
     */
    public static float vanillaRadius() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance() * 16 + RADIUS_MARGIN;
    }

    public static void onChange(IntConsumer listener) {
        LISTENERS.add(listener);
    }

    public static int observe() {
        int distance = distance();
        if (distance != observed) {
            observed = distance;
            for (IntConsumer listener : LISTENERS) {
                listener.accept(distance);
            }
        }
        return distance;
    }

    /**
     * Level frame terrain depth for the LoD fade: 0 after opaque terrain, 1 before translucent terrain, 2 after it.
     */
    public static void captureTerrainDepth(int stage) {
        if (DistantHorizonsCompat.ACTIVE) {
            LodDepthPass.captureTerrain(stage);
        }
    }

    public static CompletableFuture<LodSurface> surface(Heightmap.Types type, int minX, int minZ, int size) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level != null && DistantHorizonsCompat.distance() > 0) {
            return DistantHorizonsCompat.surface(level, type, minX, minZ, size);
        }
        if (level != null && VoxyCompat.distance() > 0) {
            return VoxyCompat.surface(level, type, minX, minZ, size);
        }
        return CompletableFuture.completedFuture(new LodSurface(minX, minZ, size, null));
    }
}
