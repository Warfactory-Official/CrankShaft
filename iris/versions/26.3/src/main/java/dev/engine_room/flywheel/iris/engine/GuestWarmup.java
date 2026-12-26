package dev.engine_room.flywheel.iris.engine;

import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.HeapSupport;
import dev.engine_room.flywheel.backend.compile.ShaderCompilationMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatchers;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.iris.compile.GuestHeap;
import dev.engine_room.flywheel.iris.compile.ParticleFlattenTargets;
import dev.engine_room.flywheel.iris.compile.GuestOit;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.IrisBackends;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL45C;

/**
 * Builds the Iris 1.12 guest's programs before their first draw, for the installed Iris pipeline, the selected
 * guest tier, terrain mode and overlay registrations, and the seeded registrations: at resource loading under a pack,
 * on guest selection, configuration and overlay changes ({@link ShaderWarmup#registerGuest}), and when Iris installs a
 * pipeline. Registrations made later build at their first draw. A program that fails to build or compile rejects the
 * tier ({@link BackendUnavailableException}), or leaves terrain to Sodium when only terrain failed. Render thread.
 */
public final class GuestWarmup {
    private static @Nullable IrisRenderingPipeline prepared;
    private static @Nullable ShaderSources sources;

    private GuestWarmup() {
    }

    /**
     * Client initialization, with the Iris 1.12 guest backends.
     */
    public static void register() {
        ShaderWarmup.register(GuestWarmup::warm);
        ShaderWarmup.registerGuest(GuestWarmup::warm);
    }

    /**
     * Iris returned {@code pipeline} from its preparation, which runs every frame and on world join, dimension and
     * pack changes; a reload or engagement in progress warms on its own.
     */
    public static void prepared(IrisRenderingPipeline pipeline) {
        if (pipeline == prepared || ShaderWarmup.pending()) return;
        prepared = pipeline;
        BackendManagerImpl.warmWithRecovery(GuestWarmup::warm);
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
            GuestPipelines.release();
            GuestOit.release(pipeline);
            ParticleFlattenTargets.release(pipeline);
        }
        var backend = BackendManager.currentBackend();
        if (backend != IrisBackends.IRIS_INSTANCING && backend != IrisBackends.IRIS_INDIRECT
                && backend != IrisBackends.IRIS_VK_INDIRECT) return;
        if (BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) return;
        long start = System.nanoTime();
        boolean indirect = backend != IrisBackends.IRIS_INSTANCING;
        ShaderWarmup.seedRegistrations();
        boolean compute = indirect && GuestHeap.fits(pipeline);
        Runnable instances = () -> {
            GuestPassDrawManager.warm(pipeline, indirect);
            if (indirect) {
                GuestInstanceUploads.warm();
                GuestCulling.warm(HeapSupport.drawn(InstanceTypeIds.snapshot().types(), compute), compute);
            }
        };
        compile(pipeline, instances);
        if (compute) GuestComputeDevice.warm();
        if (SodiumClassLoadCheck.PRESENT && GuestTerrainGate.enabled() && TerrainDispatchers.isSupported()) {
            try {
                compile(pipeline, () -> GuestTerrainDispatcher.warm(pipeline,
                        BackendManagerImpl.isGpuDriven(), pipeline.hasShadowRenderTargets()));
            } catch (BackendUnavailableException failure) {
                if (Boolean.getBoolean("crankshaft.shader.strict")) throw failure;
                GuestTerrainDispatcher.disableAfterInitFailure(failure);
                // The failure released every program.
                compile(pipeline, instances);
            }
        }
        FlwBackend.LOGGER.info("Iris guest warm-up took {}ms ({})", (System.nanoTime() - start) / 1_000_000,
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
        GuestPipelines.release();
        GuestOit.release(pipeline);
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
        return new BackendUnavailableException("Iris guest program failed: " + failure.getMessage(),
                failure);
    }
}
