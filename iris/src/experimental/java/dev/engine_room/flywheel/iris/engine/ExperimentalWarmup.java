package dev.engine_room.flywheel.iris.engine;

import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.ShaderCompilationMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatchers;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.iris.compile.ExperimentalFlatten;
import dev.engine_room.flywheel.iris.compile.ExperimentalOit;
import dev.engine_room.flywheel.iris.compile.ExperimentalPipelines;
import dev.engine_room.flywheel.iris.experimental.ExperimentalBackends;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL45C;

/**
 * Builds the experimental guest's programs before their first draw, for the installed Iris pipeline, the selected
 * guest tier, terrain mode and overlay registrations, and the seeded registrations: at resource loading under a pack,
 * on guest selection, configuration and overlay changes ({@link ShaderWarmup#registerGuest}), and when Iris installs a
 * pipeline. Registrations made later build at their first draw. A program that fails to build or compile rejects the
 * tier ({@link BackendUnavailableException}), or leaves terrain to Sodium when only terrain failed. Render thread.
 */
public final class ExperimentalWarmup {
    private static @Nullable IrisRenderingPipeline prepared;
    private static @Nullable ShaderSources sources;

    private ExperimentalWarmup() {
    }

    /**
     * Client initialization, with the experimental backends.
     */
    public static void register() {
        ShaderWarmup.register(ExperimentalWarmup::warm);
        ShaderWarmup.registerGuest(ExperimentalWarmup::warm);
    }

    /**
     * Iris returned {@code pipeline} from its preparation, which runs every frame and on world join, dimension and
     * pack changes; a reload or engagement in progress warms on its own.
     */
    public static void prepared(IrisRenderingPipeline pipeline) {
        if (pipeline == prepared || ShaderWarmup.pending()) return;
        prepared = pipeline;
        BackendManagerImpl.warmWithRecovery(ExperimentalWarmup::warm);
    }

    /**
     * Iris destroys {@code pipeline}.
     */
    public static void released(IrisRenderingPipeline pipeline) {
        if (prepared == pipeline) prepared = null;
    }

    private static void warm() {
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline)) return;
        // Resource loading superseded the sources of every program, also when it ran with the backend off.
        if (sources != FlwPrograms.SOURCES) {
            sources = FlwPrograms.SOURCES;
            ExperimentalPipelines.release();
            ExperimentalOit.release(pipeline);
            ExperimentalFlatten.release(pipeline);
        }
        var backend = BackendManager.currentBackend();
        if (backend != ExperimentalBackends.INSTANCING && backend != ExperimentalBackends.INDIRECT
                && backend != ExperimentalBackends.VULKAN) return;
        if (BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) return;
        long start = System.nanoTime();
        boolean indirect = backend != ExperimentalBackends.INSTANCING;
        ShaderWarmup.seedRegistrations();
        Runnable instances = () -> {
            ExperimentalDrawManager.warm(pipeline, indirect);
            if (indirect) ExperimentalCulling.warm(InstanceTypeIds.snapshot().types());
        };
        compile(pipeline, instances);
        if (SodiumClassLoadCheck.PRESENT && GuestTerrainGate.enabled() && TerrainDispatchers.isSupported()) {
            try {
                compile(pipeline, () -> ExperimentalTerrainDispatcher.warm(pipeline,
                        BackendManagerImpl.isGpuDriven(), pipeline.hasShadowRenderTargets()));
            } catch (BackendUnavailableException failure) {
                if (Boolean.getBoolean("crankshaft.shader.strict")) throw failure;
                ExperimentalTerrainDispatcher.disableAfterInitFailure(failure);
                // The failure released every program.
                compile(pipeline, instances);
            }
        }
        FlwBackend.LOGGER.info("experimental guest warm-up took {}ms ({})", (System.nanoTime() - start) / 1_000_000,
                indirect ? "indirect" : "instancing");
    }

    // Builds, then waits for every compile the build started, failed ones included.
    private static void compile(IrisRenderingPipeline pipeline, Runnable build) {
        RuntimeException failure = null;
        try {
            build.run();
        } catch (RuntimeException thrown) {
            failure = thrown;
        }
        try {
            Iris.getRenderBackend().finishCompilation();
        } catch (RuntimeException thrown) {
            if (failure == null) failure = thrown;
            else failure.addSuppressed(thrown);
        }
        if (failure == null) return;
        var unavailable = unavailable(failure);
        // On GL, Iris already closed the failed bindings these programs hold.
        ExperimentalPipelines.release();
        ExperimentalOit.release(pipeline);
        throw unavailable;
    }

    // As mainline's GL batch failures: the program is unusable, but exhausted memory and a lost device stay fatal.
    private static BackendUnavailableException unavailable(RuntimeException failure) {
        if (failure instanceof BackendUnavailableException unavailable) return unavailable;
        if (failure instanceof GpuDeviceLossException) throw failure;
        if (VkContext.isVulkanHost()) {
            // Iris and the device report Vulkan results (out of memory, device loss) as IllegalStateException; shader
            // compile and interface failures as IllegalArgumentException.
            if (failure instanceof IllegalStateException) throw failure;
        } else {
            int error = GlStateManager._getError();
            if (error == GL11C.GL_OUT_OF_MEMORY) throw new OutOfMemoryError(failure.getMessage());
            if (error == GL45C.GL_CONTEXT_LOST) throw new IllegalStateException("OpenGL context lost", failure);
        }
        return new BackendUnavailableException("Experimental Iris guest program failed: " + failure.getMessage(),
                failure);
    }
}
