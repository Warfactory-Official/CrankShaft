package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.material.LightShader;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.MaterialShaders;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.engine.far.FarLayerCapture;
import dev.engine_room.flywheel.backend.engine.far.FarLayerMeshCapture;
import dev.engine_room.flywheel.backend.engine.far.FarStaticDraw;
import dev.engine_room.flywheel.backend.engine.indirect.VkRawOitPass;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.backend.vk.shader.VkUniformBlock;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * The far renderer's Vulkan graphics pipelines, for engine-owned dynamic rendering: per material shaders the far
 * target and rest-pose bake rows, published together, and the layered capture; the impostor boxes. Material fixed-function state is
 * dynamic as in {@link VkUberPipelines}. Owned by {@link VkPrograms}; built through {@link VkAsyncBuilds} from GLSL
 * assembled on the render thread.
 */
public final class VkFarPipelines {
    public static final int COLOR_FORMAT = VK10.VK_FORMAT_R8G8B8A8_UNORM;
    public static final int MATERIAL_FORMAT = VK10.VK_FORMAT_R32G32B32A32_UINT;
    public static final int DEPTH_FORMAT = VK10.VK_FORMAT_D32_SFLOAT;
    // Bake attachments: colour, normal, (light: surfaces only), material.
    private static final int[] BAKE_FORMATS = {COLOR_FORMAT, COLOR_FORMAT, VK10.VK_FORMAT_UNDEFINED, MATERIAL_FORMAT};
    // Shaderpack surface planes beside far colour: normal, light, material.
    private static final int[] SURFACE_FORMATS = {COLOR_FORMAT, COLOR_FORMAT, COLOR_FORMAT, MATERIAL_FORMAT};
    // NativeWaterLayer.COLOR_FORMAT.
    public static final int WATER_FORMAT = VK10.VK_FORMAT_R16G16B16A16_SFLOAT;
    public static final int VERTEX_PARAMETERS = 45;
    public static final int FRAGMENT_PARAMETERS = 46;

    /**
     * A pipeline, the set-0 descriptors its stages declare (binding to type) and each stage's parameter block, at
     * {@link #VERTEX_PARAMETERS} and {@link #FRAGMENT_PARAMETERS} when the stage has plain uniforms.
     */
    public record Built(VkGraphicsPipeline pipeline, Map<Integer, Integer> bindings, VkUniformBlock vertex,
                        VkUniformBlock fragment) {
    }

    /** One asynchronous request and the exact generation its stages cover. Published as a unit. */
    public static final class Group {
        private final VkAsyncBuilds.Build<?>[] builds;
        private final ProgramGeneration generation;

        private Group(VkAsyncBuilds.Build<?>[] builds, ProgramGeneration generation) {
            this.builds = builds;
            this.generation = generation;
        }

        public ProgramGeneration generation() {
            return generation;
        }

        public Built stage(int stage) {
            return (Built) builds[stage].result();
        }

        private @Nullable Group ready() {
            for (var build : builds) {
                if (build.result() == null) return null;
            }
            return this;
        }
    }

    private static final ProgramVersions.Tracker<Group> GROUPS = new ProgramVersions.Tracker<>() {
        @Override
        public ProgramVersions.State state(Group group) {
            return VkAsyncBuilds.GROUP.state(group.builds);
        }

        @Override
        public void release(Group group) {
            VkAsyncBuilds.GROUP.release(group.builds);
        }
    };

    private final BiFunction<RowKey, ProgramGeneration, Group> buildRows = this::requestRows;
    private final BiFunction<CaptureKey, ProgramGeneration, Group> buildCapture = this::requestCapture;
    private final BiFunction<CaptureKey, ProgramGeneration, Group> buildIrisMeshCapture = this::requestIrisMeshCapture;
    private final BiFunction<MeshProducerKey, ProgramGeneration, Group> buildMeshProducers = this::requestMeshProducers;
    private final Map<RowKey, ProgramVersions<Group>> rows = new HashMap<>();
    private final Map<CaptureKey, ProgramVersions<Group>> captures = new HashMap<>();
    private final Map<CaptureKey, ProgramVersions<Group>> irisMeshCaptures = new HashMap<>();
    private final Map<MeshProducerKey, ProgramVersions<Group>> meshProducers = new HashMap<>();
    private final Map<BoxProducerKey, Group> boxProducers = new HashMap<>();
    private final Map<BoxProducerKey, Group> waterProducers = new HashMap<>();
    private final Map<NativeLayerKey, VkAsyncBuilds.Build<?>> nativeLayers = new HashMap<>();
    private final Map<Long, VkAsyncBuilds.Build<?>> statics = new HashMap<>();
    private VkAsyncBuilds.@Nullable Build<?> impostor;
    private VkAsyncBuilds.@Nullable Build<?> surfaceImpostor;
    private VkAsyncBuilds.@Nullable Build<?> layerCapture;

    VkFarPipelines() {
    }

    /**
     * The newest built far target and bake rows of {@code material}, null before the first; builds the current
     * generation's. {@code surface}: the targets also take the shaderpack surface planes. Render thread.
     */
    public @Nullable Group rows(Material material, LightSmoothness smoothness, boolean surface) {
        var key = new RowKey(material.shaders(), material.light(), smoothness, FrameUniforms.debugMode(),
                surface ? VkGraphicsPipeline.staticBlend(material) : VkGraphicsPipeline.bakedBlend(material), surface);
        var entry = rows.computeIfAbsent(key, _ -> new ProgramVersions<>(GROUPS));
        return entry.selectWithGeneration(ProgramGeneration.current(), key, buildRows);
    }

    /**
     * The newest built layered capture of {@code material}, null before the first; builds the current generation's.
     * Render thread.
     */
    public @Nullable Group capture(Material material, LightSmoothness smoothness) {
        var key = new CaptureKey(material.shaders(), material.light(), smoothness);
        var entry = captures.computeIfAbsent(key, _ -> new ProgramVersions<>(GROUPS));
        return entry.selectWithGeneration(ProgramGeneration.current(), key, buildCapture);
    }

    /**
     * The newest built shaderpack record capture of {@code material}'s near-tier meshes, null before the first;
     * builds the current generation's. Render thread.
     */
    public @Nullable Group irisMeshCapture(Material material, LightSmoothness smoothness) {
        var key = new CaptureKey(material.shaders(), material.light(), smoothness);
        var entry = irisMeshCaptures.computeIfAbsent(key, _ -> new ProgramVersions<>(GROUPS));
        return entry.selectWithGeneration(ProgramGeneration.current(), key, buildIrisMeshCapture);
    }

    /**
     * The newest built near-tier producers of {@code material} for {@code output}'s windows laid out as
     * {@code route}, one per stage, null before the first; builds the current generation's. Render thread.
     */
    public @Nullable Group meshProducers(Material material, LightSmoothness smoothness,
                                          FarLayerProducerShaders.Output output, VkRawOitPass.Route route,
                                          int depthFormat) {
        var key = new MeshProducerKey(material.shaders(), material.light(), smoothness, output, route, depthFormat);
        var entry = meshProducers.computeIfAbsent(key, _ -> new ProgramVersions<>(GROUPS));
        return entry.selectWithGeneration(ProgramGeneration.current(), key, buildMeshProducers);
    }

    /**
     * The layered box producers for {@code output}'s windows laid out as {@code route}, one per stage, null until
     * built. Render thread.
     */
    public @Nullable Group boxProducers(FarLayerProducerShaders.Output output, VkRawOitPass.Route route,
                                         int depthFormat) {
        var key = new BoxProducerKey(output, route, depthFormat);
        return boxProducers.computeIfAbsent(key, this::requestBoxProducers).ready();
    }

    /**
     * The native water layer's producers for {@code output}'s windows laid out as {@code route}, one per stage, null
     * until built. Render thread.
     */
    public @Nullable Group waterProducers(FarLayerProducerShaders.Output output, VkRawOitPass.Route route,
                                           int depthFormat) {
        var key = new BoxProducerKey(output, route, depthFormat);
        return waterProducers.computeIfAbsent(key, this::requestWaterProducers).ready();
    }

    /**
     * A LoD host's native translucent pipeline ({@code source}) into the native water layer over a
     * {@code depthFormat} depth, null until built. Render thread.
     */
    public @Nullable Built nativeLayer(NativeLayerSource source, int depthFormat) {
        return (Built) nativeLayers.computeIfAbsent(new NativeLayerKey(source, depthFormat), this::requestNativeLayer)
                                   .result();
    }

    /**
     * Retires {@code source}'s pipelines once its host has replaced the pipeline. Render thread.
     */
    public void release(NativeLayerSource source) {
        nativeLayers.entrySet().removeIf(entry -> {
            if (entry.getKey().source() != source) return false;
            if (entry.getValue().result() != null) delete((Built) entry.getValue().result());
            return true;
        });
    }

    /**
     * The impostor box pipeline once built; {@code surface}: also into the shaderpack surface planes. Render thread.
     */
    public @Nullable Built impostor(boolean surface) {
        if (surface) {
            if (surfaceImpostor == null) surfaceImpostor = requestImpostor(true);
            return (Built) surfaceImpostor.result();
        }
        if (impostor == null) impostor = requestImpostor(false);
        return (Built) impostor.result();
    }

    /**
     * The shaderpack record capture of one published box per draw, once built: storage writes only, from front faces.
     * Render thread.
     */
    public @Nullable Built layerCapture() {
        if (layerCapture == null) {
            String vs = FarLayerProducerShaders.boxVertex(ShaderAssembly.NO_EXTRA).assembledSource();
            String fs = FarLayerProducerShaders.captureFragment(ShaderAssembly.NO_EXTRA).assembledSource();
            var config = new VkGraphicsPipeline.Config(new int[0], new VkGraphicsPipeline.Blend[0], false, false,
                    VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_BACK_BIT,
                    VK10.VK_FORMAT_UNDEFINED);
            layerCapture = VkAsyncBuilds.request(() -> create("far_layer_iris_capture", vs, fs, config, false),
                    VkFarPipelines::delete);
        }
        return (Built) layerCapture.result();
    }

    private static VkAsyncBuilds.Build<?> requestImpostor(boolean surface) {
        String vs = RenderPassShaders.assembleFarImpostorVertex(surface);
        String fs = RenderPassShaders.assembleFarImpostorFragment(surface);
        int[] formats = surface ? SURFACE_FORMATS : new int[]{COLOR_FORMAT};
        var blends = new VkGraphicsPipeline.Blend[formats.length];
        Arrays.fill(blends, VkGraphicsPipeline.opaque());
        return VkAsyncBuilds.request(() -> create(surface ? "far_impostor_surface" : "far_impostor", vs, fs,
                new VkGraphicsPipeline.Config(formats, blends, true, true, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL,
                        VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_BACK_BIT, DEPTH_FORMAT), false),
                VkFarPipelines::delete);
    }

    /**
     * The native static pipeline for the target formats once built: material state in its depth-state variants, no
     * blending. Render thread.
     */
    public @Nullable Built staticNative(int colorFormat, int depthFormat) {
        return (Built) statics.computeIfAbsent((long) colorFormat << 32 | depthFormat, _ -> {
            String vs = FarStaticDraw.nativeVertex(false).assembledSource();
            String fs = FarStaticDraw.nativeFragment().assembledSource();
            var config = new VkGraphicsPipeline.Config(new int[]{colorFormat},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.opaque()}, true, true,
                    VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.FAR_STATIC, VK10.VK_CULL_MODE_NONE,
                    depthFormat);
            return VkAsyncBuilds.request(() -> create("far_static", vs, fs, config, false), VkFarPipelines::delete);
        }).result();
    }

    void delete() {
        statics.values().forEach(build -> {
            if (build.result() != null) delete(build.result());
        });
        statics.clear();
        rows.values().forEach(ProgramVersions::release);
        rows.clear();
        captures.values().forEach(ProgramVersions::release);
        captures.clear();
        irisMeshCaptures.values().forEach(ProgramVersions::release);
        irisMeshCaptures.clear();
        meshProducers.values().forEach(ProgramVersions::release);
        meshProducers.clear();
        boxProducers.values().forEach(VkFarPipelines::deleteStages);
        boxProducers.clear();
        waterProducers.values().forEach(VkFarPipelines::deleteStages);
        waterProducers.clear();
        nativeLayers.values().forEach(build -> {
            if (build.result() != null) delete((Built) build.result());
        });
        nativeLayers.clear();
        if (impostor != null) VkAsyncBuilds.TRACKER.release(impostor);
        if (surfaceImpostor != null) VkAsyncBuilds.TRACKER.release(surfaceImpostor);
        if (layerCapture != null) VkAsyncBuilds.TRACKER.release(layerCapture);
        impostor = null;
        surfaceImpostor = null;
        layerCapture = null;
    }

    private static void deleteStages(Group group) {
        for (var build : group.builds) {
            if (build.result() != null) delete(build.result());
        }
    }

    private Group requestRows(RowKey key, ProgramGeneration generation) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        boolean drawIndex = VkPrograms.get().drawIndex();
        Consumer<Compilation> base = (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA).andThen(ctx -> {
            if (!drawIndex) ctx.define("_FLW_VK_SINGLE_DRAW");
        });
        Consumer<Compilation> bake = base.andThen(RenderPassShaders.FAR_BAKE).andThen(ctx -> {
            if (!VkCaps.DEPTH_CLAMP_NEGOTIATED) ctx.define("_FLW_FAR_VERTEX_DEPTH_CLAMP");
            if (!VkCaps.VERTEX_STORES_AND_ATOMICS_NEGOTIATED) ctx.define("_FLW_FAR_NO_VERTEX_STORES");
            if (!VkCaps.SHADER_CLIP_DISTANCE_NEGOTIATED) ctx.define("_FLW_FAR_FRAGMENT_CLIP");
        });
        boolean debug = key.debug() != DebugMode.OFF;
        Consumer<Compilation> draw = key.surface() ? base.andThen(RenderPassShaders.FAR_SURFACE) : base;
        String drawVs = RenderPassShaders.assembleUberIndirectVertex(key.shaders(), debug, draw, true, false);
        String drawFs = RenderPassShaders.uberFragment(key.light(), key.shaders(), key.smoothness(), key.debug(), draw);
        String bakeVs = RenderPassShaders.assembleUberIndirectVertex(key.shaders(), debug, bake, true, false);
        String bakeFs = RenderPassShaders.uberFragment(key.light(), key.shaders(), key.smoothness(), key.debug(), bake);
        var drawConfig = key.surface() ? surfaceRows(key.blend())
                : VkGraphicsPipeline.material(VkGraphicsPipeline.Vertex.INTERNAL, COLOR_FORMAT, DEPTH_FORMAT, key.blend());
        // Bake alpha carries the unlit fraction, not coverage: no attachment blends.
        var blends = new VkGraphicsPipeline.Blend[BAKE_FORMATS.length];
        Arrays.fill(blends, VkGraphicsPipeline.opaque());
        var bakeConfig = new VkGraphicsPipeline.Config(BAKE_FORMATS, blends, true, false, VK10.VK_COMPARE_OP_ALWAYS,
                VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE, DEPTH_FORMAT, 0.0f, 0.0f, null, null,
                VkGraphicsPipeline.Dynamic.material());
        var bakePipeline = VkCaps.DEPTH_CLAMP_NEGOTIATED ? bakeConfig.withDepthClamp() : bakeConfig;
        var group = new VkAsyncBuilds.Build<?>[]{
                VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                        () -> create("far_rows", drawVs, drawFs, drawConfig, bindless)), VkFarPipelines::delete),
                VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                        () -> create("far_bake", bakeVs, bakeFs, bakePipeline, bindless)), VkFarPipelines::delete)};
        return new Group(group, generation);
    }

    // As VkGraphicsPipeline.material, into the surface planes too: static blend, planes written unblended.
    private static VkGraphicsPipeline.Config surfaceRows(VkGraphicsPipeline.Blend blend) {
        var blends = new VkGraphicsPipeline.Blend[SURFACE_FORMATS.length];
        Arrays.fill(blends, VkGraphicsPipeline.opaque());
        blends[0] = blend;
        return new VkGraphicsPipeline.Config(SURFACE_FORMATS, blends, true, false, VK10.VK_COMPARE_OP_ALWAYS,
                VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE, DEPTH_FORMAT, 0.0f, 0.0f, null, null,
                VkGraphicsPipeline.Dynamic.material());
    }

    private Group requestCapture(CaptureKey key, ProgramGeneration generation) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        boolean drawIndex = VkPrograms.get().drawIndex();
        Consumer<Compilation> base = (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA).andThen(ctx -> {
            if (!drawIndex) ctx.define("_FLW_VK_SINGLE_DRAW");
            if (!VkCaps.VERTEX_STORES_AND_ATOMICS_NEGOTIATED) ctx.define("_FLW_FAR_NO_VERTEX_STORES");
            if (!VkCaps.SHADER_CLIP_DISTANCE_NEGOTIATED) ctx.define("_FLW_FAR_FRAGMENT_CLIP");
        });
        String vs = RenderPassShaders.assembleFarLayerCaptureVertex(key.shaders(), base);
        String fs = RenderPassShaders.assembleFarLayerCaptureFragment(key.light(), key.shaders(), key.smoothness(),
                base);
        // Capture writes storage only, from every fragment of either facing.
        var config = new VkGraphicsPipeline.Config(new int[0], new VkGraphicsPipeline.Blend[0], false, false,
                VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE,
                VK10.VK_FORMAT_UNDEFINED);
        var group = new VkAsyncBuilds.Build<?>[]{VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                () -> create("far_layer_capture", vs, fs, config, bindless)), VkFarPipelines::delete)};
        return new Group(group, generation);
    }

    private Group requestIrisMeshCapture(CaptureKey key, ProgramGeneration generation) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        boolean drawIndex = VkPrograms.get().drawIndex();
        Consumer<Compilation> device = (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA).andThen(ctx -> {
            if (!drawIndex) ctx.define("_FLW_VK_SINGLE_DRAW");
        });
        var vertex = RenderPassShaders.farLayerMeshVertex(key.shaders(), device,
                RenderPassShaders.FAR_IRIS_CAPTURE.andThen(ctx -> ctx.define("main", "_flw_farIrisMeshMain")));
        vertex.appendComponent(new RawSource("far Iris mesh identity", FarLayerMeshCapture.IDENTITY));
        var fragment = RenderPassShaders.farLayerIrisMeshFragment(key.light(), key.shaders(), key.smoothness(), device,
                ShaderAssembly.NO_EXTRA);
        fragment.appendComponent(new RawSource("far Iris mesh records", FarLayerCapture.RECORDS));
        fragment.appendComponent(new RawSource("far Iris mesh writer", FarLayerMeshCapture.WRITER));
        String vs = vertex.assembledSource();
        String fs = fragment.assembledSource();
        // Capture writes storage only; the material's state is dynamic, as the producers'.
        var config = new VkGraphicsPipeline.Config(new int[0], new VkGraphicsPipeline.Blend[0], false, false,
                VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE,
                VK10.VK_FORMAT_UNDEFINED).withDynamic(VkGraphicsPipeline.Dynamic.material());
        var group = new VkAsyncBuilds.Build<?>[]{VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                () -> create("far_layer_iris_mesh_capture", vs, fs, config, bindless)), VkFarPipelines::delete)};
        return new Group(group, generation);
    }

    private Group requestMeshProducers(MeshProducerKey key, ProgramGeneration generation) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        boolean drawIndex = VkPrograms.get().drawIndex();
        Consumer<Compilation> device = producerDevice(bindless, key.route()).andThen(ctx -> {
            if (!drawIndex) ctx.define("_FLW_VK_SINGLE_DRAW");
        });
        var group = new VkAsyncBuilds.Build<?>[key.output().stages()];
        for (int stage = 0; stage < group.length; stage++) {
            String vs = FarLayerProducerShaders.meshVertex(key.shaders(), device).assembledSource();
            String fs = FarLayerProducerShaders.meshFragment(key.light(), key.shaders(), key.smoothness(),
                    key.output(), stage, device).assembledSource();
            OitMode mode = stageMode(key.output(), stage);
            var config = producerConfig(key.route(), mode, key.depthFormat(), VkGraphicsPipeline.Vertex.INTERNAL)
                    .withDynamic(VkGraphicsPipeline.Dynamic.material());
            var subpasses = producerSubpasses(key.route(), key.output(), mode);
            group[stage] = VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                    () -> create("far_mesh_producer", vs, fs, config, bindless, subpasses)), VkFarPipelines::delete);
        }
        return new Group(group, generation);
    }

    private Group requestBoxProducers(BoxProducerKey key) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        Consumer<Compilation> device = producerDevice(bindless, key.route());
        var group = new VkAsyncBuilds.Build<?>[key.output().stages()];
        for (int stage = 0; stage < group.length; stage++) {
            String vs = FarLayerProducerShaders.boxVertex(device).assembledSource();
            String fs = FarLayerProducerShaders.boxFragment(key.output(), stage, device).assembledSource();
            OitMode mode = stageMode(key.output(), stage);
            var config = producerConfig(key.route(), mode, key.depthFormat(), VkGraphicsPipeline.Vertex.NONE);
            var subpasses = producerSubpasses(key.route(), key.output(), mode);
            group[stage] = VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                    () -> create("far_box_producer", vs, fs, config, bindless, subpasses)), VkFarPipelines::delete);
        }
        return new Group(group, ProgramGeneration.UNBOUNDED);
    }

    private Group requestWaterProducers(BoxProducerKey key) {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        Consumer<Compilation> device = producerDevice(bindless, key.route());
        var group = new VkAsyncBuilds.Build<?>[key.output().stages()];
        for (int stage = 0; stage < group.length; stage++) {
            String vs = FarLayerProducerShaders.waterVertex(device).assembledSource();
            String fs = FarLayerProducerShaders.waterFragment(key.output(), stage, device).assembledSource();
            OitMode mode = stageMode(key.output(), stage);
            var config = producerConfig(key.route(), mode, key.depthFormat(), VkGraphicsPipeline.Vertex.NONE);
            var untested = new VkGraphicsPipeline.Config(config.colorFormats(), config.blends(), false, false,
                    VK10.VK_COMPARE_OP_ALWAYS, config.vertex(), VK10.VK_CULL_MODE_NONE, config.depthFormat(),
                    config.depthBiasConstant(), config.depthBiasSlope(), config.attachmentLocations(),
                    config.inputAttachmentIndices(), config.dynamic(), config.depthClamp());
            var subpasses = producerSubpasses(key.route(), key.output(), mode);
            group[stage] = VkAsyncBuilds.request(() -> VkPrograms.bindless(bindless,
                    () -> create("native_water_producer", vs, fs, untested, bindless, subpasses)),
                    VkFarPipelines::delete);
        }
        return new Group(group, ProgramGeneration.UNBOUNDED);
    }

    // The host's own stages and state into the layer's colour.
    private VkAsyncBuilds.Build<?> requestNativeLayer(NativeLayerKey key) {
        var source = key.source();
        Consumer<Compilation> device = source::define;
        String vs = FarLayerProducerShaders.nativeVertex(source.label(), source.vertex(), device).assembledSource();
        String fs = FarLayerProducerShaders.nativeLayerFragment(source.label(), source.fragment(), device)
                                           .assembledSource();
        var config = new VkGraphicsPipeline.Config(new int[]{WATER_FORMAT}, new VkGraphicsPipeline.Blend[]{
                source.blend()}, true, source.depthWrite(), source.depthCompareOp(), source.vertexInput(),
                source.cullMode(), key.depthFormat());
        return VkAsyncBuilds.request(() -> create("native_layer", vs, fs, config, false, List.of(),
                source.bindings()), VkFarPipelines::delete);
    }

    private static Consumer<Compilation> producerDevice(boolean bindless, VkRawOitPass.Route route) {
        Consumer<Compilation> device = (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA)
                .andThen(compilation -> compilation.define("_FLW_OIT_READS_BOUND"));
        return route == VkRawOitPass.Route.FOLDED ? device.andThen(VkPrograms.LOCAL_READ) : device;
    }

    // The wavelet stage a producer program draws; null for inserts and their emission.
    private static @Nullable OitMode stageMode(FarLayerProducerShaders.Output output, int stage) {
        if (output.insert() != null) return null;
        return output.emission() ? OitMode.EVALUATE : OitMode.PRODUCERS[stage];
    }

    private static VkGraphicsPipeline.Config producerConfig(VkRawOitPass.Route route, @Nullable OitMode mode,
                                                            int depthFormat, VkGraphicsPipeline.VertexInput vertex) {
        var config = switch (route) {
            case SEPARATE -> VkOitPipelines.oitProducerConfig(mode, depthFormat);
            case FOLDED -> VkOitPipelines.foldedProducerConfig(mode, depthFormat);
            case INSERT -> new VkGraphicsPipeline.Config(VkOitPipelines.MLAB_NO_COLOR, VkOitPipelines.MLAB_NO_BLEND,
                    true, false, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, vertex, VK10.VK_CULL_MODE_BACK_BIT, depthFormat);
            case EMISSION -> mode == null ? new VkGraphicsPipeline.Config(VkOitPipelines.MLAB_EMISSION_COLOR,
                    VkOitPipelines.MLAB_EMISSION_BLEND, true, false, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, vertex,
                    VK10.VK_CULL_MODE_BACK_BIT, depthFormat) : VkOitPipelines.oitProducerConfig(mode, depthFormat);
        };
        return new VkGraphicsPipeline.Config(config.colorFormats(), config.blends(), config.depthTest(),
                config.depthWrite(), config.depthCompareOp(), vertex, config.cullMode(), config.depthFormat(),
                config.depthBiasConstant(), config.depthBiasSlope(), config.attachmentLocations(),
                config.inputAttachmentIndices(), config.dynamic(), config.depthClamp());
    }

    // The native graph's subpasses a producer draws in, on the render thread at request.
    private static List<VkGraphicsPipeline.Subpass> producerSubpasses(VkRawOitPass.Route route,
                                                                      FarLayerProducerShaders.Output output,
                                                                      @Nullable OitMode mode) {
        #if MC >= 26.3
        return switch (route) {
            case SEPARATE -> List.of();
            case FOLDED -> VkNativeOitPass.engineSubpasses(mode, false);
            case INSERT -> VkNativeOitPass.engineSubpasses(output.insert(), false);
            case EMISSION -> output.insert() == null ? VkNativeOitPass.engineSubpasses(mode, true)
                    : VkNativeOitPass.engineSubpasses(output.insert(), true);
        };
        #else
        return List.of();
        #endif
    }

    private static Built create(String name, String vsGl, String fsGl, VkGraphicsPipeline.Config config,
                                boolean bindless) {
        return create(name, vsGl, fsGl, config, bindless, List.of());
    }

    private static Built create(String name, String vsGl, String fsGl, VkGraphicsPipeline.Config config,
                                boolean bindless, List<VkGraphicsPipeline.Subpass> subpasses) {
        return create(name, vsGl, fsGl, config, bindless, subpasses, Map.of());
    }

    // 26.4: built for the first subpass; before, dynamic rendering with each subpass's variant made.
    // nativeBindings: a native stage's own blocks and samplers.
    private static Built create(String name, String vsGl, String fsGl, VkGraphicsPipeline.Config config,
                                boolean bindless, List<VkGraphicsPipeline.Subpass> subpasses,
                                Map<String, Integer> nativeBindings) {
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            var vertex = VkUniformBlock.fold(VkShaderTransform.toVulkanFar(vsGl, VkShaderTransform.Stage.VERTEX,
                    nativeBindings), "_FlwVertexParameters", VERTEX_PARAMETERS);
            var fragment = VkUniformBlock.fold(VkShaderTransform.toVulkanFar(fsGl, VkShaderTransform.Stage.FRAGMENT,
                    nativeBindings), "_FlwFragmentParameters", FRAGMENT_PARAMETERS);
            vs = VkShaderCompiler.compileModule(name + "_vertex", vertex.glsl(), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(name + "_fragment", fragment.glsl(), VkShaderCompiler.KIND_FRAGMENT);
            var bindings = new TreeMap<Integer, Integer>();
            var stages = new HashMap<Integer, Integer>();
            declare(bindings, stages, VkShaderTransform.declaredBindings(vertex.glsl()), VkDescriptorLayout.STAGE_VERTEX);
            declare(bindings, stages, VkShaderTransform.declaredBindings(fragment.glsl()),
                    VkDescriptorLayout.STAGE_FRAGMENT);
            List<VkDescriptorLayout.Binding> declared = new ArrayList<>();
            bindings.forEach((binding, type) -> declared.add(new VkDescriptorLayout.Binding(binding, type,
                    stages.get(binding))));
            layout = new VkDescriptorLayout(declared, 0, 0, bindless);
            #if MC >= 26.4
            var pipeline = subpasses.isEmpty() ? new VkGraphicsPipeline(layout, vs, fs, config)
                    : new VkGraphicsPipeline(layout, vs, fs, config, subpasses.getFirst());
            #else
            var pipeline = new VkGraphicsPipeline(layout, vs, fs, config);
            for (var subpass : subpasses) pipeline.subpassHandle(subpass);
            #endif
            return new Built(pipeline, bindings, vertex.block(), fragment.block());
        } catch (Throwable failure) {
            if (layout != null) layout.delete();
            if (vs != 0L) VK10.vkDestroyShaderModule(VkContext.vkDevice(), vs, null);
            if (fs != 0L) VK10.vkDestroyShaderModule(VkContext.vkDevice(), fs, null);
            throw failure;
        }
    }

    private static void declare(Map<Integer, Integer> bindings, Map<Integer, Integer> stages,
                                Map<Integer, Integer> stage, int flag) {
        stage.forEach((binding, type) -> {
            Integer previous = bindings.put(binding, type);
            if (previous != null && !previous.equals(type)) {
                throw new IllegalStateException("Far binding " + binding + " declared with two descriptor types");
            }
            stages.merge(binding, flag, (a, b) -> a | b);
        });
    }

    private static void delete(Object built) {
        ((Built) built).pipeline().delete();
    }

    private record NativeLayerKey(NativeLayerSource source, int depthFormat) {
    }

    private record RowKey(MaterialShaders shaders, LightShader light, LightSmoothness smoothness, DebugMode debug,
                          VkGraphicsPipeline.@Nullable Blend blend, boolean surface) {
    }

    private record CaptureKey(MaterialShaders shaders, LightShader light, LightSmoothness smoothness) {
    }

    private record MeshProducerKey(MaterialShaders shaders, LightShader light, LightSmoothness smoothness,
                                   FarLayerProducerShaders.Output output, VkRawOitPass.Route route,
                                   int depthFormat) {
    }

    private record BoxProducerKey(FarLayerProducerShaders.Output output, VkRawOitPass.Route route, int depthFormat) {
    }
}
