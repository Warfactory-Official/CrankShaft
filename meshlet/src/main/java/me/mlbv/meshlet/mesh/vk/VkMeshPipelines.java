// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock

package me.mlbv.meshlet.mesh.vk;

import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.*;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
#if MC >= 26.3 && MC < 26.4
import dev.engine_room.flywheel.backend.vk.VkContext;
#endif
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainFog;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainPipelines;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainTranslucentMeshDrawStrategy;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.Binding;
import dev.engine_room.flywheel.backend.vk.shader.*;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline.Blend;
import me.mlbv.meshlet.mesh.shared.MeshShaderPrep;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The vk_mesh_shader terrain tier's pipelines of one {@link VkPrograms} (task+mesh+frag draws, translucent compute),
 * built by its loading and configuration warm-ups and looked up by its draws. The VK twin of {@code GlMeshPipelines};
 * layout/pipeline infrastructure is CrankShaft's -- only the binding TABLES (the tier's shader ABI) live here.
 */
final class VkMeshPipelines implements VkMeshTerrainPrograms {
    static final int QUAD_RECEIVER_BINDING = 19;

    private static final int TASK = EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT;
    private static final int MESH = EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
    private static final int FRAG = VK10.VK_SHADER_STAGE_FRAGMENT_BIT;
    private static final int COMP = VK10.VK_SHADER_STAGE_COMPUTE_BIT;
    private static final int SSBO = VkDescriptorLayout.TYPE_STORAGE_BUFFER;
    private static final int UBO = VkDescriptorLayout.TYPE_UNIFORM_BUFFER;
    private static final int SAMPLER = VkDescriptorLayout.TYPE_COMBINED_IMAGE_SAMPLER;
    #if MC >= 26.4
    private static final int INPUT = VkDescriptorLayout.TYPE_INPUT_ATTACHMENT;
    #endif

    // DRAW (task+mesh+frag): binding numbers mirror MDI's VkShaderTransform ABI exactly -- Sampler0 atlas @10 (frag),
    // Sampler2 lightmap @12 (mesh bakes vertexColor), Projection @16 + Globals @20 + ChunkSection(ModelViewMat) @21
    // (the SAME vanilla buffers terrain_solid.vsh binds, for the bit-exact MDI-matching transform), Fog @18 (frag).
    // Task cull: sectionVis@2 (read/write), presentMask@7, task list@8, HiZ pyramid@11; the phase is a push constant.
    private static final List<Binding> DRAW_BINDINGS = List.of(
            new Binding(0, SSBO, TASK | MESH), new Binding(1, SSBO, TASK | MESH), new Binding(2, SSBO, TASK),
            new Binding(3, SSBO, TASK), new Binding(4, SSBO, TASK), new Binding(5, UBO, TASK | MESH),
            new Binding(7, SSBO, TASK), new Binding(8, SSBO, TASK),
            new Binding(11, SAMPLER, TASK), new Binding(10, SAMPLER, FRAG), new Binding(12, SAMPLER, MESH),
            new Binding(16, UBO, MESH), new Binding(18, UBO, FRAG), new Binding(20, UBO, MESH | FRAG),
            new Binding(21, UBO, MESH));
    private static final int TASK_PUSH_BYTES = Integer.BYTES;

    // Translucent GATHER (decode-once compute): regionInput@0, sectionData@1, compactSections@2, geoAddrTable@3,
    // translucentVis@4, HiZ UBO@5, lightmap@12; writes cache@16, per-quad fade@17, draw command@18.
    // With receiver data it also reads the per-slot receiver tables and writes each quad's receiver.
    private static final List<Binding> GATHER_BINDINGS = List.of(
            new Binding(0, SSBO, COMP), new Binding(1, SSBO, COMP), new Binding(2, SSBO, COMP),
            new Binding(3, SSBO, COMP), new Binding(4, SSBO, COMP), new Binding(5, UBO, COMP),
            new Binding(12, SAMPLER, COMP),
            new Binding(16, SSBO, COMP), new Binding(17, SSBO, COMP), new Binding(18, SSBO, COMP));
    private static final List<Binding> GATHER_RECEIVER_BINDINGS = gatherReceiverBindings();
    private static final List<Binding> EMIT_BINDINGS = List.of(
            new Binding(0, SSBO, COMP), new Binding(7, SSBO, COMP), new Binding(14, SSBO, COMP),
            new Binding(5, UBO, COMP), new Binding(10, SAMPLER, COMP));

    private static final List<Binding> INSERT_BINDINGS = List.of(
            new Binding(2, SSBO, MESH), new Binding(3, SSBO, MESH), new Binding(4, SSBO, MESH),
            new Binding(10, SAMPLER, FRAG),
            new Binding(16, UBO, MESH), new Binding(18, UBO, FRAG), new Binding(20, UBO, FRAG),
            new Binding(21, UBO, MESH));
    #if MC >= 26.4
    private static final List<Binding> PRODUCER_BINDINGS = List.of(
            new Binding(2, SSBO, MESH), new Binding(3, SSBO, MESH), new Binding(4, SSBO, MESH),
            new Binding(10, SAMPLER, FRAG), new Binding(14, INPUT, FRAG),
            new Binding(16, UBO, MESH), new Binding(18, UBO, FRAG), new Binding(20, UBO, FRAG),
            new Binding(21, UBO, MESH), new Binding(24, INPUT, FRAG), new Binding(25, INPUT, FRAG));
    #else
    private static final List<Binding> PRODUCER_BINDINGS = producerBindings(SAMPLER);
    private static final List<Binding> LOCAL_READ_BINDINGS = producerBindings(VkDescriptorLayout.TYPE_INPUT_ATTACHMENT);
    #endif

    private static final Blend OPAQUE = new Blend(false, 0, 0, 0, 0, 0, 0, VkGraphicsPipeline.COLOR_WRITE_RGBA);
    private static final Consumer<Compilation> MESH_FRAGMENT = ctx -> {
        ctx.requireExtension("GL_EXT_mesh_shader");
        ctx.define("_FLW_MESH_PER_PRIMITIVE");
    };
    private static final Consumer<Compilation> OVERLAY = ctx -> ctx.define("_FLW_TERRAIN_OVERLAY");

    private final VkPrograms programs;
    private final WarmupCache<DrawKey, VkMeshPipeline> draws = new WarmupCache<>(this::buildDraw);
    private final WarmupCache<Compute, VkComputePipeline> computes = new WarmupCache<>(VkMeshPipelines::buildCompute);
    // Render-thread lookups only. WarmupCache owns the pipelines and handles each variant's first draw.
    private @Nullable OpaqueDraw lastSolid;
    private @Nullable OpaqueDraw lastCutout;

    VkMeshPipelines(VkPrograms programs) {
        this.programs = programs;
    }

    private static List<Binding> withReceiver(List<Binding> base, int binding, int stage) {
        var result = new ArrayList<>(base);
        result.add(new Binding(binding, SSBO, stage));
        return result;
    }

    private static List<Binding> gatherReceiverBindings() {
        var bindings = withReceiver(GATHER_BINDINGS, TerrainOverlayPipelines.RECEIVER_BINDING, COMP);
        bindings.add(new Binding(QUAD_RECEIVER_BINDING, SSBO, COMP));
        return bindings;
    }

    @Override
    #if MC >= 26.4
    public void warm(int colorFormat, VkGraphicsPipeline.Subpass opaque, List<OitInsertMode> insertModes) {
        var overlays = TerrainOverlayPipelines.warmVariants();
        warmShared(overlays, colorFormat, opaque);
    #else
    public void warm(int colorFormat, List<OitInsertMode> insertModes) {
        var overlays = TerrainOverlayPipelines.warmVariants();
        warmShared(overlays, colorFormat);
    #endif
        if (!translucent()) return;
        for (OitInsertMode insert : insertModes) {
            ProgramAvailability.run(ProgramAvailability.insert(insert), () -> warmDraws(new Insert(insert), overlays));
        }
        if (!insertModes.isEmpty()) return;
        #if MC >= 26.4
        for (OitMode mode : OitMode.PRODUCERS) warmDraws(new Producer(mode), overlays);
        #else
        for (OitMode mode : OitMode.PRODUCERS) warmDraws(new Producer(mode, false), overlays);
        if (programs.localRead()) {
            ProgramAvailability.run(ProgramAvailability.Feature.LOCAL_READ, () -> {
                for (OitMode mode : OitMode.PRODUCERS) warmDraws(new Producer(mode, true), overlays);
            });
        }
        #endif
    }

    #if MC >= 26.4
    @Override
    public void warmInsertBounds(VkGraphicsPipeline.Subpass bounds) {
        if (!translucent()) return;
        for (var sources : TerrainOverlayPipelines.warmVariants()) {
            draws.warm(DrawKey.current(new Producer(OitMode.DEPTH_RANGE), sources)).subpassHandle(bounds);
        }
    }
    #elif MC >= 26.3
    @Override
    public void warmNative(VkNativeOitPass pass, @Nullable OitInsertMode insert) {
        var overlays = TerrainOverlayPipelines.warmVariants();
        warmShared(overlays, VkContext.mainColorFormat());
        if (!translucent()) return;
        for (int i = 0; i < pass.phaseCount(); i++) {
            var phase = pass.phase(i);
            var compatibility = pass.engineCompatibility(i);
            switch (phase) {
                case DEPTH_TERRAIN -> warmSubpass(new Producer(OitMode.DEPTH_RANGE, true), overlays, compatibility);
                case COEFFICIENT_TERRAIN, EVALUATE_TERRAIN -> {
                    if (insert == null) warmSubpass(new Producer(phase.mode(), true), overlays, compatibility);
                }
                case INSERT_TERRAIN -> warmSubpass(new Insert(insert), overlays, compatibility);
                default -> {
                }
            }
        }
    }

    private void warmSubpass(Program program, List<List<Identifier>> overlays,
                             VkGraphicsPipeline.Subpass compatibility) {
        for (var sources : overlays) draws.warm(DrawKey.current(program, sources)).subpassHandle(compatibility);
    }
    #endif

    // The opaque draws and the translucent compute; 26.4: the opaque draws' variants for the engine terrain pass.
    private void warmShared(List<List<Identifier>> overlays, int colorFormat
                            #if MC >= 26.4 , VkGraphicsPipeline.Subpass opaque #endif) {
        if (BackendConfig.INSTANCE.terrainMode().ownsOpaque() && programs.usesGpuTerrain()) {
            for (int layerIndex = 0; layerIndex < 2; layerIndex++) {
                boolean cutout = layerIndex != 0;
                var program = new Opaque(cutout, colorFormat);
                for (var sources : overlays) {
                    var draw = draws.warm(DrawKey.current(program, sources));
                    #if MC >= 26.4
                    draw.subpassHandle(opaque);
                    #endif
                }
            }
        }
        if (!translucent()) return;
        computes.warm(Compute.EMIT);
        computes.warm(Compute.GATHER);
        if (overlays.size() > 1) computes.warm(Compute.GATHER_RECEIVERS);
    }

    private boolean translucent() {
        return BackendConfig.INSTANCE.terrainMode().compositesTranslucent() && programs.usesGpuTranslucentTerrain();
    }

    private void warmDraws(Program program, List<List<Identifier>> overlays) {
        for (var sources : overlays) draws.warm(DrawKey.current(program, sources));
    }

    VkMeshPipeline opaquePipeline(boolean cutout, int colorFormat, List<Identifier> sources) {
        boolean linear = TerrainAtlasFilter.linear();
        boolean spherical = TerrainFog.spherical();
        var last = cutout ? lastCutout : lastSolid;
        if (last != null && last.matches(colorFormat, linear, spherical, sources)) {
            return last.pipeline();
        }

        var key = new DrawKey(new Opaque(cutout, colorFormat), linear, spherical, sources);
        var draw = new OpaqueDraw(key, draws.get(key));
        if (cutout) {
            lastCutout = draw;
        } else {
            lastSolid = draw;
        }
        return draw.pipeline();
    }

    #if MC >= 26.4
    VkMeshPipeline producerPipeline(OitMode mode, List<Identifier> sources) {
        return draws.get(DrawKey.current(new Producer(mode), sources));
    }
    #else
    VkMeshPipeline producerPipeline(OitMode mode, boolean localRead, List<Identifier> sources) {
        return draws.get(DrawKey.current(new Producer(mode, localRead), sources));
    }
    #endif

    VkMeshPipeline insertPipeline(OitInsertMode mode, List<Identifier> sources) {
        return draws.get(DrawKey.current(new Insert(mode), sources));
    }

    VkComputePipeline emitPipeline() {
        return computes.get(Compute.EMIT);
    }

    VkComputePipeline gatherPipeline(boolean receiverData) {
        return computes.get(receiverData ? Compute.GATHER_RECEIVERS : Compute.GATHER);
    }

    @Override
    public VkTerrainMeshDrawStrategy opaqueStrategy() {
        return new VkPrimaryTerrainRasterizer(this);
    }

    @Override
    public VkTerrainTranslucentMeshDrawStrategy translucentStrategy() {
        return new VkTranslucentTerrainRasterizer(this);
    }

    @Override
    public void delete() {
        lastSolid = null;
        lastCutout = null;
        draws.delete(VkMeshPipeline::delete);
        computes.delete(VkComputePipeline::delete);
    }

    private VkMeshPipeline buildDraw(DrawKey key) {
        return switch (key.program()) {
            case Opaque opaque -> buildOpaque(opaque, key);
            case Producer producer -> buildProducer(producer, key);
            case Insert insert -> buildInsert(insert, key);
        };
    }

    private VkMeshPipeline buildOpaque(Opaque opaque, DrawKey key) {
        var sources = key.sources();
        boolean cutout = opaque.cutout();
        boolean overlay = !sources.isEmpty();
        List<Binding> bindings = DRAW_BINDINGS;
        if (overlay) {
            bindings = withReceiver(DRAW_BINDINGS, TerrainOverlayPipelines.RECEIVER_BINDING, MESH);
            TerrainOverlayPipelines.vulkanLayouts(bindings, sources, MESH);
        }
        String fragment = overlay ? TerrainPipelines.assembleOverlay(cutout, key.linear(), sources, MESH_FRAGMENT)
                : TerrainPipelines.assembleFragment(cutout, key.linear(), MESH_FRAGMENT);
        String suffix = overlay ? "_overlay" : "";
        return pipeline(bindings, TASK_PUSH_BYTES,
                module("terrain/vk/task", "terrain/vk/task.task", Shaderc.shaderc_task_shader,
                        ShaderAssembly.NO_EXTRA),
                module("terrain/vk/mesh" + suffix, "terrain/vk/mesh.mesh", Shaderc.shaderc_mesh_shader,
                        overlay ? OVERLAY : ShaderAssembly.NO_EXTRA),
                fragmentModule((cutout ? "terrain_cutout" : "terrain_solid") + suffix, fragment),
                config(new int[]{opaque.colorFormat()}, new Blend[]{OPAQUE}, true));
    }

    #if MC >= 26.4
    // 26.4: built for the producer's vanilla OIT subpass, whose depth bounds and transmittance bins it reads as input
    // attachments.
    private VkMeshPipeline buildProducer(Producer producer, DrawKey key) {
        OitMode mode = producer.mode();
        Consumer<Compilation> extra = mode == OitMode.DEPTH_RANGE
                ? VkPrograms.LOCAL_READ.andThen(ctx -> ctx.define("_FLW_DEPTH_RANGE_LITE")) : VkPrograms.LOCAL_READ;
        return pipeline(pullBindings(PRODUCER_BINDINGS, key.sources()), 0, null,
                pullModule(mode == OitMode.DEPTH_RANGE, key.sources()),
                fragmentModule("translucent_oit_" + mode.name,
                        RenderPassShaders.assembleChunkOitFragment(mode, key.linear(), extra, key.sources())),
                config(VkOitPipelines.foldedFormats(mode), VkOitPipelines.foldedBlends(mode), false),
                VkNativeOitPass.engineSubpasses(mode, false).getFirst());
    }
    #else
    private static List<Binding> producerBindings(int oitRead) {
        return List.of(
                new Binding(2, SSBO, MESH), new Binding(3, SSBO, MESH), new Binding(4, SSBO, MESH),
                new Binding(10, SAMPLER, FRAG),
                new Binding(14, oitRead, FRAG), new Binding(15, SAMPLER, FRAG),
                new Binding(16, UBO, MESH), new Binding(18, UBO, FRAG), new Binding(20, UBO, FRAG),
                new Binding(21, UBO, MESH),
                new Binding(24, oitRead, FRAG), new Binding(25, oitRead, FRAG), new Binding(26, oitRead, FRAG),
                new Binding(27, oitRead, FRAG));
    }

    private VkMeshPipeline buildProducer(Producer producer, DrawKey key) {
        OitMode mode = producer.mode();
        boolean localRead = producer.localRead();
        Consumer<Compilation> extra = mode == OitMode.DEPTH_RANGE ? ctx -> ctx.define("_FLW_DEPTH_RANGE_LITE")
                : ShaderAssembly.NO_EXTRA;
        if (localRead) extra = extra.andThen(VkPrograms.LOCAL_READ);
        var bindings = localRead ? LOCAL_READ_BINDINGS : PRODUCER_BINDINGS;
        var targets = localRead
                ? config(VkOitPipelines.FOLDED_FORMATS, VkOitPipelines.foldedBlends(mode), false)
                .withLocalRead(VkOitPipelines.foldedLocations(mode), VkOitPipelines.FOLDED_INPUT_INDICES)
                : producerConfig(mode);
        return pipeline(pullBindings(bindings, key.sources()), 0, null,
                pullModule(mode == OitMode.DEPTH_RANGE, key.sources()),
                fragmentModule("translucent_oit_" + mode.name,
                        RenderPassShaders.assembleChunkOitFragment(mode, key.linear(), extra, key.sources())),
                targets);
    }
    #endif

    private VkMeshPipeline buildInsert(Insert insert, DrawKey key) {
        var bindings = new ArrayList<>(INSERT_BINDINGS);
        VkOitPipelines.mlabBindings(bindings, insert.mode());
        return pipeline(pullBindings(bindings, key.sources()), 0, null, pullModule(false, key.sources()),
                fragmentModule("translucent_mlab_" + insert.mode(), RenderPassShaders.assembleChunkMlabFragment(
                        insert.mode(), key.linear(), ShaderAssembly.NO_EXTRA, key.sources())),
                config(new int[0], new Blend[0], false));
    }

    private static List<Binding> pullBindings(List<Binding> base, List<Identifier> sources) {
        if (sources.isEmpty()) return base;
        var result = withReceiver(base, QUAD_RECEIVER_BINDING, MESH);
        TerrainOverlayPipelines.vulkanLayouts(result, sources, MESH);
        return result;
    }

    #if MC < 26.4
    private VkGraphicsPipeline.Config producerConfig(OitMode mode) {
        return config(VkOitPipelines.producerFormats(mode), VkOitPipelines.producerBlends(mode), false);
    }
    #endif

    private VkGraphicsPipeline.Config config(int[] colorFormats, Blend[] blends, boolean depthWrite) {
        return new VkGraphicsPipeline.Config(colorFormats, blends, true, depthWrite,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_BACK_BIT,
                programs.depthFormat());
    }

    #if MC >= 26.4
    private static VkMeshPipeline pipeline(List<Binding> bindings, int pushBytes, @Nullable ModuleSource task,
                                           ModuleSource mesh, ModuleSource fragment, VkGraphicsPipeline.Config config) {
        return pipeline(bindings, pushBytes, task, mesh, fragment, config, null);
    }

    // A failed warm-up build rejects its feature and the program set lives on: release what the build created.
    // base: the subpass a producer reading input attachments draws in; null: dynamic rendering.
    private static VkMeshPipeline pipeline(List<Binding> bindings, int pushBytes, @Nullable ModuleSource task,
                                           ModuleSource mesh, ModuleSource fragment, VkGraphicsPipeline.Config config,
                                           VkGraphicsPipeline.@Nullable Subpass base) {
    #else
    // A failed warm-up build rejects its feature and the program set lives on: release what the build created.
    private static VkMeshPipeline pipeline(List<Binding> bindings, int pushBytes, @Nullable ModuleSource task,
                                           ModuleSource mesh, ModuleSource fragment, VkGraphicsPipeline.Config config) {
    #endif
        long taskModule = 0L;
        long meshModule = 0L;
        long fragmentModule = 0L;
        VkDescriptorLayout layout = null;
        try {
            if (task != null) taskModule = task.compile();
            meshModule = mesh.compile();
            fragmentModule = fragment.compile();
            layout = new VkDescriptorLayout(bindings, pushBytes, pushBytes == 0 ? 0 : TASK);
            #if MC >= 26.4
            if (base != null) return new VkMeshPipeline(layout, taskModule, meshModule, fragmentModule, config, base);
            #endif
            return new VkMeshPipeline(layout, taskModule, meshModule, fragmentModule, config);
        } catch (Throwable failure) {
            if (layout != null) layout.delete();
            VkShaderCompiler.destroyModule(taskModule);
            VkShaderCompiler.destroyModule(meshModule);
            VkShaderCompiler.destroyModule(fragmentModule);
            throw failure;
        }
    }

    private static VkComputePipeline buildCompute(Compute compute) {
        return switch (compute) {
            case EMIT -> compute(EMIT_BINDINGS, module("terrain/vk/translucent/command_builder",
                    "terrain/vk/translucent/command_builder.comp", Shaderc.shaderc_compute_shader,
                    ctx -> ctx.define("_FLW_SECTION_VISIBILITY")));
            case GATHER -> compute(GATHER_BINDINGS, module("terrain/vk/translucent/gather",
                    "terrain/vk/translucent/gather.comp", Shaderc.shaderc_compute_shader, ShaderAssembly.NO_EXTRA));
            case GATHER_RECEIVERS -> compute(GATHER_RECEIVER_BINDINGS, module("terrain/vk/translucent/gather_receivers",
                    "terrain/vk/translucent/gather.comp", Shaderc.shaderc_compute_shader,
                    ctx -> ctx.define("_FLW_TERRAIN_RECEIVER_DATA")));
        };
    }

    private static VkComputePipeline compute(List<Binding> bindings, ModuleSource shader) {
        long module = 0L;
        VkDescriptorLayout layout = null;
        try {
            module = shader.compile();
            layout = new VkDescriptorLayout(bindings, 0, 0);
            return new VkComputePipeline(layout, module);
        } catch (Throwable failure) {
            if (layout != null) layout.delete();
            VkShaderCompiler.destroyModule(module);
            throw failure;
        }
    }

    private static ModuleSource pullModule(boolean depthRange, List<Identifier> sources) {
        boolean overlay = !sources.isEmpty();
        return module("terrain/vk/translucent/pull" + (depthRange ? "_depth_range" : "") + (overlay ? "_overlay" : ""),
                "terrain/vk/translucent/pull.mesh", Shaderc.shaderc_mesh_shader, ctx -> {
                    if (depthRange) ctx.define("_FLW_DEPTH_RANGE");
                    if (overlay) OVERLAY.accept(ctx);
                });
    }

    private static ModuleSource module(String name, String path, int shadercKind, Consumer<Compilation> defines) {
        return () -> VkShaderCompiler.compileModule(name, ShaderAssembly.assemble(ctx -> {
            MeshShaderPrep.applyGlobalDefines(ctx);
            ctx.requireExtension("GL_EXT_buffer_reference_uvec2");
            defines.accept(ctx);
        }, List.of(FlwPrograms.SOURCES.get(Identifier.fromNamespaceAndPath("meshlet", path)))), shadercKind);
    }

    private static ModuleSource fragmentModule(String name, String glsl) {
        return () -> VkShaderCompiler.compileModule(name,
                VkShaderTransform.toVulkan(glsl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
    }

    @FunctionalInterface
    private interface ModuleSource {
        long compile();
    }

    private enum Compute {
        EMIT,
        GATHER,
        GATHER_RECEIVERS
    }

    private sealed interface Program {
    }

    private record Opaque(boolean cutout, int colorFormat) implements Program {
    }

    private record OpaqueDraw(DrawKey key, VkMeshPipeline pipeline) {
        boolean matches(int colorFormat, boolean linear, boolean spherical, List<Identifier> sources) {
            return ((Opaque) key.program()).colorFormat() == colorFormat && key.linear() == linear
                    && key.spherical() == spherical && (key.sources() == sources || key.sources().equals(sources));
        }
    }

    #if MC >= 26.4
    private record Producer(OitMode mode) implements Program {
    }
    #else
    private record Producer(OitMode mode, boolean localRead) implements Program {
    }
    #endif

    private record Insert(OitInsertMode mode) implements Program {
    }

    /**
     * {@code spherical}: the fog shape every program's assembly reads from {@link TerrainFog}.
     */
    private record DrawKey(Program program, boolean linear, boolean spherical, List<Identifier> sources) {
        static DrawKey current(Program program, List<Identifier> sources) {
            return new DrawKey(program, TerrainAtlasFilter.linear(), TerrainFog.spherical(), sources);
        }
    }
}
