package dev.engine_room.flywheel.impl;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.TerrainMode;
import dev.engine_room.flywheel.backend.compile.LightSmoothness;
import dev.engine_room.flywheel.backend.compile.ShaderCompilationMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import net.minecraft.IdentifierException;
import net.minecraft.resources.Identifier;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.apache.commons.lang3.tuple.Pair;
import org.jspecify.annotations.Nullable;

public final class NeoForgeFlwConfig implements FlwConfig, BackendConfig {
    public static final NeoForgeFlwConfig INSTANCE = new NeoForgeFlwConfig();

    public final ClientConfig client;
    private final ModConfigSpec clientSpec;
    private boolean batching;
    private boolean pendingSave;

    private NeoForgeFlwConfig() {
        Pair<ClientConfig, ModConfigSpec> clientPair = new ModConfigSpec.Builder().configure(ClientConfig::new);
        client = clientPair.getLeft();
        clientSpec = clientPair.getRight();
        OitConfig.setSaver(this::saveOit);
    }

    private static @Nullable Backend parseBackend(String value) {
        if (value.equalsIgnoreCase(DEFAULT_BACKEND_STR)) {
            return BackendManager.defaultBackend();
        }
        Identifier backendId;
        try {
            backendId = Identifier.parse(value);
        } catch (IdentifierException _) {
            FlwImpl.CONFIG_LOGGER.warn("'backend' value '{}' is not a valid resource location", value);
            return null;
        }
        Backend backend = Backend.REGISTRY.get(backendId);
        if (backend == null) {
            FlwImpl.CONFIG_LOGGER.warn("Backend with ID '{}' is not registered", backendId);
            return null;
        }
        return backend;
    }

    @Override
    public Backend backend() {
        Backend backend = parseBackend(client.backend.get());
        if (backend == null) {
            client.backend.set(DEFAULT_BACKEND_STR);
            return BackendManager.defaultBackend();
        }
        return backend;
    }

    @Override
    public String backendString() {
        var value = client.backend.get();
        return value.equalsIgnoreCase(DEFAULT_BACKEND_STR) ? DEFAULT_BACKEND_STR : value;
    }

    @Override
    public boolean limitUpdates() {
        return client.limitUpdates.get();
    }

    @Override
    public int workerThreads() {
        return client.workerThreads.get();
    }

    @Override
    public int workerThreadCount() {
        int workerThreads = client.workerThreads.get();
        int processors = Runtime.getRuntime().availableProcessors();
        int workers = workerThreads <= 0 ? Math.max(1, processors + workerThreads) : Math.min(workerThreads,
                processors);
        return Math.max(1, workers);
    }

    @Override
    public boolean useCommonPool() {
        return client.useCommonPool.get();
    }

    @Override
    public boolean concurrentExtraction() {
        return client.concurrentExtraction.get();
    }

    @Override
    public BackendConfig backendConfig() {
        return this;
    }

    @Override
    public LightSmoothness lightSmoothness() {
        return client.lightSmoothness.get();
    }

    @Override
    public ShaderCompilationMode shaderCompilation() {
        return client.shaderCompilation.get();
    }

    @Override
    public TerrainMode terrainMode() {
        return TerrainModeGate.effective(client.terrainMode.get());
    }

    @Override
    public void setBackendString(String value) {
        client.backend.set(value);
        save();
    }

    @Override
    public void setLimitUpdates(boolean v) {
        client.limitUpdates.set(v);
        save();
    }

    @Override
    public void setWorkerThreads(int value) {
        client.workerThreads.set(value);
        save();
    }

    @Override
    public void setUseCommonPool(boolean value) {
        client.useCommonPool.set(value);
        save();
    }

    @Override
    public void setConcurrentExtraction(boolean value) {
        client.concurrentExtraction.set(value);
        save();
    }

    @Override
    public void setLightSmoothness(LightSmoothness v) {
        ShaderWarmup.configure(() -> {
            client.lightSmoothness.set(v);
            save();
        });
    }

    @Override
    public void setTerrainMode(TerrainMode v) {
        ShaderWarmup.configure(() -> {
            client.terrainMode.set(v);
            save();
        });
    }

    public void saveOit() {
        client.oitPath.set(OitConfig.path());
        client.shaderpackOit.set(OitConfig.shaderpackMode());
        client.oitLayersKbuffer.set(OitConfig.rawLayers(OitConfig.Path.KBUFFER));
        client.oitLayersMlab.set(OitConfig.rawLayers(OitConfig.Path.MLAB));
        client.oitLayersAbuffer.set(OitConfig.rawLayers(OitConfig.Path.ABUFFER));
        #if MC < 26.3
        client.oitExactWeather.set(OitConfig.exactFabulous());
        #endif
        save();
    }

    public void syncOitToRuntime() {
        OitConfig.loadState(client.oitPath.get(), client.oitLayersKbuffer.get(), client.oitLayersMlab.get(),
                client.oitLayersAbuffer.get(), client.shaderpackOit.get()
                #if MC < 26.3 , client.oitExactWeather.get() #endif);
    }

    public void registerSpecs(ModContainer context) {
        context.registerConfig(ModConfig.Type.CLIENT, clientSpec);
    }

    private void save() {
        if (batching) pendingSave = true;
        else clientSpec.save();
    }

    @Override
    public void beginBatch() {
        batching = true;
    }

    @Override
    public void endBatch(boolean persist) {
        batching = false;
        var save = pendingSave && persist;
        pendingSave = false;
        if (save) save();
    }

    public static final class ClientConfig {
        public final ModConfigSpec.ConfigValue<String> backend;
        public final ModConfigSpec.BooleanValue limitUpdates;
        public final ModConfigSpec.IntValue workerThreads;
        public final ModConfigSpec.BooleanValue useCommonPool;
        public final ModConfigSpec.BooleanValue concurrentExtraction;
        public final ModConfigSpec.EnumValue<LightSmoothness> lightSmoothness;
        public final ModConfigSpec.EnumValue<ShaderCompilationMode> shaderCompilation;
        public final ModConfigSpec.EnumValue<TerrainMode> terrainMode;
        public final ModConfigSpec.EnumValue<OitConfig.Path> oitPath;
        public final ModConfigSpec.EnumValue<OitConfig.ShaderpackMode> shaderpackOit;
        public final ModConfigSpec.IntValue oitLayersKbuffer;
        public final ModConfigSpec.IntValue oitLayersMlab;
        public final ModConfigSpec.IntValue oitLayersAbuffer;
        #if MC < 26.3
        public final ModConfigSpec.BooleanValue oitExactWeather;
        #endif

        private ClientConfig(ModConfigSpec.Builder builder) {
            backend = builder.comment("Select the backend to use. Set to \"DEFAULT\" to let Flywheel decide.")
                             .define("backend", DEFAULT_BACKEND_STR);

            limitUpdates = builder.comment("Enable or disable instance update limiting with distance.")
                                  .define("limitUpdates", true);

            workerThreads = builder.comment("Number of worker threads for the Flywheel ForkJoinPool. "
                                           + "Positive: absolute count, clamped to availableProcessors. Zero or negative: relative to "
                                           + "availableProcessors (0 = all cores, -1 = leaves one for the render thread, -N = leaves N). "
                                           + "Result is always at least 1; a result of 1 routes to the serial executor. "
                                           + "Requires a game restart to take effect.")
                                   .defineInRange("workerThreads", -1, -Runtime.getRuntime()
                                                                               .availableProcessors(),
                                           Runtime.getRuntime()
                                                  .availableProcessors());

            useCommonPool = builder.comment(
                                           "If true, use the JVM-wide ForkJoinPool.commonPool() instead of a dedicated "
                                                   + "Flywheel pool. Saves threads but other code submitting to the common pool (incl. "
                                                   + "misbehaving mods) can stall Flywheel sync points. Requires a game restart to take effect.")
                                   .define("useCommonPool", false);

            concurrentExtraction = builder.comment("Extract entity render states on Flywheel's worker threads for "
                                                  + "renderers known to allow it (vanilla's, and mods' implementing "
                                                  + "ConcurrentRenderStateExtraction). Disable if a mod hooks entity extraction unsafely.")
                                          .define("concurrentExtraction", true);

            builder.comment("Config options for Flywheel's built-in backends.")
                   .push("flw_backends");

            lightSmoothness = builder.comment(
                                             "How smooth Flywheel's shader-based lighting should be. May have a large performance impact.")
                                     .defineEnum("lightSmoothness", LightSmoothness.SMOOTH);

            shaderCompilation = builder.comment(
                                               "Shader compilation timing. PRECOMPILE: warm shader variants while loading. "
                                                       + "ON_DEMAND: compile shaders as needed, reducing startup memory use at the cost "
                                                       + "of possible pauses when new visuals appear. Restart the game after changing this.")
                                       .defineEnum("shader_compilation", ShaderCompilationMode.PRECOMPILE);

            terrainMode = builder.comment("How much chunk terrain Flywheel takes over. OFF: vanilla/Sodium draws "
                                         + "everything. TRANSLUCENT_OIT: composite only the translucent layer through Flywheel's "
                                         + "order-independent transparency so translucent instances sort against translucent terrain "
                                         + "(any backend, Sodium or vanilla). OPAQUE: take over only OPAQUE terrain (solid + cutout) "
                                         + "via GPU-driven MDI, leaving translucent to Sodium with no terrain OIT -- the "
                                         + "culling-benchmark mode; requires Sodium and a gpu-driven backend, else it falls back to "
                                         + "OFF. FULL: take over OPAQUE terrain plus translucent OIT -- requires Sodium and a "
                                         + "gpu-driven backend, else it falls back to TRANSLUCENT_OIT.")
                                 .defineEnum("terrain", TerrainMode.TRANSLUCENT_OIT);

            oitPath = builder.comment("Order-independent transparency path. AUTO: best available (MLAB on interlock "
                                     + "hardware, else the wavelet chain). WAVELET: the multi-pass moment/wavelet chain. "
                                     + "KBUFFER/MLAB/ABUFFER: single-geometry-pass insert strategies (MLAB/ABUFFER require "
                                     + "fragment-shader interlock / atomics; fall back to wavelet otherwise).")
                             .defineEnum("oitPath", OitConfig.Path.AUTO);

            shaderpackOit = builder.comment("Transparency for supported active shaderpacks. FORWARD: faster wavelet "
                                           + "composition with approximate lighting. REPLAY: native shaderpack lighting "
                                           + "for each transparent layer, at higher GPU cost.")
                                   .defineEnum("shaderpackOit", OitConfig.ShaderpackMode.DEFERRED);

            builder.comment("Translucent-layer budget per insert path (0 = the mode's preset: k-buffer 4, MLAB 8, "
                    + "A-buffer 16). For k-buffer/MLAB the sample count; for the A-buffer the resolve's nearest-N cap.");
            oitLayersKbuffer = builder.defineInRange("oitLayersKbuffer", 0, 0, OitConfig.MAX_LAYERS);
            oitLayersMlab = builder.defineInRange("oitLayersMlab", 0, 0, OitConfig.MAX_LAYERS);
            oitLayersAbuffer = builder.defineInRange("oitLayersAbuffer", 0, 0, OitConfig.MAX_LAYERS);

            #if MC < 26.3
            oitExactWeather = builder.comment("Weather accuracy under OIT, all paths. false: rain/snow render once "
                                             + "into a resolved layer (vanilla-fabulous semantics; far cheaper in rain). true: rain/snow "
                                             + "are per-fragment OIT producers that depth-sort exactly against other translucents.")
                                     .define("oitExactWeather", false);
            #endif

            builder.pop();
        }
    }
}
