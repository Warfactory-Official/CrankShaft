package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.CutoutShader;
import dev.engine_room.flywheel.api.material.FogShader;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.BackendConfig;
import net.minecraft.client.Minecraft;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.backend.TerrainMode;
import dev.engine_room.flywheel.backend.MaterialShaderIndices;
import dev.engine_room.flywheel.backend.engine.BerFamily;
import dev.engine_room.flywheel.backend.engine.CrumblingPipelines;
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.engine.indirect.GlSortedLayer;
import dev.engine_room.flywheel.backend.engine.indirect.IndirectPipeline;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.indirect.MeshVisualDrawManager;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.OitPipelines;
import dev.engine_room.flywheel.backend.engine.indirect.SortedLayer;
import dev.engine_room.flywheel.backend.engine.indirect.VkSortedLayer;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#endif
#if MC < 26.4
import dev.engine_room.flywheel.backend.engine.indirect.FabulousOitPipelines;
#endif
import dev.engine_room.flywheel.backend.engine.instancing.InstancingPipeline;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkPipelineCaches;
import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import dev.engine_room.flywheel.lib.material.CutoutShaders;
import dev.engine_room.flywheel.lib.material.FogShaders;
import dev.engine_room.flywheel.lib.material.Materials;
import dev.engine_room.flywheel.lib.material.ShaderVariant;
import dev.engine_room.flywheel.lib.util.RendererReloadCache;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import com.mojang.blaze3d.systems.RenderSystem;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Render-thread warmup after resource apply, downstream model initialization and device-cache clear.
 */
public final class ShaderWarmup {
    private static volatile boolean initialized;
    private static boolean reloading;
    private static int fallingBack;
    private static boolean engaging;
    private static Consumer<Runnable> recovery;
    private static final List<Runnable> HOOKS = new ArrayList<>();
    private static final List<Runnable> GUEST_HOOKS = new ArrayList<>();
    private static Set<ShaderVariant> seededVariants = Set.of();
    private static @Nullable Settings warmedSettings;
    // Each skipped material and instance type classified once per seeding. Render thread.
    private static final Map<Material, Map<InstanceType<?>, Skip>> SKIPS = new IdentityHashMap<>();
    private static Set<InstanceType<?>> seededTypes = Set.of();
    #if MC >= 26.3
    private static final List<Runnable> NATIVE_RESOURCES = new ArrayList<>();
    #endif

    private static final List<InstanceType<?>> WARM_TYPES = List.of(InstanceTypes.TRANSFORMED, InstanceTypes.POSED,
            InstanceTypes.ORIENTED, InstanceTypes.CLIP_TRANSFORMED, InstanceTypes.UV_TRANSFORMED,
            InstanceTypes.BILLBOARD, InstanceTypes.GLYPH, InstanceTypes.LEASH, InstanceTypes.SHADOW);

    private ShaderWarmup() {
    }

    /**
     * Backend-init registration; render-thread hook after common warmup, retaining reload setup in on-demand mode.
     */
    public static void register(Runnable hook) {
        HOOKS.add(hook);
    }

    /**
     * Backend-init registration; prepares a guest backend selected under a shader pack outside resource loading.
     */
    public static void registerGuest(Runnable hook) {
        GUEST_HOOKS.add(hook);
    }

    #if MC >= 26.3
    /**
     * Client-init registration, pre-resource-load; declares device resources in the render-thread loading batch.
     */
    public static void registerNativeResources(Runnable declarations) {
        NATIVE_RESOURCES.add(declarations);
    }

    private static void warmNativeResources() {
        for (Runnable declarations : NATIVE_RESOURCES) declarations.run();
    }
    #endif

    /**
     * Client initialization installs the loading and configuration failure policy.
     */
    public static void registerRecovery(Consumer<Runnable> handler) {
        recovery = handler;
    }

    /**
     * Configuration publication and selected-family preparation complete together on the render thread.
     */
    public static void configure(Runnable changes) {
        if (initialized && !RenderSystem.isOnRenderThread()) {
            Minecraft.getInstance().schedule(() -> configure(changes));
            return;
        }
        changes.run();
        if (initialized && BackendManager.isBackendOn() && !ShadersModHelper.isShaderPackInUse()) {
            recovery.accept(ShaderWarmup::warm);
        }
    }

    /**
     * Vanilla's shader apply, which releases every published program, or {@link FlwPrograms#reload}; engines draw
     * nothing ({@link #pending}) until the loading warm-up ({@link #reloaded}). Render thread.
     */
    public static void invalidated() {
        reloading = true;
    }

    /**
     * Resource loading's warm-up finished. Render thread.
     */
    public static void reloaded() {
        reloading = false;
    }

    /**
     * Between a resource reload's program release and its warm-up, or a draw-time fallback's engagement and its
     * warm-up, when a draw would wait for a compile. Render thread.
     */
    public static boolean pending() {
        return reloading || engaging;
    }

    /**
     * Runs a draw's backend fallback; the backend it engages warms from the client task queue, off the draw's stack,
     * and engines draw nothing until then. Render thread.
     */
    public static void fallingBack(Runnable fallback) {
        fallingBack++;
        try {
            fallback.run();
        } finally {
            fallingBack--;
        }
    }

    /**
     * A backend selected outside resource loading, warmed before its first draw; under a shader pack, through the
     * {@link #registerGuest} warm-ups. A reload in progress warms its own selection. Render thread.
     */
    public static void engaged() {
        if (!initialized || reloading || !BackendManager.isBackendOn()) return;
        if (fallingBack == 0) warmEngaged();
        else schedule(ShaderWarmup::warmEngaged);
    }

    /**
     * A configuration change a draw makes: published now, warmed from the client task queue, off the draw's stack;
     * engines draw nothing until then. Render thread.
     */
    public static void configureDeferred(Runnable changes) {
        changes.run();
        if (initialized && !reloading && BackendManager.isBackendOn() && !ShadersModHelper.isShaderPackInUse()) {
            schedule(() -> recovery.accept(ShaderWarmup::warm));
        }
    }

    private static void schedule(Runnable warm) {
        engaging = true;
        Minecraft.getInstance().schedule(() -> {
            try {
                if (!reloading && BackendManager.isBackendOn()) warm.run();
            } finally {
                engaging = false;
            }
        });
    }

    /**
     * Whether a setting the warm-ups key on, or the program set, changed since the last warm-up; the level-renderer
     * reload applying it then warms through {@link #engaged()}. Render thread.
     */
    public static boolean settingsChanged() {
        return !Settings.current().equals(warmedSettings);
    }

    // programs: compared by identity; a feature rejection replaces the Vulkan program set.
    private record Settings(TerrainMode terrain, LightSmoothness smoothness, @Nullable Object programs) {
        static Settings current() {
            return new Settings(BackendConfig.INSTANCE.terrainMode(), BackendConfig.INSTANCE.lightSmoothness(),
                    VkContext.isVulkanHost() ? VkPrograms.get() : IndirectPrograms.get());
        }
    }

    private static void warmEngaged() {
        recovery.accept(ShadersModHelper.isShaderPackInUse() ? ShaderWarmup::warmGuests : ShaderWarmup::warm);
    }

    private static void warmGuests() {
        warmedSettings = Settings.current();
        for (Runnable hook : GUEST_HOOKS) hook.run();
        if (BackendConfig.INSTANCE.shaderCompilation() != ShaderCompilationMode.ON_DEMAND) {
            warmGlMeshTerrain();
            warmGlCompute();
        }
    }

    /**
     * Terrain overlay registrations changed: builds the variants the next draws request, unless a reload or a
     * scheduled warm-up still covers them. Render thread: from the client task queue, at a frame's start, or between
     * a frame's draws after a removal.
     */
    public static void overlaysChanged() {
        if (!overlayWarmDue()) return;
        if (BackendManager.isBackendOn()) warmEngaged();
        else warmNativeOverlays();
    }

    /**
     * Sodium replaced its chunk renderer, whose pipelines take overlays natively. Render thread.
     */
    public static void overlayBasesChanged() {
        if (overlayWarmDue()) warmNativeOverlays();
    }

    private static boolean overlayWarmDue() {
        return initialized && !reloading && !engaging
                && BackendConfig.INSTANCE.shaderCompilation() != ShaderCompilationMode.ON_DEMAND
                && !TerrainOverlayPipelines.warmSources().isEmpty();
    }

    // Vanilla or Sodium terrain takes overlays with the backend off too.
    private static void warmNativeOverlays() {
        if (TerrainOverlayPipelines.warmSources().isEmpty()) return;
        #if MC >= 26.3
        RenderPipelineCompiler.warm(TerrainOverlayPipelines::warmNative);
        #else
        // 26.2: the Vulkan device compiles each declaration at once.
        if (VkContext.isVulkanHost()) TerrainOverlayPipelines.warmNative();
        else RenderPipelineCompiler.warm(TerrainOverlayPipelines::warmNative);
        #endif
    }

    public static void warm() {
        initialized = true;
        warmedSettings = Settings.current();
        long start = System.nanoTime();
        #if MC < 26.3
        MojImportPreprocessor.clearImportContents();
        #endif
        int sourceHits = GeneratedSourceCache.hits;
        int sourceMisses = GeneratedSourceCache.misses;
        seedRegistrations();
        if (BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) {
            #if MC >= 26.3
            RenderPipelineCompiler.warm(ShaderWarmup::warmNativeResources);
            #endif
            // Pack hooks also reset resource ownership; hooks honor the mode before speculative compilation.
            for (Runnable hook : HOOKS) hook.run();
            #if MC >= 26.3
            NativeOitWarmup.loadingComplete();
            #endif
            FlwPrograms.LOGGER.info("Shader warm-up mode: on_demand");
            return;
        }
        if (!BackendManager.isBackendOn()) {
            #if MC >= 26.3
            RenderPipelineCompiler.warm(() -> {
                warmNativeResources();
                TerrainOverlayPipelines.warmNative();
            });
            NativeOitWarmup.loadingComplete();
            #else
            warmNativeOverlays();
            #endif
            return;
        }
        if (VkContext.isVulkanHost()) {
            VkAsyncBuilds.warm(ShaderWarmup::warmVk);
        } else if (!ShadersModHelper.isShaderPackInUse()) {
            if (IndirectPrograms.allLoaded()) RenderPipelineCompiler.warm(ShaderWarmup::warmGl);
            else if (BackendManager.currentBackend() == Backends.INSTANCING)
                RenderPipelineCompiler.warm(ShaderWarmup::warmInstancing);
        } else {
            warmGlMeshTerrain();
            warmGlCompute();
        }
        requestSortedBlocks();
        for (Runnable hook : HOOKS) hook.run();
        if (VkContext.isVulkanHost()) VkPipelineCaches.save();
        #if MC >= 26.3
        NativeOitWarmup.loadingComplete();
        #endif
        FlwPrograms.LOGGER.info(
                "pipeline warm-up took {}ms ({} types, {} shader variants, {} cached / {} generated sources)",
                (System.nanoTime() - start) / 1_000_000, InstanceTypeIds.count(), warmMaterials().size(),
                GeneratedSourceCache.hits - sourceHits, GeneratedSourceCache.misses - sourceMisses);
    }

    /**
     * Render thread; precedes generation-keyed compilation.
     */
    public static void seedRegistrations() {
        for (InstanceType<?> type : WARM_TYPES) {
            InstanceTypeIds.id(type);
        }
        for (CutoutShader cutout : libStatics(CutoutShaders.class, CutoutShader.class)) {
            MaterialShaderIndices.cutoutIndex(cutout);
        }
        for (FogShader fog : libStatics(FogShaders.class, FogShader.class)) {
            MaterialShaderIndices.fogIndex(fog);
        }
        List<InstanceType<?>> types = ShaderWarmupRegistry.types();
        for (InstanceType<?> type : types) {
            InstanceTypeIds.id(type);
        }
        Set<ShaderVariant> variants = new TreeSet<>(ShaderVariant.ORDER);
        for (Material material : warmMaterials()) {
            MaterialShaderIndices.cutoutIndex(material.cutout());
            MaterialShaderIndices.fogIndex(material.fog());
            variants.add(ShaderVariant.of(material));
        }
        Set<InstanceType<?>> warmTypes = new HashSet<>(WARM_TYPES);
        warmTypes.addAll(types);
        seededVariants = variants;
        seededTypes = warmTypes;
        SKIPS.clear();
    }

    /**
     * A draw skipped because no published program covers it yet: a {@link ShaderWarmupRegistry#misses} miss when its
     * variant or instance type was not seeded, else a {@link ShaderWarmupRegistry#skips} skip. Render thread; skip
     * branches only.
     */
    public static void skipped(Material material, InstanceType<?> type) {
        Map<InstanceType<?>, Skip> byType = SKIPS.get(material);
        if (byType == null) SKIPS.put(material, byType = new IdentityHashMap<>());
        Skip skip = byType.get(type);
        if (skip == null) byType.put(type, skip = Skip.of(material, type));
        if (skip.unregistered() == null) {
            ShaderWarmupRegistry.recordSkip();
        } else if (ShaderWarmupRegistry.recordMiss(skip.variant())) {
            FlwPrograms.LOGGER.warn("Draws skipped until their program builds: {} (instance type {}): {} not "
                            + "registered in ShaderWarmupRegistry before the last shader warm-up", skip.variant(),
                    type.vertexShader(), skip.unregistered());
        }
    }

    // unregistered: what the seeding lacked, null for a registered variant and type.
    private record Skip(ShaderVariant variant, @Nullable String unregistered) {
        static Skip of(Material material, InstanceType<?> type) {
            ShaderVariant variant = ShaderVariant.of(material);
            boolean variantSeeded = seededVariants.contains(variant);
            boolean typeSeeded = seededTypes.contains(type);
            return new Skip(variant, variantSeeded && typeSeeded ? null : variantSeeded ? "instance type"
                    : typeSeeded ? "shader variant" : "shader variant and instance type");
        }
    }

    #if MC >= 26.3
    /**
     * Material declarations for native pass preparation at loading/configuration boundaries; render thread only.
     */
    public static List<Material> nativeWarmMaterials() {
        return warmMaterials();
    }
    #endif

    private static List<Material> warmMaterials() {
        libStatics(Materials.class, Material.class);
        return ShaderWarmupRegistry.materials();
    }

    private static void warmInstancing() {
        warmInstancing(true);
    }

    private static void warmInstancing(boolean portableCoverage) {
        #if MC >= 26.3
        if (portableCoverage) warmNativeResources();
        #endif
        if (portableCoverage) TerrainOverlayPipelines.warmNative();
        List<OitInsertMode> insertModes = insertModes();
        if (portableCoverage) {
            if (insertModes.isEmpty()) {
                #if MC < 26.4
                warmWaveletFullscreen();
                #endif
                warmWaveletReplays(SodiumClassLoadCheck.PRESENT);
            } else {
                warmInsertReplays(insertModes, SodiumClassLoadCheck.PRESENT);
            }
        }
        #if MC >= 26.3
        if (portableCoverage) NativeOitWarmup.declareSelected();
        #endif
        List<Material> materials = warmMaterials();
        List<InstanceType<?>> types = HeapSupport.drawn(ShaderWarmupRegistry.types(), false);
        for (InstanceType<?> type : types) {
            CrumblingPipelines.pipeline(Materials.CRUMBLING, type, false);
        }
        for (InstanceType<?> type : types) {
            for (Material material : materials) {
                for (int embedding = 0; embedding < 2; embedding++) {
                    boolean embedded = embedding != 0;
                    if (OitTransparency.orderIndependent(material)) {
                        if (insertModes.isEmpty()) {
                            OitPipelines.producer(material, type, OitMode.EVALUATE, embedded, true);
                        }
                        for (OitInsertMode mode : insertModes) {
                            RenderPipelineCompiler.feature(ProgramAvailability.insert(mode),
                                    () -> OitPipelines.instancedMlab(material, type, mode, embedded, true));
                        }
                    } else {
                        InstancingPipeline.pipelineFor(material, type, embedded, true);
                    }
                }
            }
        }
    }

    private static <T> List<T> libStatics(Class<?> holder, Class<T> type) {
        List<T> out = new ArrayList<>();
        try {
            for (Field field : holder.getFields()) {
                if (Modifier.isStatic(field.getModifiers()) && type.isAssignableFrom(field.getType())) {
                    out.add(type.cast(field.get(null)));
                }
            }
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    // 26.4: vanilla composites depth bins; it precompiles its cull and composite pipelines for its OIT subpasses.
    #if MC < 26.4
    private static void warmWaveletFullscreen() {
        OitPipelines.composite(false);
        OitPipelines.composite(true);
        OitPipelines.emission();
        OitPipelines.oitDepth();
        if (OitFramebuffer.SPLIT_INSTANCE_BOUNDS) OitPipelines.boundsMerge();
    }
    #endif

    private static void warmWaveletReplays(boolean sodium) {
        #if MC >= 26.4
        // 26.4: vanilla's translucent chunks replay through vanilla's own OIT pipelines.
        ChunkReplayData.warmDepthBins();
        DepthBinOit.precompileComposite();
        #endif
        for (OitMode mode : OitMode.PRODUCERS) {
            #if MC < 26.4
            OitPipelines.warmChunkProducers(mode);
            FabulousOitPipelines.layerProducer(mode);
            #endif
            for (BerFamily family : BerFamily.VALUES) OitPipelines.berProducer(family, mode);
            #if MC < 26.3
            FabulousOitPipelines.weatherProducer(mode);
            #endif
            if (sodium) OitPipelines.warmSodiumChunkProducers(mode);
        }
    }

    private static List<OitInsertMode> insertModes() {
        OitInsertMode mode = OitConfig.resolveInsertMode();
        return mode == null ? List.of() : List.of(mode);
    }

    private static void warmInsertReplays(List<OitInsertMode> insertModes, boolean sodium) {
        for (OitInsertMode mode : insertModes) {
            RenderPipelineCompiler.feature(ProgramAvailability.insert(mode), () -> {
                OitPipelines.mlabNearestDepth();
                OitPipelines.mlabResolve(mode, false);
                OitPipelines.mlabResolve(mode, true);
                #if MC >= 26.4
                ChunkReplayData.warmInsert(mode);
                #else
                OitPipelines.warmChunkMlab(mode);
                #endif
                for (BerFamily family : BerFamily.VALUES) OitPipelines.berMlab(family, mode);
                #if MC < 26.3
                FabulousOitPipelines.weatherMlab(mode);
                #else
                OitPipelines.skyMlab(mode);
                #endif
                if (sodium) OitPipelines.warmSodiumChunkMlab(mode);
            });
        }
    }

    private static int embeddingCount(Material material) {
        return RenderPassShaders.readsEmbedded(material) ? 2 : 1;
    }

    private static void warmGl() {
        #if MC >= 26.3
        warmNativeResources();
        #endif
        TerrainOverlayPipelines.warmNative();
        boolean sodium = SodiumClassLoadCheck.PRESENT;
        List<OitInsertMode> insertModes = insertModes();
        if (insertModes.isEmpty()) {
            #if MC < 26.4
            warmWaveletFullscreen();
            #endif
            warmWaveletReplays(sodium);
            #if MC < 26.4
            if (SortedLayer.used()) OitPipelines.behindReady(true, sodium, true);
            #endif
        } else {
            warmInsertReplays(insertModes, sodium);
        }
        if (sodium && GlCompat.SUPPORTS_TERRAIN) {
            RenderPipelineCompiler.feature(ProgramAvailability.Feature.OPAQUE_TERRAIN,
                    TerrainOverlayPipelines::warmTerrain);
        }

        if (BackendManager.currentBackend() == Backends.INSTANCING) {
            warmInstancing(false);
            #if MC >= 26.3
            NativeOitWarmup.declareSelected();
            #endif
            return;
        }
        IndirectPrograms programs = IndirectPrograms.get();
        programs.warmCulling();
        programs.getOrderProgram();
        warmGlCompute();
        List<Material> materials = warmMaterials();
        for (Material material : materials) {
            int count = embeddingCount(material);
            for (int embedding = 0; embedding < count; embedding++) {
                boolean embedded = embedding != 0;
                if (OitTransparency.orderIndependent(material)) {
                    if (insertModes.isEmpty()) {
                        OitPipelines.uberProducer(material, OitMode.EVALUATE, embedded, true);
                    }
                    for (OitInsertMode mode : insertModes) {
                        RenderPipelineCompiler.feature(ProgramAvailability.insert(mode),
                                () -> OitPipelines.uberMlab(material, mode, embedded, true));
                    }
                } else {
                    IndirectPipeline.uberPipelineFor(material, embedded, true);
                }
            }
        }
        // Crumbling programs vary by instance type alone; any type's instances may crumble.
        for (InstanceType<?> type : HeapSupport.drawn(InstanceTypeIds.snapshot().types(), HeapSupport.GL_INDIRECT)) {
            CrumblingPipelines.pipeline(Materials.CRUMBLING, type, true);
        }
        if (GlCompat.SUPPORTS_TERRAIN_MESH
                && Backends.GL_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(BackendManager.currentBackend()))) {
            // Mesh tiers draw every instance type through their own programs.
            MeshVisualDrawManager.warmUp(HeapSupport.drawn(InstanceTypeIds.snapshot().types(), HeapSupport.GL_MESH),
                    materials, insertModes.isEmpty());
        }
        warmGlMeshTerrain();
        #if MC >= 26.3
        NativeOitWarmup.declareSelected();
        #endif
    }

    private static void warmGlMeshTerrain() {
        IndirectPrograms programs = IndirectPrograms.get();
        GlMeshTerrainPrograms meshTerrain = programs == null ? null : programs.meshTerrain();
        if (meshTerrain != null) RenderPipelineCompiler.feature(ProgramAvailability.Feature.MESH, meshTerrain::warm);
    }

    // In the background: until these are built, blocks are inserted.
    private static void requestSortedBlocks() {
        var blocks = ShaderWarmupRegistry.sortedBlocks();
        if (blocks.isEmpty() || !ProgramAvailability.allows(ProgramAvailability.Feature.SORTED_BLOCKS)) return;
        Backend backend = BackendManager.currentBackend();
        OitInsertMode mode = OitConfig.resolveInsertMode();
        int layers = 0;
        #if MC < 26.3
        if (BackendConfig.INSTANCE.terrainMode().compositesTranslucent()
                && Minecraft.getInstance().options.improvedTransparency().get()) layers = SortedLayer.LAYERS;
        #endif
        #if MC >= 26.4
        // Depth bins insert the blocks.
        if (mode == null) return;
        #endif
        if (backend == Backends.INDIRECT) {
            for (var block : blocks) GlSortedLayer.request(IndirectPrograms.get(), block, mode, layers);
        } else if (backend == Backends.VK_INDIRECT) {
            #if MC < 26.4
            if (mode == null) mode = OitInsertMode.ABUFFER;
            if (!OitConfig.supportsInsertMode(mode)) return;
            #endif
            for (var block : blocks) VkSortedLayer.request(VkPrograms.get(), block, mode, layers);
        }
    }

    private static void warmGlCompute() {
        IndirectPrograms programs = IndirectPrograms.get();
        if (programs != null && HeapSupport.GL_INDIRECT) programs.compute().warm();
    }

    private static void warmVk() {
        VkPrograms programs = VkPrograms.get();
        if (programs == null) return;
        int colorFormat = VkContext.mainColorFormat();
        boolean localRead = programs.localRead();
        List<OitInsertMode> insertModes = insertModes();
        #if MC < 26.4
        // Sorted blocks blend in an A-buffer where the wavelets would run.
        boolean blockInserts = SortedLayer.used() && insertModes.isEmpty()
                && OitConfig.supportsInsertMode(OitInsertMode.ABUFFER);
        #endif
        LightSmoothness smoothness = BackendConfig.INSTANCE.lightSmoothness();
        List<Material> materials = warmMaterials();
        List<InstanceType<?>> types = HeapSupport.drawn(InstanceTypeIds.snapshot().types(), programs.heap());
        List<InstanceType<?>> meshTypes = HeapSupport.drawn(types, programs.meshHeap());
        Map<Material, Integer> embeddings = new IdentityHashMap<>();
        for (Material material : materials) embeddings.put(material, embeddingCount(material));
        VkOitPipelines oit = programs.oit();
        VkUberPipelines uber = programs.uber();
        List<Runnable> jobs = new ArrayList<>();
        if (programs.heap()) jobs.addAll(programs.compute().warmJobs());
        jobs.add(() -> {
            if (programs.scatterUploads()) {
                programs.scatterPipeline();
            }
            if (programs.instanceRoute() == VkPrograms.InstanceRoute.INDIRECT) {
                programs.cullPipelines();
                programs.applyPipeline();
                programs.orderPipeline();
            }
            if (programs.hiZRoute() != VkPrograms.HiZRoute.NONE) {
                programs.downsampleFirstPipeline();
                programs.downsampleSecondPipeline();
            }
        });
        #if MC >= 26.3
        RenderPipelineCompiler.warm(() -> {
            warmNativeResources();
            TerrainOverlayPipelines.warmNative();
            #if MC >= 26.4
            // 26.4: vanilla's translucent chunks replay through vanilla's OIT pipelines, adapted for insert.
            if (insertModes.isEmpty()) {
                ChunkReplayData.warmDepthBins();
                DepthBinOit.precompileComposite();
            }
            for (OitInsertMode mode : insertModes) ChunkReplayData.warmInsert(mode);
            #else
            if (insertModes.isEmpty() && !localRead) warmVkReplays();
            #endif
        });
        #if MC >= 26.4
        VkNativeOitPass.prepareSubpasses();
        // The engine's main color + depth passes (opaque terrain, insert nearest depth) and insert's resolve pass are
        // renderpearl passes.
        VkGraphicsPipeline.Subpass colorDepth = VkContext.subpass(NativeOitWarmup.insertSubpass(true));
        VkGraphicsPipeline.Subpass insertResolve = VkContext.subpass(NativeOitWarmup.resolveSubpass());
        #endif
        #else
        TerrainOverlayPipelines.warmNative();
        if (insertModes.isEmpty() && !localRead) {
            warmVkReplays();
        }
        #endif
        jobs.add(() -> {
            #if MC < 26.4
            if (insertModes.isEmpty()) {
                oit.compositePipeline(false).handle(colorFormat);
                oit.compositePipeline(true).handle(colorFormat);
                oit.emissionPipeline().handle(colorFormat);
                oit.oitDepthPipeline().handle(colorFormat);
                if (OitFramebuffer.SPLIT_INSTANCE_BOUNDS) {
                    oit.boundsMergePipeline(false);
                    if (localRead) oit.boundsMergePipeline(true);
                }
            }
            #endif
            for (OitInsertMode mode : insertModes) {
                VkPrograms.optional(ProgramAvailability.insert(mode),
                        () -> oit.mlabNearestDepthPipeline(mode)
                                 #if MC >= 26.4 .variant(colorDepth, null) #else .handle(colorFormat) #endif);
            }
            #if MC >= 26.4
            if (insertModes.isEmpty()) {
                for (OitMode mode : OitMode.PRODUCERS) {
                    for (BerFamily family : BerFamily.VALUES) oit.berFoldedPipeline(family, mode);
                }
            }
            #else
            if (insertModes.isEmpty() && localRead) {
                ProgramAvailability.run(ProgramAvailability.Feature.LOCAL_READ, () -> {
                    for (OitMode mode : OitMode.PRODUCERS) {
                        oit.fabulous().layerFoldedPipeline(mode);
                        #if MC < 26.3
                        oit.fabulous().weatherFoldedPipeline(mode);
                        #endif
                        for (BerFamily family : BerFamily.VALUES) oit.berFoldedPipeline(family, mode);
                        oit.chunkFoldedPipeline(mode);
                        #if MC >= 26.3
                        oit.chunkFoldedPipeline(mode, true);
                        #endif
                    }
                });
            }
            #endif
            for (OitInsertMode mode : insertModes) {
                ProgramAvailability.run(ProgramAvailability.insert(mode), () -> {
                    #if MC >= 26.4
                    oit.mlabResolvePipeline(mode, false).variant(insertResolve, null);
                    oit.mlabResolvePipeline(mode, true).variant(insertResolve, null);
                    #else
                    oit.mlabResolvePipeline(mode, false).handle(colorFormat);
                    oit.mlabResolvePipeline(mode, true).handle(colorFormat);
                    oit.chunkMlabPipeline(mode);
                    #if MC >= 26.3
                    oit.chunkMlabPipeline(mode, true);
                    #endif
                    #endif
                    for (BerFamily family : BerFamily.VALUES) oit.berMlabPipeline(family, mode);
                    #if MC < 26.3
                    oit.fabulous().weatherMlabPipeline(mode);
                    #else
                    oit.skyMlabPipeline(mode);
                    #endif
                });
            }
            #if MC < 26.4
            if (blockInserts) oit.requestInserts(OitInsertMode.ABUFFER);
            #endif
        });
        if (SodiumClassLoadCheck.PRESENT) jobs.add(() -> programs.terrain().warm(programs, colorFormat,
                #if MC >= 26.4 colorDepth, #endif insertModes));
        #if MC < 26.4
        if (SodiumClassLoadCheck.PRESENT && blockInserts) jobs.add(() -> programs.terrain().translucentVariants(
                !programs.usesGpuTranslucentTerrain(), OitMode.OFF, OitInsertMode.ABUFFER, false));
        #endif
        jobs.add(() -> {
            for (Material material : materials) {
                if (OitTransparency.orderIndependent(material)) continue;
                int count = embeddings.get(material);
                for (int embedding = 0; embedding < count; embedding++) {
                    boolean embedded = embedding != 0;
                    var selection = uber.drawPipeline(material, embedded, smoothness, colorFormat,
                            programs.depthFormat());
                    #if MC >= 26.4
                    if (selection != null) selection.pipeline().subpassHandle(colorDepth);
                    #endif
                }
            }
        });
        if (insertModes.isEmpty()) jobs.add(() -> {
            for (Material material : materials) {
                if (!OitTransparency.orderIndependent(material)) continue;
                int count = embeddings.get(material);
                for (int embedding = 0; embedding < count; embedding++) {
                    boolean embedded = embedding != 0;
                    // 26.4: every producer draws inside vanilla's OIT subpass of its mode.
                    if (OitTransparency.additive(material)) {
                        uber.oitProducerPipeline(material, embedded, smoothness, OitMode.EVALUATE,
                                #if MC >= 26.4 true #else false #endif);
                        continue;
                    }
                    for (OitMode mode : OitMode.PRODUCERS) {
                        #if MC >= 26.4
                        uber.oitProducerPipeline(material, embedded, smoothness, mode, true);
                        #else
                        if (localRead) {
                            // Split instance bounds precede the folded passes in a separate floating-point target.
                            if (mode == OitMode.DEPTH_RANGE && OitFramebuffer.SPLIT_INSTANCE_BOUNDS) {
                                uber.oitProducerPipeline(material, embedded, smoothness, mode, false);
                            }
                            ProgramAvailability.run(ProgramAvailability.Feature.LOCAL_READ,
                                    () -> uber.oitProducerPipeline(material, embedded, smoothness, mode, true));
                        } else uber.oitProducerPipeline(material, embedded, smoothness, mode, false);
                        #endif
                    }
                }
            }
        });
        jobs.add(() -> {
            for (Material material : materials) {
                if (!OitTransparency.orderIndependent(material)) continue;
                int count = embeddings.get(material);
                for (int embedding = 0; embedding < count; embedding++) {
                    boolean embedded = embedding != 0;
                    for (OitInsertMode mode : insertModes) {
                        ProgramAvailability.run(ProgramAvailability.insert(mode),
                                () -> uber.mlabProducerPipeline(mode, material, embedded, smoothness));
                    }
                }
            }
        });
        jobs.add(() -> {
            for (InstanceType<?> type : types) {
                var crumbling = uber.crumblingPipeline(type, smoothness, colorFormat, programs.depthFormat());
                #if MC >= 26.4
                if (crumbling != null) crumbling.subpassHandle(colorDepth);
                #endif
            }
        });
        boolean meshBackend = VkCaps.MESH_SHADER_NEGOTIATED
                && ProgramAvailability.allows(ProgramAvailability.Feature.MESH)
                && Backends.VK_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(BackendManager.currentBackend()));
        VkMeshTerrainPrograms meshTerrain = programs.meshTerrain();
        if (meshBackend) jobs.add(() -> ProgramAvailability.run(ProgramAvailability.Feature.MESH,
                () -> meshTerrain.warm(colorFormat, #if MC >= 26.4 colorDepth, #endif insertModes)));
        if (meshBackend) jobs.add(() -> ProgramAvailability.run(
                ProgramAvailability.Feature.MESH, () -> {
                    VkMeshVisualPipelines mesh = programs.meshVisual();
                    mesh.builderPipeline();
                    for (InstanceType<?> type : meshTypes) {
                        var crumbling = mesh.crumblingPipeline(type, colorFormat, programs.depthFormat());
                        #if MC >= 26.4
                        if (crumbling != null) crumbling.subpassHandle(colorDepth);
                        #endif
                    }
                    for (InstanceType<?> type : meshTypes) {
                        for (Material material : materials) {
                            if (!OitTransparency.orderIndependent(material)) {
                                var solid = mesh.solidPipeline(type, material, false, colorFormat,
                                        programs.depthFormat());
                                #if MC >= 26.4
                                if (solid != null) solid.pipeline().subpassHandle(colorDepth);
                                #endif
                            } else {
                                if (insertModes.isEmpty() && OitTransparency.additive(material)) {
                                    mesh.oitPipeline(type, material, false, OitMode.EVALUATE, programs.depthFormat(),
                                            #if MC >= 26.4 true #else false #endif);
                                } else if (insertModes.isEmpty()) {
                                    for (OitMode mode : OitMode.PRODUCERS) {
                                        #if MC >= 26.4
                                        mesh.oitPipeline(type, material, false, mode, programs.depthFormat(), true);
                                        #else
                                        if (localRead) {
                                            if (mode == OitMode.DEPTH_RANGE && OitFramebuffer.SPLIT_INSTANCE_BOUNDS) {
                                                mesh.oitPipeline(type, material, false, mode, programs.depthFormat(),
                                                        false);
                                            }
                                            ProgramAvailability.run(ProgramAvailability.Feature.LOCAL_READ,
                                                    () -> mesh.oitPipeline(type, material, false, mode,
                                                            programs.depthFormat(), true));
                                        } else mesh.oitPipeline(type, material, false, mode, programs.depthFormat(),
                                                false);
                                        #endif
                                    }
                                }
                                for (OitInsertMode mode : insertModes) {
                                    ProgramAvailability.run(ProgramAvailability.insert(mode),
                                            () -> mesh.mlabPipeline(type, material, false, mode,
                                                    programs.depthFormat()));
                                }
                            }
                        }
                    }
                }));
        VkCompilationTasks.run(jobs);
        #if MC >= 26.3
        NativeOitWarmup.declareSelected();
        #endif
    }

    #if MC < 26.4
    private static void warmVkReplays() {
        for (OitMode mode : OitMode.PRODUCERS) {
            OitPipelines.warmChunkProducers(mode);
            for (BerFamily family : BerFamily.VALUES) OitPipelines.berProducer(family, mode);
            FabulousOitPipelines.layerProducer(mode);
            #if MC < 26.3
            FabulousOitPipelines.weatherProducer(mode);
            #endif
        }
    }
    #endif

    public static void retry(ProgramAvailability.Feature feature) {
        RenderSystem.assertOnRenderThread();
        RendererReloadCache.onReloadLevelRenderer();
        if (VkContext.isVulkanHost()) {
            VkPrograms programs = VkPrograms.get();
            if (programs != null) VkPrograms.rejectFeature(feature);
        } else {
            RenderPipelineCompiler.clearCache();
        }
    }
}
