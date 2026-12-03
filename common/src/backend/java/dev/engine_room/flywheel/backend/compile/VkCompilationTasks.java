package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkPipelineCaches;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loading-only Vulkan compilation. Each job exclusively owns its pipeline family or cache; the render thread
 * joins every job before any cache is consumed by drawing. Worker cleanup is transferred to the render thread.
 */
public final class VkCompilationTasks {
    private static volatile @Nullable Queue<Destroyable> cleanup;

    private VkCompilationTasks() {
    }

    /**
     * Off the render thread: queues {@code resource} for the render thread, joined loading's or
     * {@link VkAsyncBuilds}'s.
     */
    public static boolean deferCleanup(Destroyable resource) {
        if (RenderSystem.isOnRenderThread()) return false;
        Queue<Destroyable> pending = cleanup;
        if (pending != null) pending.add(resource);
        else VkAsyncBuilds.deferCleanup(resource);
        return true;
    }

    public static void run(List<Runnable> jobs) {
        VkAsyncBuilds.warm(() -> runJobs(jobs));
    }

    private static void runJobs(List<Runnable> jobs) {
        VkPipelineCaches.initialize();
        if (VkPrograms.bindlessTexturesEnabled()) VkBindlessTable.setLayoutHandle();
        int threads = Math.min(jobs.size(), Runtime.getRuntime().availableProcessors());
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        Queue<Destroyable> pending = new ConcurrentLinkedQueue<>();
        cleanup = pending;
        int stagesBefore = VkShaderCompiler.compiledStages();
        int reuseBefore = VkShaderCompiler.reusedStages();
        VkShaderCompiler.resetPeakCompilations();
        long start = System.nanoTime();
        Throwable failure = null;
        try (ExecutorService executor = Executors.newFixedThreadPool(threads,
                Thread.ofPlatform().name("CrankShaft-Vulkan-Compiler-", 0).factory())) {
            List<? extends Future<?>> futures = jobs.stream().map(job -> executor.submit(() -> {
                int current = active.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                try {
                    job.run();
                } finally {
                    active.decrementAndGet();
                }
            })).toList();
            // Join all jobs even when one fails: no worker can outlive a reload, cache destruction or the device.
            int joined = 0;
            boolean frames = true;
            for (Future<?> future : futures) {
                try {
                    for (; ; ) {
                        try {
                            future.get(50, TimeUnit.MILLISECONDS);
                            break;
                        } catch (TimeoutException _) {
                            if (!frames) continue;
                            try {
                                ShaderWarmupSplash.progress(joined, futures.size(), () -> {
                                });
                            } catch (Throwable frame) {
                                frames = false;
                                failure = mergeFailure(failure, frame);
                            }
                        }
                    }
                } catch (ExecutionException e) {
                    failure = mergeFailure(failure, e.getCause());
                } catch (InterruptedException e) {
                    failure = mergeFailure(failure, e);
                }
                joined++;
            }
        } finally {
            cleanup = null;
            pending.forEach(VkContext::deferDestroy);
        }
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException exception) throw exception;
        if (failure != null) throw new RuntimeException("Vulkan warmup interrupted", failure);
        FlwBackend.LOGGER.info(
                "Vulkan shader warmup: {} jobs, {} workers peak, {} shaderc peak, {} compiled stages, {} reused stages, {} cached SPIR-V bytes, {}ms",
                jobs.size(), peak.get(), VkShaderCompiler.peakCompilations(),
                VkShaderCompiler.compiledStages() - stagesBefore,
                VkShaderCompiler.reusedStages() - reuseBefore, VkShaderCompiler.cachedBytes(),
                (System.nanoTime() - start) / 1_000_000);
    }

    private static Throwable mergeFailure(@Nullable Throwable previous, Throwable next) {
        while (next instanceof CompletionException && next.getCause() != null) next = next.getCause();
        if (previous == null) return next;
        if (previous == next) return previous;
        if (previous instanceof BackendUnavailableException && !(next instanceof BackendUnavailableException)) {
            next.addSuppressed(previous);
            return next;
        }
        previous.addSuppressed(next);
        return previous;
    }
}
