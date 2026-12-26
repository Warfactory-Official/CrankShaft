package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlProgram;
import com.mojang.renderpearl.backend.opengl.GlRenderPipeline;
import com.mojang.renderpearl.backend.opengl.Uniform;
import com.mojang.renderpearl.backend.opengl.VertexArray;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.backend.gl.GlStates;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntLists;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL31C;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Registers generated pipelines with Renderpearl's pass frontend, one compiled pipeline per render-pass subpass. GL
 * links one program per pipeline and wraps its subpass-independent draw state per subpass; Vulkan builds one pipeline
 * per subpass compatibility class, on first use unless warmed. All registration, lookup and destruction runs on the
 * render thread.
 */
public final class RenderPipelineCompiler {
    /**
     * Texture units a GL program bound through the frontend may use; Minecraft's GL state cache tracks at least these.
     */
    public static final int TEXTURE_UNITS = 16;
    private static final Map<RenderPipeline, GlBuild> PROGRAMS = new IdentityHashMap<>();
    // Mirrored in Mojang's pipeline cache under PipelineCache.Key(pipeline, subpass).
    private static final Map<RenderPipeline, Map<RenderPassLayout.Subpass, FrontendRenderPipeline>> VARIANTS =
            new IdentityHashMap<>();
    private static final Map<RenderPipeline, AssembledShaderSource> SOURCES = new IdentityHashMap<>();
    private static final Map<RenderPipeline, ProgramAvailability.Feature> OWNERS = new IdentityHashMap<>();
    private static final Map<RenderPipeline, GlAsyncCompiler.Pending> PENDING = new IdentityHashMap<>();
    private static final List<RenderPipeline> RELEASED = new ArrayList<>();
    private static final Map<RenderPipeline, List<RenderPipeline>> DERIVATIONS = new IdentityHashMap<>();
    private static final Map<RenderPipeline, RenderPipeline> DERIVED_BASES = new IdentityHashMap<>();
    private static final AssembledShaderSource NATIVE_SOURCE =
            new NativeSpirv.Source(RenderPipelineCompiler::nativeShader, Map.of());

    private static Map<RenderPipeline, AssembledShaderSource> collecting;
    private static Map<RenderPipeline, ProgramAvailability.Feature> collectingFeatures;
    private static Map<RenderPipeline, Set<RenderPassLayout.Subpass>> collectingSubpasses;
    private static ProgramAvailability.Feature feature;

    private RenderPipelineCompiler() {
    }

    /**
     * Synchronous; the result's subpass equals {@code subpass}.
     */
    public static CompiledRenderPipeline compile(RenderPipeline pipeline, AssembledShaderSource source,
                                                 RenderPassLayout.Subpass subpass) {
        RenderSystem.assertOnRenderThread();
        FrontendRenderPipeline cached = variant(pipeline, subpass);
        if (cached != null) return cached;
        if (VkContext.isVulkanHost()) {
            register(pipeline, source, null);
            return compileVulkan(pipeline, subpass);
        }
        if (!ready(pipeline)) {
            cancelPending(pipeline);
            warm(() -> precompile(pipeline, source));
        }
        return glVariant(pipeline, subpass);
    }

    /**
     * Declares inside {@link #warm}. Otherwise GL links the program now and Vulkan registers the source for
     * per-subpass builds.
     */
    public static void precompile(RenderPipeline pipeline, AssembledShaderSource source) {
        if (collecting != null) {
            collecting.putIfAbsent(pipeline, source);
            if (feature == null || !collectingFeatures.containsKey(pipeline)) collectingFeatures.put(pipeline, feature);
            return;
        }
        RenderSystem.assertOnRenderThread();
        if (VkContext.isVulkanHost()) {
            register(pipeline, source, null);
        } else if (!ready(pipeline)) {
            cancelPending(pipeline);
            warm(() -> precompile(pipeline, source));
        }
    }

    /**
     * Declares {@code subpass} inside {@link #warm}; {@link #compile} otherwise.
     */
    public static void precompile(RenderPipeline pipeline, AssembledShaderSource source,
                                  RenderPassLayout.Subpass subpass) {
        if (collecting == null) {
            compile(pipeline, source, subpass);
            return;
        }
        precompile(pipeline, source);
        collectingSubpasses.computeIfAbsent(pipeline, _ -> new LinkedHashSet<>()).add(subpass);
    }

    /**
     * Draw-time compilation: GL with parallel compilation links in the background and {@link #poll} publishes; GL
     * without it links now; Vulkan registers the source for per-subpass builds at first use. Declares like
     * {@link #precompile} inside {@link #warm}. A failure throws from the compiling call, the publishing poll or the
     * first Vulkan use, attributed to {@code owner} when non-null.
     */
    public static void request(RenderPipeline pipeline, AssembledShaderSource source,
                               ProgramAvailability.@Nullable Feature owner) {
        if (collecting != null) {
            if (owner == null) precompile(pipeline, source);
            else feature(owner, () -> precompile(pipeline, source));
            return;
        }
        RenderSystem.assertOnRenderThread();
        if (VkContext.isVulkanHost()) {
            if (owner == null || ProgramAvailability.allows(owner)) register(pipeline, source, owner);
            return;
        }
        if (ready(pipeline) || PENDING.containsKey(pipeline)) return;
        if (!GlAsyncCompiler.available()) {
            if (owner == null) precompile(pipeline, source);
            else ProgramAvailability.run(owner, () -> precompile(pipeline, source));
            return;
        }
        requireSupportedPipeline(pipeline);
        int stageCount = pipeline.getShaders().size();
        int[] types = new int[stageCount];
        String[] sources = new String[stageCount];
        String[] labels = new String[stageCount];
        int index = 0;
        for (var shader : pipeline.getShaders().entrySet()) {
            String label = shader.getValue().toString();
            types[index] = shader.getKey() == ShaderType.VERTEX ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER;
            sources[index] = NativeShaderPreprocessor.preprocess(Objects.requireNonNull(
                            source.getShader(shader.getValue(), shader.getKey()), "Missing shader source: " + label),
                    label, shader.getKey(), pipeline.getShaderDefines());
            labels[index++] = label;
        }
        String[] attributes = attributes(pipeline);
        GlNativeProgramPool.Key key = nativeKey(pipeline, types, sources, attributes, owner);
        if (key == null) {
            PENDING.put(pipeline, GlAsyncCompiler.submit(pipeline.getLocation().toString(), types, sources, labels,
                    attributes, owner, null, handle -> {
                        PENDING.remove(pipeline);
                        publish(pipeline, source, handle, null);
                    }, () -> PENDING.remove(pipeline)));
        } else {
            PENDING.put(pipeline, GlNativeProgramRequests.request(key,
                    (callback, failure) -> GlAsyncCompiler.submit(pipeline.getLocation().toString(), types, sources,
                            labels,
                            attributes, owner, null, callback, failure),
                    entry -> {
                        PENDING.remove(pipeline);
                        publish(pipeline, source, entry, null);
                    }, () -> PENDING.remove(pipeline)));
        }
    }

    /**
     * {@link #request}, warming {@code subpass}: declared inside {@link #warm}, built now on Vulkan otherwise.
     */
    public static void request(RenderPipeline pipeline, AssembledShaderSource source,
                               ProgramAvailability.@Nullable Feature owner, RenderPassLayout.Subpass subpass) {
        if (collecting != null) {
            if (owner == null) precompile(pipeline, source, subpass);
            else feature(owner, () -> precompile(pipeline, source, subpass));
            return;
        }
        request(pipeline, source, owner);
        if (VkContext.isVulkanHost() && ready(pipeline)) get(pipeline, subpass);
    }

    /**
     * Publishes {@code variant}, which differs from {@code base} only in fixed-function state, on base's linked
     * program without compiling: at once when base is ready and {@code now}, else when base publishes or, base being
     * ready, at the next {@link #poll}. Render thread, outside any render pass when {@code now}. {@code base}: a GL
     * pipeline compiled by {@link #request} or {@link #warm}, whose program the native pool leases.
     */
    static void derive(RenderPipeline base, RenderPipeline variant, boolean now) {
        if (now && ready(base)) {
            publishDerived(base, variant);
            return;
        }
        DERIVATIONS.computeIfAbsent(base, _ -> new ArrayList<>()).add(variant);
        DERIVED_BASES.put(variant, base);
    }

    private static void publishDerived(RenderPipeline base, RenderPipeline variant) {
        GlBuild build = PROGRAMS.get(base);
        var program = (ProgramLease) build.backend().program();
        publish(variant, SOURCES.get(base), program.entry.retain(), build.spirv());
    }

    private static void publishDerivations(RenderPipeline base) {
        List<RenderPipeline> variants = DERIVATIONS.remove(base);
        if (variants == null) return;
        for (RenderPipeline variant : variants) {
            DERIVED_BASES.remove(variant);
            publishDerived(base, variant);
        }
    }

    /**
     * GL: the program is linked. Vulkan: the source is registered; subpass pipelines build on first use.
     */
    public static boolean ready(RenderPipeline pipeline) {
        if (VkContext.isVulkanHost()) return SOURCES.containsKey(pipeline);
        GlBuild program = PROGRAMS.get(pipeline);
        return program != null && !program.backend().isClosed();
    }

    /**
     * Building in the background, declared in the running {@link #warm}, or awaiting {@link #derive} publication.
     */
    public static boolean pending(RenderPipeline pipeline) {
        return PENDING.containsKey(pipeline) || DERIVED_BASES.containsKey(pipeline)
                || collecting != null && collecting.containsKey(pipeline);
    }

    /**
     * A superseded pipeline: cancelled while building or awaiting derivation, otherwise destroyed at the next
     * {@link #poll}.
     */
    public static void release(RenderPipeline pipeline) {
        RenderPipeline base = DERIVED_BASES.remove(pipeline);
        if (base != null) {
            List<RenderPipeline> variants = DERIVATIONS.get(base);
            variants.remove(pipeline);
            if (variants.isEmpty()) DERIVATIONS.remove(base);
        } else if (!cancelPending(pipeline)) {
            RELEASED.add(pipeline);
        }
    }

    /**
     * Render thread, at a frame boundary outside any pass: destroys released pipelines and publishes completed
     * background compilations.
     */
    public static void poll() {
        RenderSystem.assertOnRenderThread();
        if (!RELEASED.isEmpty()) {
            for (RenderPipeline pipeline : RELEASED) {
                dropVariants(pipeline);
                GlBuild program = PROGRAMS.remove(pipeline);
                if (program != null) program.backend().close();
                SOURCES.remove(pipeline);
                OWNERS.remove(pipeline);
            }
            RELEASED.clear();
        }
        GlNativeProgramRequests.poll();
        GlAsyncCompiler.poll();
        pollDerivations();
    }

    // Bases that are neither ready nor pending failed, were released or lost to a cache reset.
    private static void pollDerivations() {
        for (var iterator = DERIVATIONS.entrySet().iterator(); iterator.hasNext(); ) {
            var derivation = iterator.next();
            RenderPipeline base = derivation.getKey();
            if (ready(base)) {
                for (RenderPipeline variant : derivation.getValue()) publishDerived(base, variant);
            } else if (pending(base)) {
                continue;
            }
            derivation.getValue().forEach(DERIVED_BASES::remove);
            iterator.remove();
        }
    }

    private static boolean cancelPending(RenderPipeline pipeline) {
        GlAsyncCompiler.Pending pending = PENDING.remove(pipeline);
        if (pending == null) return false;
        pending.cancel();
        return true;
    }

    /**
     * Resource-backed declaration in the current loading batch. It outlives resource reloads: LoD hosts draw its pass
     * in the frames engines skip ({@link ShaderWarmup#pending}), where {@link #get} rebuilds it from the reloaded
     * resources.
     */
    public static void precompileNative(RenderPipeline pipeline) {
        precompile(pipeline, NATIVE_SOURCE);
    }

    public static void feature(ProgramAvailability.Feature owner, Runnable declarations) {
        if (collecting == null) {
            ProgramAvailability.run(owner, declarations);
            return;
        }
        if (!ProgramAvailability.allows(owner)) return;
        ProgramAvailability.Feature previous = feature;
        feature = owner;
        try {
            declarations.run();
        } catch (ProgramAvailability.Failure failure) {
            throw failure;
        } catch (BackendUnavailableException failure) {
            throw new ProgramAvailability.Failure(owner, failure);
        } finally {
            feature = previous;
        }
    }

    /**
     * Render thread; declarations complete before validation/publication.
     */
    public static void warm(Runnable declarations) {
        RenderSystem.assertOnRenderThread();
        Map<RenderPipeline, AssembledShaderSource> requests = new LinkedHashMap<>();
        Map<RenderPipeline, ProgramAvailability.Feature> features = new LinkedHashMap<>();
        Map<RenderPipeline, Set<RenderPassLayout.Subpass>> subpasses = new LinkedHashMap<>();
        collecting = requests;
        collectingFeatures = features;
        collectingSubpasses = subpasses;
        try {
            declarations.run();
        } finally {
            collecting = null;
            collectingFeatures = null;
            collectingSubpasses = null;
        }
        if (VkContext.isVulkanHost()) {
            for (var request : requests.entrySet()) {
                register(request.getKey(), request.getValue(), features.get(request.getKey()));
            }
            warmVulkan(subpasses);
            return;
        }
        // GL programs are subpass-independent; their subpass wrappers are created at first use.
        Map<RenderPipeline, NativeSpirv.GlStages> recompiled = recompileNative(requests, features);
        try (GlCompilationBatch batch = new GlCompilationBatch()) {
            batch.splash(0);
            Map<GlNativeProgramPool.Key, List<Consumer<GlNativeProgramPool.Entry>>> grouped =
                    new LinkedHashMap<>();
            List<Runnable> pooled = new ArrayList<>();
            int sharedRequests = 0;
            for (var request : requests.entrySet()) {
                RenderPipeline pipeline = request.getKey();
                if (ready(pipeline)) continue;
                cancelPending(pipeline);
                requireSupportedPipeline(pipeline);
                NativeSpirv.GlStages spirv = recompiled.get(pipeline);
                int[] stages = new int[pipeline.getShaders().size()];
                int[] types = new int[stages.length];
                String[] sources = new String[stages.length];
                int index = 0;
                for (var shader : pipeline.getShaders().entrySet()) {
                    String label = shader.getValue().toString();
                    if (spirv != null) {
                        types[index] = spirv.types()[index];
                        sources[index] = spirv.sources()[index];
                    } else {
                        String stage = Objects.requireNonNull(request.getValue().getShader(shader.getValue(),
                                shader.getKey()), "Missing shader source: " + label);
                        types[index] = shader.getKey() == ShaderType.VERTEX
                                ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER;
                        sources[index] = NativeShaderPreprocessor.preprocess(stage, label, shader.getKey(),
                                pipeline.getShaderDefines());
                    }
                    stages[index] = batch.sharedShader(types[index], sources[index], label);
                    index++;
                }
                // Recompiled vertex inputs carry their reflected locations.
                String[] attributes = spirv == null ? attributes(pipeline) : new String[0];
                GlNativeProgramPool.Key key = nativeKey(pipeline, types, sources, attributes, features.get(pipeline));
                if (key == null) {
                    batch.link(pipeline.getLocation().toString(), stages, attributes,
                            handle -> publish(pipeline, request.getValue(), handle, spirv));
                    continue;
                }
                sharedRequests++;
                var group = grouped.get(key);
                if (group == null) {
                    group = new ArrayList<>();
                    grouped.put(key, group);
                    var members = group;
                    if (GlNativeProgramPool.contains(key)) {
                        pooled.add(() -> members.forEach(member ->
                                member.accept(Objects.requireNonNull(GlNativeProgramPool.acquire(key)))));
                    } else {
                        batch.link(pipeline.getLocation().toString(), stages, attributes, handle -> {
                            GlNativeProgramPool.Entry entry = GlNativeProgramPool.adopt(key, handle);
                            for (int i = 0; i < members.size(); i++) {
                                if (i != 0) entry = Objects.requireNonNull(GlNativeProgramPool.acquire(key));
                                members.get(i).accept(entry);
                            }
                        });
                    }
                }
                group.add(entry -> publish(pipeline, request.getValue(), entry, spirv));
            }
            FlwBackend.LOGGER.info("native GL program sharing: {} requests, {} distinct keys",
                    sharedRequests, grouped.size());
            batch.finish(() -> pooled.forEach(Runnable::run));
        } catch (GlCompilationBatch.Failure failure) {
            ProgramAvailability.Feature owner = null;
            for (RenderPipeline pipeline : requests.keySet()) {
                if (!failure.programs().contains(pipeline.getLocation().toString())) continue;
                ProgramAvailability.Feature candidate = features.get(pipeline);
                if (candidate == null) throw failure;
                if (owner == null) owner = candidate;
            }
            if (owner != null) throw new ProgramAvailability.Failure(owner, failure);
            throw failure;
        }
    }

    /**
     * The batch's native programs recompiled off the render thread; a failure is attributed as a link failure is.
     */
    private static Map<RenderPipeline, NativeSpirv.GlStages> recompileNative(
            Map<RenderPipeline, AssembledShaderSource> requests,
            Map<RenderPipeline, ProgramAvailability.Feature> features) {
        Map<RenderPipeline, CompletableFuture<NativeSpirv.GlStages>> tasks = new LinkedHashMap<>();
        Map<RenderPipeline, NativeSpirv.GlStages> recompiled = new IdentityHashMap<>();
        try (VkNativePipelineCompiler compiler = new VkNativePipelineCompiler()) {
            for (var request : requests.entrySet()) {
                if (!(request.getValue() instanceof NativeSpirv.Source source) || ready(request.getKey())) continue;
                tasks.put(request.getKey(), CompletableFuture.supplyAsync(
                        NativeSpirv.prepareGl(compiler, request.getKey(), source), Util.backgroundExecutor()));
            }
            // Every task completes before the compiler closes.
            CompletableFuture.allOf(tasks.values().toArray(CompletableFuture[]::new)).exceptionally(_ -> null).join();
        }
        for (var task : tasks.entrySet()) {
            try {
                recompiled.put(task.getKey(), task.getValue().join());
            } catch (CompletionException failure) {
                ProgramAvailability.Feature owner = features.get(task.getKey());
                if (owner != null && failure.getCause() instanceof BackendUnavailableException unavailable) {
                    throw new ProgramAvailability.Failure(owner, unavailable);
                }
                throw failure;
            }
        }
        return recompiled;
    }

    private static void warmVulkan(Map<RenderPipeline, Set<RenderPassLayout.Subpass>> subpasses) {
        List<PendingVulkanPipeline> pending = new ArrayList<>();
        try (VkNativeFrontendCompiler compiler = new VkNativeFrontendCompiler()) {
            for (var request : subpasses.entrySet()) {
                RenderPipeline pipeline = request.getKey();
                for (RenderPassLayout.Subpass subpass : request.getValue()) {
                    if (variant(pipeline, subpass) != null) continue;
                    pending.add(new PendingVulkanPipeline(pipeline, subpass, buildVulkan(compiler, pipeline,
                            subpass)));
                }
            }
        } catch (RuntimeException | Error failure) {
            pending.forEach(pipeline -> pipeline.compiled.close());
            throw failure;
        }
        // Publish only after every requested stage and GPU pipeline has succeeded.
        for (var pipeline : pending) putVariant(pipeline.pipeline, pipeline.subpass, pipeline.compiled.frontend());
    }

    private static FrontendRenderPipeline compileVulkan(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        FrontendRenderPipeline compiled;
        try (VkNativeFrontendCompiler compiler = new VkNativeFrontendCompiler()) {
            compiled = buildVulkan(compiler, pipeline, subpass).frontend();
        }
        putVariant(pipeline, subpass, compiled);
        return compiled;
    }

    private static VkNativeFrontendCompiler.CompiledPipeline buildVulkan(VkNativeFrontendCompiler compiler,
                                                                        RenderPipeline pipeline,
                                                                        RenderPassLayout.Subpass subpass) {
        AssembledShaderSource registered = SOURCES.get(pipeline);
        AssembledShaderSource source = (id, stage) -> VkShaderTransform.toVulkan(
                NativeShaderPreprocessor.preprocess(Objects.requireNonNull(registered.getShader(id, stage)),
                        id.toString(), stage, pipeline.getShaderDefines()),
                stage == ShaderType.VERTEX ? VkShaderTransform.Stage.VERTEX : VkShaderTransform.Stage.FRAGMENT);
        try {
            return compiler.compile(pipeline, source, Map.of(), subpass);
        } catch (ProgramAvailability.Failure failure) {
            throw failure;
        } catch (BackendUnavailableException failure) {
            ProgramAvailability.Feature owner = OWNERS.get(pipeline);
            if (owner == null) throw failure;
            throw new ProgramAvailability.Failure(owner, failure);
        }
    }

    private static void register(RenderPipeline pipeline, AssembledShaderSource source,
                                 ProgramAvailability.@Nullable Feature owner) {
        SOURCES.putIfAbsent(pipeline, source);
        if (owner != null) OWNERS.putIfAbsent(pipeline, owner);
    }

    private static @Nullable FrontendRenderPipeline variant(RenderPipeline pipeline,
                                                            RenderPassLayout.Subpass subpass) {
        var variants = VARIANTS.get(pipeline);
        FrontendRenderPipeline compiled = variants == null ? null : variants.get(subpass);
        return compiled == null || compiled.isClosed() ? null : compiled;
    }

    private static FrontendRenderPipeline glVariant(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        FrontendRenderPipeline compiled = PROGRAMS.get(pipeline).frontend(pipeline.getLocation().toString(), subpass);
        putVariant(pipeline, subpass, compiled);
        return compiled;
    }

    private static void putVariant(RenderPipeline pipeline, RenderPassLayout.Subpass subpass,
                                   FrontendRenderPipeline compiled) {
        VARIANTS.computeIfAbsent(pipeline, _ -> new HashMap<>()).put(subpass, compiled);
        RenderSystem.currentPipelineCache.insert(new PipelineCache.Key(pipeline, subpass), compiled);
    }

    // GL wrappers share one backend: closing any closes all.
    private static void dropVariants(RenderPipeline pipeline) {
        var variants = VARIANTS.remove(pipeline);
        if (variants == null) return;
        for (var variant : variants.entrySet()) {
            if (RenderSystem.currentPipelineCache != null) {
                RenderSystem.currentPipelineCache.cache.remove(new PipelineCache.Key(pipeline, variant.getKey()),
                        variant.getValue());
            }
            variant.getValue().close();
        }
    }

    private static String[] attributes(RenderPipeline pipeline) {
        List<String> names = new ArrayList<>();
        String previous = null;
        for (var binding : pipeline.getVertexFormatBindings()) {
            if (binding == null) continue;
            for (var element : binding.getElements()) {
                String name = element.name();
                names.add(name.equals(previous) ? null : name);
                previous = name;
            }
        }
        return names.toArray(String[]::new);
    }

    private static GlNativeProgramPool.@Nullable Key nativeKey(RenderPipeline pipeline, int[] types, String[] sources,
                                                               String[] attributes,
                                                               ProgramAvailability.@Nullable Feature owner) {
        if (pipeline instanceof GlPipelineProgram) return null;
        return GlNativeProgramPool.key(types, sources, attributes,
                BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts()), List.of(), owner);
    }

    private static final class ProgramLease extends GlProgram {
        private final GlNativeProgramPool.Entry entry;
        private boolean closed;

        private ProgramLease(GlNativeProgramPool.Entry entry, String label) {
            super(entry.handle(), label);
            this.entry = entry;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            uniforms.values().forEach(uniform -> {
                if (uniform != null) uniform.close();
            });
            entry.release();
        }
    }

    private static void publish(RenderPipeline pipeline, AssembledShaderSource source,
                                GlNativeProgramPool.Entry entry, NativeSpirv.@Nullable GlStages spirv) {
        publish(pipeline, source, new ProgramLease(entry, pipeline.getLocation().toString()), spirv);
    }

    private static void publish(RenderPipeline pipeline, AssembledShaderSource source, int handle,
                                NativeSpirv.@Nullable GlStages spirv) {
        GlProgram program = pipeline instanceof GlPipelineProgram custom ? custom.createGlProgram(handle)
                : new GlProgram(handle, pipeline.getLocation().toString());
        publish(pipeline, source, program, spirv);
    }

    /**
     * {@code spirv}: the recompiled stages of a native program, null for a directly compiled one.
     */
    private static void publish(RenderPipeline pipeline, AssembledShaderSource source, GlProgram program,
                                NativeSpirv.@Nullable GlStages spirv) {
        Map<String, Uniform> named = new HashMap<>();
        List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms;
        CompiledRenderPipeline.CreateInfo createInfo;
        if (spirv == null) {
            uniforms = declaredUniforms(pipeline);
            setupUniforms(program, uniforms, named, CompiledRenderPipeline.CreateInfo.Uniform::name);
            createInfo = createInfo(pipeline, uniforms, directVertexInputs(pipeline, program));
        } else {
            uniforms = spirv.uniforms();
            setupUniforms(program, uniforms, named, NativeSpirv.GlStages::uniformName);
            createInfo = createInfo(pipeline, uniforms, new VertexInputs(spirv.vertexBuffers(), spirv.attributes()));
        }
        GlDevice device = (GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend;
        VertexArray vertexArray = VertexArray.createSource(GL.getCapabilities(), new HashSet<>())
                                             .apply(program, createInfo);
        IntList vertexSlots = new IntArrayList(createInfo.vertexBuffers().size());
        for (var buffer : createInfo.vertexBuffers()) vertexSlots.add(buffer.bufferSlot());
        Object2IntOpenHashMap<String> indices = new Object2IntOpenHashMap<>();
        for (var uniform : uniforms) indices.put(uniform.name(), uniform.binding());
        GlBuild previous = PROGRAMS.put(pipeline, new GlBuild(new GlRenderPipeline(device, createInfo, program,
                vertexArray), IntLists.unmodifiable(vertexSlots), Object2IntMaps.unmodifiable(indices),
                List.copyOf(uniforms), named, createInfo.colorTargetStates(),
                pipeline.getDepthStencilState() != null, pipeline.pushConstantSize(), spirv));
        if (previous != null) {
            dropVariants(pipeline);
            previous.backend().close();
        }
        SOURCES.put(pipeline, source);
        publishDerivations(pipeline);
    }

    /**
     * The pipeline compiled for {@code subpass}: registered pipelines build on demand (GL synchronously relinks a
     * program a pipeline-cache clear closed), others resolve through Mojang's pipeline cache.
     */
    public static CompiledRenderPipeline get(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        FrontendRenderPipeline cached = variant(pipeline, subpass);
        if (cached != null) return cached;
        AssembledShaderSource source = SOURCES.get(pipeline);
        if (source == null) return RenderSystem.getCompiledPipeline(pipeline, subpass);
        return compile(pipeline, source, subpass);
    }

    /**
     * {@link #get} for the pass's active subpass; render thread.
     */
    public static CompiledRenderPipeline getForPass(RenderPipeline pipeline, RenderPass pass) {
        return get(pipeline, pass.activeSubpass());
    }

    /**
     * GL: a published pipeline's subpass-independent draw state, for raw draws outside the frontend.
     */
    public static GlRenderPipeline glPipeline(RenderPipeline pipeline) {
        // Vanilla can clear its pipeline cache without a full resource reload.
        if (!ready(pipeline)) precompile(pipeline, SOURCES.get(pipeline));
        return PROGRAMS.get(pipeline).backend();
    }

    /**
     * GL: the linked program's uniforms by declared name.
     */
    public static Map<String, Uniform> uniforms(RenderPipeline pipeline) {
        return Objects.requireNonNull(PROGRAMS.get(pipeline), "Native pipeline has not been compiled: " + pipeline)
                      .named();
    }

    /**
     * Destroys every published GL program; each relinks at its next use.
     */
    public static void clearCache() {
        RenderSystem.currentPipelineCache.clear();
        // 26.4: GL programs reach Mojang's cache only through the subpass wrappers drawn so far.
        PROGRAMS.values().forEach(program -> program.backend().close());
    }

    public static void reset() {
        // Worker builds may target the native passes reset below.
        VkAsyncBuilds.join();
        PENDING.values().forEach(GlAsyncCompiler.Pending::cancel);
        PENDING.clear();
        RELEASED.clear();
        DERIVATIONS.clear();
        DERIVED_BASES.clear();
        new ArrayList<>(VARIANTS.keySet()).forEach(RenderPipelineCompiler::dropVariants);
        PROGRAMS.values().forEach(program -> program.backend().close());
        PROGRAMS.clear();
        // Native declarations outlive the reload (precompileNative).
        SOURCES.values().removeIf(source -> source != NATIVE_SOURCE);
        OWNERS.clear();
        VkNativeFrontendCompiler.reset();
        VkNativeOitPipelines.reset();
        NativeOitPipelines.reset();
        NativeIncludes.reset();
        NativeOitWarmup.invalidate();
    }

    private static void requireSupportedPipeline(RenderPipeline pipeline) {
        if (pipeline.pushConstantSize() != 0 && !(pipeline instanceof GlPipelineProgram custom && custom.supportsGlPushConstants())) {
            throw new UnsupportedOperationException("Native GL engine pipelines do not support push constants: "
                    + pipeline);
        }
    }

    // Bindings follow declaration order, as in the frontend's uniform indices.
    private static List<CompiledRenderPipeline.CreateInfo.Uniform> declaredUniforms(RenderPipeline pipeline) {
        var descriptions = BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts());
        List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms = new ArrayList<>(descriptions.size());
        for (int binding = 0; binding < descriptions.size(); binding++) {
            var description = descriptions.get(binding);
            // Vanilla's reflection reports 0 for undecorated descriptors.
            int inputAttachment = description.type() == UniformType.INPUT_ATTACHMENT
                    ? DepthBinOit.inputAttachmentIndex(description.name()) : 0;
            uniforms.add(new CompiledRenderPipeline.CreateInfo.Uniform(description.name(), inputAttachment, binding,
                    description.type(), description.gpuFormat()));
        }
        return uniforms;
    }

    // As Renderpearl's GlProgram assigns them: blocks and sampler units in binding order after the push constants.
    private static void setupUniforms(GlProgram program, List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms,
                                      Map<String, Uniform> named,
                                      Function<CompiledRenderPipeline.CreateInfo.Uniform, String> glNames) {
        int handle = program.getProgramId();
        GlStateTracker.useProgram(handle);
        int nextUbo = program.pushConstant() == null ? 0 : 1;
        int nextSampler = 0;
        int maxBinding = 0;
        for (var description : uniforms) {
            String name = glNames.apply(description);
            Uniform uniform = switch (description.type()) {
                case UNIFORM_BUFFER -> {
                    int block = GL31C.glGetUniformBlockIndex(handle, name);
                    if (block == GL31C.GL_INVALID_INDEX) yield null;
                    GL31C.glUniformBlockBinding(handle, block, nextUbo);
                    yield new Uniform.Ubo(nextUbo++);
                }
                case TEXEL_BUFFER -> {
                    int location = GL20C.glGetUniformLocation(handle, name);
                    if (location < 0) yield null;
                    GL20C.glUniform1i(location, nextSampler);
                    yield new Uniform.Utb(GlStates.STATE, nextSampler++, description.gpuFormat());
                }
                case COMBINED_IMAGE_SAMPLER, INPUT_ATTACHMENT -> {
                    int location = GL20C.glGetUniformLocation(handle, name);
                    if (location < 0) yield null;
                    GL20C.glUniform1i(location, nextSampler);
                    int sampler = nextSampler++;
                    yield description.type() == UniformType.COMBINED_IMAGE_SAMPLER ? new Uniform.Sampler(sampler)
                            : new Uniform.InputAttachment(sampler);
                }
            };
            program.uniforms.put(description.binding(), uniform);
            if (uniform != null) named.put(description.name(), uniform);
            maxBinding = Math.max(maxBinding, description.binding());
        }
        program.maxUniformBinding = maxBinding;
        GlStateTracker.useProgram(0);
        if (nextSampler > TEXTURE_UNITS) {
            throw new IllegalStateException(program + " binds " + nextSampler + " texture units, over the "
                    + TEXTURE_UNITS + " GL frontend pipelines may use: " + uniforms.stream()
                    .filter(uniform -> uniform.type() != UniformType.UNIFORM_BUFFER).map(uniform -> uniform.name())
                    .toList());
        }
    }

    private record VertexInputs(List<CompiledRenderPipeline.CreateInfo.VertexBuffer> buffers,
                                List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes) {
    }

    private static VertexInputs directVertexInputs(RenderPipeline pipeline, GlProgram program) {
        List<CompiledRenderPipeline.CreateInfo.VertexBuffer> buffers = new ArrayList<>();
        List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes = new ArrayList<>();
        List<VertexFormat> formats = pipeline.getVertexFormatBindings();
        for (int slot = 0; slot < formats.size(); slot++) {
            VertexFormat format = formats.get(slot);
            if (format == null) continue;
            buffers.add(new CompiledRenderPipeline.CreateInfo.VertexBuffer(slot, format.getVertexSize(),
                    format.getStepRate()));
            String previousName = null;
            int previousLocation = -1;
            for (var element : format.getElements()) {
                String name = element.name();
                // An optimized-out matrix has no active columns; -1 must never advance into location zero.
                int location = name.equals(previousName) ? (previousLocation >= 0 ? previousLocation + 1 : -1)
                        : GL20C.glGetAttribLocation(program.getProgramId(), name);
                if (location >= 0) attributes.add(new CompiledRenderPipeline.CreateInfo.AttribBinding(slot,
                        location, element.offset(), element.format()));
                previousName = name;
                previousLocation = location;
            }
        }
        return new VertexInputs(buffers, attributes);
    }

    private static CompiledRenderPipeline.CreateInfo createInfo(RenderPipeline pipeline,
            List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms, VertexInputs inputs) {
        // 26.4: GL draw state does not depend on the subpass; each frontend wrapper carries its own.
        return new CompiledRenderPipeline.CreateInfo(pipeline.getLocation().toString(), List.of(), inputs.buffers(),
                inputs.attributes(), uniforms, pipeline.pushConstantSize(), pipeline.getDepthStencilState(),
                pipeline.getPolygonMode(), pipeline.isCull(), pipeline.getColorTargetStates(),
                pipeline.getPrimitiveTopology(), null);
    }

    private static String nativeShader(Identifier id, ShaderType type) {
        Compilation compilation = new Compilation();
        compilation.version(ShaderAssembly.glslVersion());
        compilation.appendComponent(new ShaderAssembly.RawSource(id.toString(), NativeOitProducers.readShader(id, type)));
        return compilation.assembledSource();
    }

    private record GlBuild(GlRenderPipeline backend, IntList vertexSlots, Object2IntMap<String> uniformIndices,
                           List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms, Map<String, Uniform> named,
                           List<@Nullable ColorTargetState> colorTargets, boolean wantsDepthTexture,
                           int pushConstantSize, NativeSpirv.@Nullable GlStages spirv) {
        FrontendRenderPipeline frontend(String name, RenderPassLayout.Subpass subpass) {
            return new FrontendRenderPipeline(name, backend, vertexSlots, uniformIndices, uniforms, colorTargets,
                    wantsDepthTexture, pushConstantSize, subpass);
        }
    }

    private record PendingVulkanPipeline(RenderPipeline pipeline, RenderPassLayout.Subpass subpass,
                                         VkNativeFrontendCompiler.CompiledPipeline compiled) {
    }
}
