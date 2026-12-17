package dev.engine_room.flywheel.impl.compat;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import dev.engine_room.flywheel.backend.engine.far.NativeLayerDraws;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitShaders;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import org.jspecify.annotations.Nullable;

import java.util.function.Supplier;

/**
 * Coordinates native DH/Voxy water with the far renderer's selected transparency graph. Render thread only.
 */
public final class NativeLodWater {
    private static Coordinator coordinator = (_, _) -> false;
    private static @Nullable NativeWaterShaders shaders;
    private static @Nullable RawOitPass pass;
    private static @Nullable NativeLayerDraws capturing;
    private static @Nullable Runnable layerTarget;
    private static @Nullable NativeWaterRenderer dh;
    private static @Nullable NativeWaterSource voxy;
    private static Host activeHost = Host.NONE;

    private NativeLodWater() {
    }

    /**
     * Installed once by the far renderer; returning true means every required producer and resolve completed.
     */
    public static void register(Coordinator value) {
        coordinator = value;
    }

    /**
     * Records the native DH renderer before its opaque draw, making water preflight available to frame preparation.
     */
    public static void observeDh(NativeWaterRenderer renderer) {
        dh = renderer;
        activeHost = Host.DH;
    }

    /**
     * Records Voxy's native water source after section-renderer construction, before its first frame.
     */
    public static void observeVoxy(NativeWaterSource source) {
        voxy = source;
        activeHost = Host.VOXY;
    }

    /**
     * Requests the selected native DH water group before the far bake queue may publish translucent ownership.
     */
    public static boolean readyDh() {
        return !ShadersModHelper.isShaderPackInUse() && dh != null && dh.flywheel$waterReady();
    }

    /**
     * Requests the selected native Voxy water group before the far bake queue may publish translucent ownership.
     */
    public static boolean readyVoxy() {
        return !ShadersModHelper.isShaderPackInUse() && voxy != null && voxy.flywheel$waterShaders().ready();
    }

    /**
     * Preflight for the host that selected this frame's opaque terrain, before the far bake queue runs.
     */
    public static boolean readyActiveHost() {
        return switch (activeHost) {
            case DH -> readyDh();
            case VOXY -> readyVoxy();
            case NONE -> false;
        };
    }

    /**
     * Whether the host that selected this frame's opaque terrain draws into the native water layer.
     */
    public static boolean layeredActiveHost() {
        return activeHost == Host.DH;
    }

    public static void releaseDh() {
        dh = null;
        if (activeHost == Host.DH) activeHost = Host.NONE;
    }

    public static void releaseVoxy(NativeWaterSource source) {
        if (voxy == source) {
            voxy = null;
            if (activeHost == Host.VOXY) activeHost = Host.NONE;
        }
    }

    /**
     * Runs before the ordinary water pass; shaderpack hosts retain their own translucent program integration.
     */
    public static boolean render(Supplier<FarHost> target, NativeWaterReplay replay) {
        if (ShadersModHelper.isShaderPackInUse()) return false;
        return coordinator.render(target, replay);
    }

    /**
     * Vulkan: runs {@code draw}, the host's translucent draw, outside any pass, its passes recording their draw calls
     * for {@code source}'s pipeline instead of drawing. Render thread.
     */
    public static NativeLayerDraws capture(NativeLayerSource source, Runnable draw) {
        capturing = new NativeLayerDraws(source);
        draw.run();
        var draws = capturing;
        capturing = null;
        return draws;
    }

    /**
     * The capture in progress, into which the host's passes record.
     */
    public static @Nullable NativeLayerDraws capturing() {
        return capturing;
    }

    /**
     * GL: runs {@code draw}, the host's translucent draw, into the native water layer, which {@code target} binds in
     * place of the host's own targets. Render thread.
     */
    public static void drawLayer(Runnable target, Runnable draw) {
        layerTarget = target;
        draw.run();
        layerTarget = null;
    }

    /**
     * Inside {@link #drawLayer}, retargets the host's next draw after its own setup.
     */
    public static void bindLayer() {
        if (layerTarget != null) layerTarget.run();
    }

    public static void draw(NativeWaterShaders source, RawOitPass producer, Runnable draw) {
        shaders = source;
        pass = producer;
        var program = source.program(producer);
        program.bind();
        RawOitShaders.bind(program, producer.target());
        draw.run();
        shaders = null;
        pass = null;
        GlStateTracker.invalidateEncoderProgramCache();
    }

    /**
     * Reasserts producer attachments/state after the host has set up its draw resources.
     */
    public static void bindProducer() {
        if (pass != null) {
            pass.bind();
            // Native host shader binds bypass GlStateTracker.
            var program = shaders.program(pass);
            GlStateManager._glUseProgram(program.handle());
        }
    }

    private enum Host {NONE, DH, VOXY}

    @FunctionalInterface
    public interface Coordinator {
        /**
         * {@code target} is built only once the far renderer takes the frame.
         */
        boolean render(Supplier<FarHost> target, NativeWaterReplay replay);
    }
}
