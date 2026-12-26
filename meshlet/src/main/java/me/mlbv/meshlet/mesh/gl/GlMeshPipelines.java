// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock
package me.mlbv.meshlet.mesh.gl;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.TerrainMode;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.GlMeshTerrainPrograms;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.compile.WarmupCache;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
#endif
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainFog;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainTranslucentMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainVertexFormat;
import dev.engine_room.flywheel.backend.gl.shader.MeshGlPrograms;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import me.mlbv.meshlet.mesh.shared.MeshShaderPrep;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL20C;
#if MC >= 26.4
import org.lwjgl.opengl.GL41C;
#endif
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.NVMeshShader;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

// Programs assemble through flywheel's shared Compilation pipeline and link as raw multi-stage NV GL programs, which
// the program harness and the native batch do not cover.
public final class GlMeshPipelines implements GlMeshTerrainPrograms {
    private static final String TAG = "gl_mesh_shader";
    private static final String GUEST_TAG = "iris_mesh_shader";

    private final WarmupCache<Globals, Integer> commandBuilders = new WarmupCache<>(_ -> buildCommandBuilder());
    private final WarmupCache<OpaqueKey, Opaque> opaquePrograms = new WarmupCache<>(GlMeshPipelines::buildOpaque);
    private final WarmupCache<GatherKey, Gather> gathers = new WarmupCache<>(GlMeshPipelines::buildGather);
    private final WarmupCache<WaveletKey, Wavelet> wavelets = new WarmupCache<>(GlMeshPipelines::buildWavelet);
    // The shader-pack guest's command passes, keyed by the vertex stride they address.
    private final WarmupCache<Integer, Converter> converters = new WarmupCache<>(GlMeshPipelines::buildConverter);
    private final WarmupCache<Integer, Recovery> recoveries = new WarmupCache<>(GlMeshPipelines::buildRecovery);
    private final WarmupCache<Integer, Integer> compactors = new WarmupCache<>(GlMeshPipelines::buildCompactor);

    @Override
    public void warm() {
        Identifier backend = Backend.REGISTRY.getIdOrThrow(BackendManager.currentBackend());
        TerrainMode terrain = BackendConfig.INSTANCE.terrainMode();
        if (Backends.GL_MESH_SHADER_ID.equals(backend)) {
            warmNative(terrain);
        } else if (Backends.IRIS_MESH_SHADER_ID.equals(backend)) {
            warmGuest(terrain);
        }
    }

    private void warmNative(TerrainMode terrain) {
        Globals globals = Globals.current();
        List<List<Identifier>> overlays = TerrainOverlayPipelines.warmVariants();
        if (terrain.ownsOpaque()) {
            commandBuilders.warm(globals);
            // Vanilla filtering can change without another warm-up. Linear filtering overrides RGSS.
            int base = MeshFeatureConfig.baseKey();
            int rgss = MeshFeatureConfig.rgssKey(base);
            warmOpaque(globals, base, overlays);
            if (rgss != base) warmOpaque(globals, rgss, overlays);
        }
        // Insert OIT frames draw translucent terrain through the MDI producers.
        if (terrain.compositesTranslucent() && OitConfig.resolveInsertMode() == null) {
            boolean linear = TerrainAtlasFilter.linear();
            for (List<Identifier> sources : overlays) {
                gathers.warm(new GatherKey(globals, !sources.isEmpty()));
                wavelets.warm(new WaveletKey(globals, linear, sources));
            }
        }
    }

    private void warmOpaque(Globals globals, int features, List<List<Identifier>> overlays) {
        for (var sources : overlays) opaquePrograms.warm(new OpaqueKey(globals, features, sources));
    }

    private void warmGuest(TerrainMode terrain) {
        int stride = TerrainVertexFormat.strideBytes();
        converters.warm(stride);
        if (terrain.ownsOpaque()) {
            recoveries.warm(stride);
            if (GuestTerrainGate.CACHE_RECOVERY) compactors.warm(stride);
        }
    }

    @Override
    public TerrainMeshDrawStrategy opaqueStrategy() {
        return new GlPrimaryTerrainRasterizer(this);
    }

    @Override
    public TerrainTranslucentMeshDrawStrategy translucentStrategy() {
        return new GlTranslucentTerrainRasterizer(this);
    }

    #if MC < 26.3
    @Override
    public TerrainMeshDrawStrategy guestStrategy() {
        return new IrisTerrainRasterizer(this);
    }
    #endif

    int commandBuilder() {
        return commandBuilders.get(Globals.current());
    }

    Opaque opaque() {
        return opaquePrograms.get(new OpaqueKey(Globals.current(), MeshFeatureConfig.currentKey(),
                TerrainOverlayDraw.sources()));
    }

    Gather gather() {
        return gathers.get(new GatherKey(Globals.current(), !TerrainOverlayDraw.isEmpty()));
    }

    Wavelet wavelet() {
        return wavelets.get(new WaveletKey(Globals.current(), TerrainAtlasFilter.linear(), TerrainOverlayDraw.sources()));
    }

    Converter converter() {
        return converters.get(TerrainVertexFormat.strideBytes());
    }

    Recovery recovery() {
        return recoveries.get(TerrainVertexFormat.strideBytes());
    }

    int compactor() {
        return compactors.get(TerrainVertexFormat.strideBytes());
    }

    private static int buildCommandBuilder() {
        int shader = compile(GL43C.GL_COMPUTE_SHADER, "terrain/gl/command_buffer_builder.comp", ShaderAssembly.NO_EXTRA);
        try {
            return link(TAG, "command_builder", shader);
        } finally {
            GL20C.glDeleteShader(shader);
        }
    }

    private static Opaque buildOpaque(OpaqueKey key) {
        int features = key.features();
        List<Identifier> overlays = key.overlays();
        boolean overlay = !overlays.isEmpty();
        Consumer<Compilation> stages = ctx -> {
            MeshFeatureConfig.applyFeatureDefines(ctx, features);
            if (overlay) {
                ctx.define("_FLW_TERRAIN_OVERLAY");
                ctx.define("_FLW_TERRAIN_EXPLICIT_VARYINGS");
            }
        };
        Consumer<Compilation> fragment = stages.andThen(ctx -> {
            MeshFeatureConfig.applyFragExtensions(ctx, features);
            if (overlay) {
                ctx.define("main", "_flw_terrainBase");
                ctx.define("_FLW_TERRAIN_BLOCK_INPUT");
                ctx.define("_flw_terrainPosition", "v_in.terrainPosition");
                ctx.define("_flw_terrainReceiver", "v_in.terrainReceiver");
            }
        });
        List<SourceComponent> tail = overlay ? TerrainOverlayPipelines.tail(overlays) : List.of();
        int task = 0, mesh = 0, solidFragment = 0, cutoutFragment = 0, solid = 0;
        try {
            task = compile(NVMeshShader.GL_TASK_SHADER_NV, "terrain/gl/task.task", stages);
            mesh = compile(NVMeshShader.GL_MESH_SHADER_NV, "terrain/gl/mesh.mesh", stages);
            solidFragment = compile(GL20C.GL_FRAGMENT_SHADER, "terrain/gl/frag.frag",
                    fragment.andThen(ctx -> ctx.define("MESHLET_SOLID_PASS")), List.of(), tail);
            cutoutFragment = compile(GL20C.GL_FRAGMENT_SHADER, "terrain/gl/frag.frag", fragment, List.of(), tail);
            solid = link(TAG, "terrain_solid", task, mesh, solidFragment);
            return new Opaque(solid, link(TAG, "terrain_cutout", task, mesh, cutoutFragment));
        } catch (Throwable failure) {
            deletePrograms(solid);
            throw failure;
        } finally {
            deleteShaders(task, mesh, solidFragment, cutoutFragment);
        }
    }

    private static Gather buildGather(GatherKey key) {
        Consumer<Compilation> defines = receiverDefines(key.receivers());
        int builder = 0, gather = 0, builderProgram = 0;
        try {
            builder = compile(GL43C.GL_COMPUTE_SHADER, "terrain/gl/translucent_command_buffer_builder.comp", defines);
            gather = compile(GL43C.GL_COMPUTE_SHADER, "terrain/gl/translucent_gather.comp", defines);
            builderProgram = link(TAG, "translucent_command_builder", builder);
            return new Gather(builderProgram, link(TAG, "translucent_gather", gather));
        } catch (Throwable failure) {
            deletePrograms(builderProgram);
            throw failure;
        } finally {
            deleteShaders(builder, gather);
        }
    }

    private static Wavelet buildWavelet(WaveletKey key) {
        boolean receivers = !key.overlays().isEmpty();
        List<SourceComponent> prelude = receivers ? TerrainOverlayPipelines.prelude(key.overlays(), "0.1") : List.of();
        int vertex = 0, depthRange = 0, coefficients = 0, evaluate = 0, depthRangeProgram = 0, coefficientsProgram = 0;
        try {
            vertex = compile(GL20C.GL_VERTEX_SHADER, "terrain/gl/translucent_pull.vert", receiverDefines(receivers));
            depthRange = compileWavelet(OitMode.DEPTH_RANGE, key.linear(), receivers, prelude);
            coefficients = compileWavelet(OitMode.GENERATE_COEFFICIENTS, key.linear(), receivers, prelude);
            evaluate = compileWavelet(OitMode.EVALUATE, key.linear(), receivers, prelude);
            depthRangeProgram = link(TAG, "translucent_depth_range", vertex, depthRange);
            coefficientsProgram = link(TAG, "translucent_coefficients", vertex, coefficients);
            #if MC >= 26.4
            bindDepthBinInputs(coefficientsProgram);
            return new Wavelet(depthRangeProgram, coefficientsProgram,
                    bindDepthBinInputs(link(TAG, "translucent_evaluate", vertex, evaluate)));
            #else
            return new Wavelet(depthRangeProgram, coefficientsProgram,
                    link(TAG, "translucent_evaluate", vertex, evaluate));
            #endif
        } catch (Throwable failure) {
            deletePrograms(depthRangeProgram, coefficientsProgram);
            throw failure;
        } finally {
            deleteShaders(vertex, depthRange, coefficients, evaluate);
        }
    }

    private static int compileWavelet(OitMode mode, boolean linear, boolean receivers, List<SourceComponent> prelude) {
        return compile(GL20C.GL_FRAGMENT_SHADER, "terrain/gl/translucent_frag.frag",
                receiverDefines(receivers).andThen(ctx -> {
                    ctx.define(mode.define);
                    #if MC < 26.4
                    if (OitConfig.coefficientArray()) {
                        ctx.define("_FLW_COEFF_ARRAY");
                    }
                    #endif
                    if (linear) {
                        ctx.define(TerrainAtlasFilter.LINEAR_DEFINE);
                    }
                }), prelude, List.of());
    }

    #if MC >= 26.4
    // 26.4: oit_producer.glsl declares vanilla's depth-bin inputs without bindings; a program lacking one ignores it.
    private static int bindDepthBinInputs(int program) {
        GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, DepthBinOit.DEPTH_BOUNDS_SAMPLER),
                GlTranslucentTerrainRasterizer.UNIT_DEPTH_RANGE);
        GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, DepthBinOit.BINS0),
                GlTranslucentTerrainRasterizer.UNIT_COEFF0);
        GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, DepthBinOit.BINS1),
                GlTranslucentTerrainRasterizer.UNIT_COEFF0 + 1);
        return program;
    }
    #endif

    // Overlay receiver data rides every translucent stage, from the gather through the vertex pull to the fragment.
    private static Consumer<Compilation> receiverDefines(boolean receivers) {
        return receivers ? ctx -> {
            ctx.define("_FLW_TERRAIN_OVERLAY");
            ctx.define("_FLW_TERRAIN_RECEIVER_DATA");
            ctx.define("_FLW_TERRAIN_EXPLICIT_VARYINGS");
        } : ShaderAssembly.NO_EXTRA;
    }

    private static Converter buildConverter(int stride) {
        int program = guestProgram("iris/terrain/convert.comp", "convert terrain commands", stride, false);
        return new Converter(program, GL20C.glGetUniformLocation(program, "_flw_quadsPerTask"));
    }

    private static Recovery buildRecovery(int stride) {
        int program = guestProgram(GuestTerrainGate.CACHE_RECOVERY ? "iris/terrain/recovery_cached.comp"
                : "iris/terrain/recovery.comp", "filter terrain recovery", stride, true);
        return new Recovery(program, GL20C.glGetUniformLocation(program, "_flw_quadsPerTask"),
                GL20C.glGetUniformLocation(program, "_flw_runIndex"),
                GL20C.glGetUniformLocation(program, "_flw_taskDepth"));
    }

    private static int buildCompactor(int stride) {
        return guestProgram("iris/terrain/compact.comp", "compact terrain recovery", stride, true);
    }

    private static int guestProgram(String path, String name, int stride, boolean subgroups) {
        String source = ShaderAssembly.assemble(ctx -> {
            ctx.requireExtension("GL_NV_gpu_shader5");
            ctx.requireExtension("GL_NV_shader_buffer_load");
            if (subgroups) {
                ctx.requireExtension("GL_KHR_shader_subgroup_basic");
                ctx.requireExtension("GL_KHR_shader_subgroup_arithmetic");
            }
            ctx.define("_FLW_VERTEX_WORDS", Integer.toString(stride / Integer.BYTES));
            if (GuestTerrainGate.CACHE_RECOVERY) ctx.define("_FLW_CACHE_RECOVERY");
        }, List.of(FlwPrograms.SOURCES.get(meshletId(path))));
        int shader = compile(GUEST_TAG, GL43C.GL_COMPUTE_SHADER, name, source);
        try {
            int program = link(GUEST_TAG, name, shader);
            GL20C.glDetachShader(program, shader);
            return program;
        } finally {
            GL20C.glDeleteShader(shader);
        }
    }

    private static int compile(int glType, String path, Consumer<Compilation> defines) {
        return compile(glType, path, defines, List.of(), List.of());
    }

    // Assembles #version, config-global defines and this stage's defines ahead of meshlet's include-resolved body
    // (its own #version stripped -- Compilation emits it).
    private static int compile(int glType, String path, Consumer<Compilation> defines, List<SourceComponent> prelude,
                               List<SourceComponent> tail) {
        var roots = new ArrayList<>(prelude);
        roots.add(FlwPrograms.SOURCES.get(meshletId(path)));
        roots.addAll(tail);
        String source = ShaderAssembly.assemble(ctx -> {
            MeshShaderPrep.applyGlobalDefines(ctx);
            defines.accept(ctx);
        }, roots);
        return compile(TAG, glType, path, source);
    }

    private static int compile(String tag, int glType, String name, String source) {
        int shader = MeshGlPrograms.compileShader(tag, glType, name, source);
        if (shader == 0) throw new BackendUnavailableException("[" + tag + "] " + name + " did not compile");
        return shader;
    }

    private static int link(String tag, String name, int... shaders) {
        int program = MeshGlPrograms.linkProgram(tag, name, shaders);
        if (program == 0) throw new BackendUnavailableException("[" + tag + "] " + name + " did not link");
        return program;
    }

    // A zero name is ignored.
    private static void deleteShaders(int... shaders) {
        for (int shader : shaders) GL20C.glDeleteShader(shader);
    }

    // A failed build rejects its feature while the program set lives on, so it releases the programs it linked. A zero
    // name is ignored.
    private static void deletePrograms(int... programs) {
        for (int program : programs) GL20C.glDeleteProgram(program);
    }

    private static Identifier meshletId(String path) {
        return Identifier.fromNamespaceAndPath("meshlet", path);
    }

    @Override
    public void delete() {
        commandBuilders.delete(GL20C::glDeleteProgram);
        opaquePrograms.delete(Opaque::delete);
        gathers.delete(Gather::delete);
        wavelets.delete(Wavelet::delete);
        converters.delete(converter -> GL20C.glDeleteProgram(converter.program()));
        recoveries.delete(recovery -> GL20C.glDeleteProgram(recovery.program()));
        compactors.delete(GL20C::glDeleteProgram);
    }

    // MeshShaderPrep's global defines: the arena's vertex layout and the fog shape.
    private record Globals(boolean extendedVertex, boolean sphericalFog) {
        static Globals current() {
            return new Globals(TerrainVertexFormat.extended(), TerrainFog.spherical());
        }
    }

    private record OpaqueKey(Globals globals, int features, List<Identifier> overlays) {
    }

    private record GatherKey(Globals globals, boolean receivers) {
    }

    private record WaveletKey(Globals globals, boolean linear, List<Identifier> overlays) {
    }

    record Opaque(int solid, int cutout) {
        int program(boolean cutout) {
            return cutout ? this.cutout : solid;
        }

        private void delete() {
            GL20C.glDeleteProgram(solid);
            GL20C.glDeleteProgram(cutout);
        }
    }

    record Gather(int builder, int gather) {
        private void delete() {
            GL20C.glDeleteProgram(builder);
            GL20C.glDeleteProgram(gather);
        }
    }

    record Wavelet(int depthRange, int coefficients, int evaluate) {
        int program(OitMode mode) {
            return switch (mode) {
                case DEPTH_RANGE -> depthRange;
                case GENERATE_COEFFICIENTS -> coefficients;
                case EVALUATE -> evaluate;
                case OFF -> throw new IllegalArgumentException("No wavelet producer for " + mode);
            };
        }

        private void delete() {
            GL20C.glDeleteProgram(depthRange);
            GL20C.glDeleteProgram(coefficients);
            GL20C.glDeleteProgram(evaluate);
        }
    }

    // Uniform locations beside each program.
    record Converter(int program, int quadsPerTask) {
    }

    record Recovery(int program, int quadsPerTask, int runIndex, int taskDepth) {
    }
}
