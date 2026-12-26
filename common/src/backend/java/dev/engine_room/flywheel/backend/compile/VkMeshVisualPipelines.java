package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.*;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.*;
import dev.engine_room.flywheel.lib.material.LightShaders;
import dev.engine_room.flywheel.lib.material.StandardMaterialShaders;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.*;

import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pipelines for the {@code vk_mesh_shader} VISUAL tier: per-{@link InstanceType} EXT task+mesh+frag pipelines plus
 * the command-builder compute. The fragments are the SHARED meshvisual fragments run through {@link VkShaderTransform}.
 */
public final class VkMeshVisualPipelines {
    public static final int PUSH_BYTES = 48;
    public static final int COMMAND_STRIDE = 12;
    private static final int TASK = EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT;
    private static final int MESH = EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
    private static final int FRAG = VK10.VK_SHADER_STAGE_FRAGMENT_BIT;
    private static final int COMP = VK10.VK_SHADER_STAGE_COMPUTE_BIT;
    private static final int SSBO = VkDescriptorLayout.TYPE_STORAGE_BUFFER;
    private static final int UBO = VkDescriptorLayout.TYPE_UNIFORM_BUFFER;
    private static final int SAMPLER = VkDescriptorLayout.TYPE_COMBINED_IMAGE_SAMPLER;
    private static final List<VkDescriptorLayout.Binding> BUILDER_BINDINGS = List.of(
            new VkDescriptorLayout.Binding(4, SSBO, COMP), new VkDescriptorLayout.Binding(15, SSBO, COMP));
    private static final List<VkDescriptorLayout.Binding> CRUMBLING_BINDINGS = List.of(
            new VkDescriptorLayout.Binding(1, SSBO, MESH), new VkDescriptorLayout.Binding(5, SSBO, FRAG),
            new VkDescriptorLayout.Binding(6, SSBO, FRAG), new VkDescriptorLayout.Binding(9, UBO, MESH | FRAG),
            new VkDescriptorLayout.Binding(10, SAMPLER, FRAG), new VkDescriptorLayout.Binding(11, SAMPLER, FRAG),
            new VkDescriptorLayout.Binding(12, SAMPLER, FRAG), new VkDescriptorLayout.Binding(13, SAMPLER, FRAG),
            new VkDescriptorLayout.Binding(16, UBO, MESH), new VkDescriptorLayout.Binding(17, UBO, FRAG),
            new VkDescriptorLayout.Binding(18, UBO, FRAG), new VkDescriptorLayout.Binding(19, UBO, FRAG),
            new VkDescriptorLayout.Binding(22, UBO, FRAG));
    private static final VkDescriptorLayout.Binding CRUMBLING_HEAP =
            new VkDescriptorLayout.Binding(BufferBindings.HEAP_DRAW, SSBO, MESH);
    private static final VkDescriptorLayout.Binding HEAP =
            new VkDescriptorLayout.Binding(BufferBindings.HEAP_DRAW, SSBO, TASK | MESH);
    private final VkDrawPipelines solid = new VkDrawPipelines(VkMeshVisualPipelines::requestSolid);
    private final Map<CrumblingKey, ProgramVersions<VkAsyncBuilds.Build<?>>> crumbling = new HashMap<>();
    private final Map<OitGroupKey, ProgramVersions<VkAsyncBuilds.Build<?>[]>> oit = new HashMap<>();
    private final Map<MlabKey, ProgramVersions<VkAsyncBuilds.Build<?>>> mlab = new HashMap<>();
    private VkComputePipeline builder;

    private static List<VkDescriptorLayout.Binding> drawBindings(boolean oit, boolean localRead, LightShader _,
                                                                 MaterialShaders shaders, boolean bindless,
                                                                 boolean heap) {
        int frameStages = shaders.vertexSource().equals(StandardMaterialShaders.LINE.vertexSource())
                ? TASK | MESH : TASK;
        List<VkDescriptorLayout.Binding> b = new ArrayList<>(List.of(
                new VkDescriptorLayout.Binding(1, SSBO, TASK | MESH),
                new VkDescriptorLayout.Binding(2, SSBO, TASK | MESH),
                new VkDescriptorLayout.Binding(4, SSBO, TASK | MESH), new VkDescriptorLayout.Binding(5, SSBO, FRAG),
                new VkDescriptorLayout.Binding(6, SSBO, FRAG), new VkDescriptorLayout.Binding(7, SSBO, TASK | MESH),
                new VkDescriptorLayout.Binding(8, UBO, frameStages),
                new VkDescriptorLayout.Binding(9, UBO, MESH | FRAG),
                new VkDescriptorLayout.Binding(16, UBO, MESH), new VkDescriptorLayout.Binding(17, UBO, FRAG),
                new VkDescriptorLayout.Binding(18, UBO, FRAG), new VkDescriptorLayout.Binding(19, UBO, FRAG),
                new VkDescriptorLayout.Binding(22, UBO, MESH | FRAG),
                new VkDescriptorLayout.Binding(23, SAMPLER, TASK)));
        if (heap) b.add(HEAP);
        if (!bindless) {
            b.add(new VkDescriptorLayout.Binding(10, SAMPLER, FRAG));
            b.add(new VkDescriptorLayout.Binding(11, SAMPLER, FRAG));
            b.add(new VkDescriptorLayout.Binding(12, SAMPLER, FRAG));
        }
        #if MC >= 26.4
        // 26.4: depth-bin producers read vanilla's input attachments only.
        if (oit) {
            b.add(new VkDescriptorLayout.Binding(14, VkDescriptorLayout.TYPE_INPUT_ATTACHMENT, FRAG));
            b.add(new VkDescriptorLayout.Binding(24, VkDescriptorLayout.TYPE_INPUT_ATTACHMENT, FRAG));
            b.add(new VkDescriptorLayout.Binding(25, VkDescriptorLayout.TYPE_INPUT_ATTACHMENT, FRAG));
        }
        #else
        if (oit) {
            int oitRead = localRead ? VkDescriptorLayout.TYPE_INPUT_ATTACHMENT : SAMPLER;
            if (localRead || !bindless) {
                b.add(new VkDescriptorLayout.Binding(14, oitRead, FRAG));
                for (int i = 0; i < 4; i++) {
                    b.add(new VkDescriptorLayout.Binding(24 + i, oitRead, FRAG));
                }
            }
            if (!bindless) {
                b.add(new VkDescriptorLayout.Binding(15, SAMPLER, FRAG));
            }
        }
        #endif
        return b;
    }

    /**
     * The limit the heap exceeds in a layout that fits without it, or null.
     */
    static @Nullable String heapLimit(boolean bindless) {
        String limit = HeapSupport.addedLimit(CRUMBLING_BINDINGS, CRUMBLING_HEAP, PUSH_BYTES, MESH, false);
        if (limit != null) return limit;
        var layouts = new ArrayList<List<VkDescriptorLayout.Binding>>();
        for (var shaders : List.of(StandardMaterialShaders.DEFAULT, StandardMaterialShaders.LINE)) {
            layouts.add(drawBindings(false, false, LightShaders.SMOOTH, shaders, bindless, false));
            layouts.add(drawBindings(true, false, LightShaders.SMOOTH, shaders, bindless, false));
            layouts.add(drawBindings(true, true, LightShaders.SMOOTH, shaders, bindless, false));
            for (OitInsertMode mode : OitInsertMode.values()) {
                var insert = drawBindings(false, false, LightShaders.SMOOTH, shaders, bindless, false);
                VkOitPipelines.mlabBindings(insert, mode);
                layouts.add(insert);
                #if MC < 26.3
                var emission = new ArrayList<>(insert);
                VkOitPipelines.mlabLayerBindings(emission);
                layouts.add(emission);
                #endif
            }
        }
        for (var layout : layouts) {
            limit = HeapSupport.addedLimit(layout, HEAP, PUSH_BYTES, TASK | MESH, bindless);
            if (limit != null) return limit;
        }
        return null;
    }

    private static String meshSource(MeshKey key, DebugMode debug, boolean bindless) {
        return MeshVisualShaders.assembleVkMesh(key.type(), key.shaders()
                                                               .vertexSource(),
                (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA)
                        .andThen(MeshVisualShaders.clipExtra(key.type()))
                        .andThen(RenderPassShaders.debugExtra(debug))
                        .andThen(embeddedExtra(key.embedded()))
                        .andThen(key.shaders().vertexSource().equals(StandardMaterialShaders.LINE.vertexSource())
                                ? ctx -> ctx.define("FLW_LINE_VK_MESH") : ShaderAssembly.NO_EXTRA));
    }

    private static long compileMesh(String source, DebugMode debug) {
        return VkShaderCompiler.compileModule("meshvisual_vk_mesh" + (debug == DebugMode.OFF ? "" : "_debug"), source,
                Shaderc.shaderc_mesh_shader);
    }

    private static Consumer<Compilation> embeddedExtra(boolean embedded) {
        return embedded ? RenderPassShaders.EMBEDDED : ShaderAssembly.NO_EXTRA;
    }

    private static Consumer<Compilation> fragmentExtra(MeshKey mesh, DebugMode debug, boolean emission,
                                                       boolean bindless) {
        return (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA)
                .andThen(MeshVisualShaders.VK_MESH_F16)
                .andThen(MeshVisualShaders.clipExtra(mesh.type()))
                .andThen(RenderPassShaders.debugExtra(debug))
                .andThen(emission ? RenderPassShaders.EMISSION_PRODUCER : ShaderAssembly.NO_EXTRA)
                .andThen(embeddedExtra(mesh.embedded()));
    }

    private static long compileTask(String source) {
        return VkPrograms.optional(ProgramAvailability.Feature.MESH,
                () -> VkShaderCompiler.compileModule("meshvisual_vk_task", source, Shaderc.shaderc_task_shader));
    }

    private static boolean bindless() {
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        if (bindless) VkBindlessTable.setLayoutHandle();
        return bindless;
    }

    private static VkAsyncBuilds.Build<?> build(ProgramGeneration generation, Supplier<VkMeshPipeline> create) {
        return VkAsyncBuilds.request(() -> new Selection(create.get(), generation), result -> result.pipeline().delete());
    }

    private static <K> @Nullable Selection select(Map<K, ProgramVersions<VkAsyncBuilds.Build<?>>> versions, K key,
                                                  ProgramGeneration current,
                                                  BiFunction<? super K, ProgramGeneration, VkAsyncBuilds.Build<?>> request) {
        var entry = versions.computeIfAbsent(key, _ -> new ProgramVersions<>(VkAsyncBuilds.TRACKER));
        var build = entry.selectWithGeneration(current, key, request);
        return build == null ? null : (Selection) build.result();
    }

    /**
     * A built pipeline and the generation it covers; per instance type, so only its material registries bound it.
     */
    public record Selection(VkMeshPipeline pipeline, ProgramGeneration generation) {
    }

    private static long compileFragment(String glSource, String name) {
        String vk = VkShaderTransform.toVulkan(glSource, VkShaderTransform.Stage.FRAGMENT);
        return VkShaderCompiler.compileModule(name, vk, VkShaderCompiler.KIND_FRAGMENT);
    }

    private static void destroyModules(long... modules) {
        VkDevice device = VkContext.vkDevice();
        for (long module : modules) {
            if (module != 0L) {
                VK10.vkDestroyShaderModule(device, module, null);
            }
        }
    }

    public static long deviceAddress(long vkBuffer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferDeviceAddressInfo info = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(vkBuffer);
            return VK12.vkGetBufferDeviceAddress(VkContext.vkDevice(), info);
        }
    }

    /**
     * Null until built; builds it.
     */
    public @Nullable VkMeshPipeline crumblingPipeline(InstanceType<?> type, int colorFormat, int depthFormat) {
        var key = new CrumblingKey(type, FrameUniforms.debugMode(), BackendConfig.INSTANCE.lightSmoothness(),
                colorFormat, depthFormat);
        var selection = select(crumbling, key, ProgramGeneration.NONE, VkMeshVisualPipelines::requestCrumbling);
        return selection == null ? null : selection.pipeline();
    }

    private static VkAsyncBuilds.Build<?> requestCrumbling(CrumblingKey k, ProgramGeneration generation) {
        var debug = RenderPassShaders.debugExtra(k.debug());
        String meshSource = MeshVisualShaders.assembleVkCrumblingMesh(k.type(), debug);
        String fsGl = MeshVisualShaders.assembleCrumblingFragment(k.smoothness(), debug);
        String debugName = k.debug() == DebugMode.OFF ? "" : "_debug";
        #if MC >= 26.4
        var main = VkUberPipelines.mainSubpass();
        #endif
        return build(generation, () -> {
            long mesh = 0;
            long frag = 0;
            VkDescriptorLayout layout = null;
            try {
                mesh = VkShaderCompiler.compileModule("meshvisual_vk_crumbling_mesh" + debugName, meshSource,
                        Shaderc.shaderc_mesh_shader);
                frag = compileFragment(fsGl, "meshvisual_vk_crumbling_frag" + debugName);
                List<VkDescriptorLayout.Binding> b = new ArrayList<>(CRUMBLING_BINDINGS);
                if (!k.type().structs().isEmpty()) b.add(CRUMBLING_HEAP);
                layout = new VkDescriptorLayout(b, PUSH_BYTES, MESH);
                var pipeline = new VkMeshPipeline(layout, 0L, mesh, frag, producerConfig(new int[]{k.colorFormat()},
                        new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.crumbling()}, k.depthFormat()));
                #if MC >= 26.4
                pipeline.subpassHandle(main);
                #endif
                return pipeline;
            } catch (Throwable ex) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(mesh, frag);
                if (ex instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.Feature.MESH, failure);
                }
                throw ex;
            }
        });
    }

    /**
     * The newest built solid pipeline, null before the first; builds the current generation's. {@code embedded}: the
     * {@link RenderPassShaders#readsEmbedded} variant of an embedded run.
     */
    public @Nullable Selection solidPipeline(InstanceType<?> type, Material material, boolean embedded,
                                             int colorFormat, int depthFormat) {
        var build = solid.select(type, material, embedded, BackendConfig.INSTANCE.lightSmoothness(), colorFormat,
                depthFormat, ProgramGeneration.current().materials());
        return build == null ? null : (Selection) build.result();
    }

    private static VkAsyncBuilds.Build<?> requestSolid(VkDrawPipelines.Key key, ProgramGeneration generation) {
        boolean bindless = bindless();
        var meshKey = new MeshKey(key.type(), key.materialShaders(), key.embedded());
        String taskSource = MeshVisualShaders.assembleVkTask(key.type());
        String meshSource = meshSource(meshKey, key.debug(), bindless);
        String fsGl = MeshVisualShaders.assembleFragment(key.light(), key.materialShaders().fragmentSource(),
                key.smoothness(), fragmentExtra(meshKey, key.debug(), false, bindless));
        List<VkDescriptorLayout.Binding> bindings = drawBindings(false, false, key.light(), key.materialShaders(),
                bindless, !key.type().structs().isEmpty());
        #if MC >= 26.4
        var main = VkUberPipelines.mainSubpass();
        #endif
        return build(generation, () -> {
            long task = 0;
            long mesh = 0;
            long frag = 0;
            VkDescriptorLayout layout = null;
            try {
                task = compileTask(taskSource);
                mesh = compileMesh(meshSource, key.debug());
                frag = compileFragment(fsGl, "meshvisual_vk_frag"
                        + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug().getSerializedName()));
                layout = new VkDescriptorLayout(bindings, PUSH_BYTES, TASK | MESH, bindless);
                var pipeline = new VkMeshPipeline(layout, task, mesh, frag, VkGraphicsPipeline.material(
                        VkGraphicsPipeline.Vertex.NONE, key.colorFormat(), key.depthFormat(), key.blend()));
                #if MC >= 26.4
                pipeline.subpassHandle(main);
                #endif
                return pipeline;
            } catch (Throwable ex) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(task, mesh, frag);
                if (ex instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(bindless ? ProgramAvailability.Feature.BINDLESS
                            : ProgramAvailability.Feature.MESH, failure);
                }
                throw ex;
            }
        });
    }

    /**
     * {@code (mode, folded)}'s wavelet producer from the newest generation whose every producer the chain draws is
     * built (they draw together), null before the first; builds the current generation's.
     */
    public @Nullable Selection oitPipeline(InstanceType<?> type, Material material, boolean embedded, OitMode mode,
                                           int depthFormat, boolean folded) {
        var key = new OitGroupKey(OitKey.of(type, material, embedded), OitTransparency.additive(material),
                VkPrograms.get().localRead(), depthFormat);
        var entry = oit.computeIfAbsent(key, _ -> new ProgramVersions<>(VkAsyncBuilds.GROUP));
        var group = entry.selectWithGeneration(ProgramGeneration.current().materials(), key,
                VkMeshVisualPipelines::requestOitGroup);
        return group == null ? null : (Selection) group[mode.ordinal() * 2 + (folded ? 1 : 0)].result();
    }

    // Mirrors ShaderWarmup.warmVk: additive draws only in the emission pass, which never folds; otherwise local read
    // folds every mode, plus unfolded split instance bounds.
    private static VkAsyncBuilds.Build<?>[] requestOitGroup(OitGroupKey key, ProgramGeneration generation) {
        var group = new VkAsyncBuilds.Build<?>[OitMode.COUNT * 2];
        for (OitMode mode : OitMode.PRODUCERS) {
            for (int foldIndex = 0; foldIndex < 2; foldIndex++) {
                boolean folded = foldIndex != 0;
                #if MC >= 26.4
                // 26.4: every producer draws inside vanilla's OIT subpass of its mode, additive ones in accumulate.
                boolean drawn = folded && (!key.additive() || mode == OitMode.EVALUATE);
                #else
                boolean drawn = key.additive() ? mode == OitMode.EVALUATE && !folded
                        : key.localRead() ? folded || mode == OitMode.DEPTH_RANGE
                        && OitFramebuffer.SPLIT_INSTANCE_BOUNDS : !folded;
                #endif
                if (drawn) {
                    group[mode.ordinal() * 2 + foldIndex] = requestOit(key, mode, folded, key.additive(), generation);
                }
            }
        }
        return group;
    }

    private static VkAsyncBuilds.Build<?> requestOit(OitGroupKey group, OitMode mode, boolean folded,
                                                     boolean emission, ProgramGeneration generation) {
        OitKey key = group.key();
        boolean bindless = bindless();
        String taskSource = MeshVisualShaders.assembleVkTask(key.mesh().type());
        String meshSource = meshSource(key.mesh(), key.debug(), bindless);
        String fsGl = MeshVisualShaders.assembleOitFragment(mode, key.light(), key.mesh().shaders().fragmentSource(),
                key.smoothness(), folded, fragmentExtra(key.mesh(), key.debug(), emission, bindless));
        List<VkDescriptorLayout.Binding> bindings = drawBindings(true, folded, key.light(), key.mesh().shaders(),
                bindless, !key.mesh().type().structs().isEmpty());
        #if MC >= 26.3
        List<VkGraphicsPipeline.Subpass> subpasses = folded || emission
                ? VkNativeOitPass.engineSubpasses(mode, emission) : List.of();
        #endif
        int depthFormat = group.depthFormat();
        return build(generation, () -> {
            long task = 0;
            long mesh = 0;
            long frag = 0;
            VkDescriptorLayout layout = null;
            try {
                task = compileTask(taskSource);
                mesh = compileMesh(meshSource, key.debug());
                frag = compileFragment(fsGl, "meshvisual_vk_oit_" + mode.name + (emission ? "_emission" : "")
                        + (folded ? "_folded" : "")
                        + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug().getSerializedName()));
                layout = new VkDescriptorLayout(bindings, PUSH_BYTES, TASK | MESH, bindless);
                VkMeshPipeline pipeline;
                if (folded) {
                    #if MC >= 26.4
                    // 26.4: built for the producer's vanilla OIT subpass, whose input attachments it reads.
                    pipeline = new VkMeshPipeline(layout, task, mesh, frag,
                            producerConfig(VkOitPipelines.foldedFormats(mode), VkOitPipelines.foldedBlends(mode),
                                    depthFormat), subpasses.getFirst());
                    #else
                    pipeline = new VkMeshPipeline(layout, task, mesh, frag,
                            producerConfig(VkOitPipelines.FOLDED_FORMATS, VkOitPipelines.foldedBlends(mode),
                                    depthFormat).withLocalRead(VkOitPipelines.foldedLocations(mode),
                                    VkOitPipelines.FOLDED_INPUT_INDICES));
                    #endif
                } else {
                    pipeline = new VkMeshPipeline(layout, task, mesh, frag,
                            producerConfig(VkOitPipelines.instanceFormats(mode), VkOitPipelines.producerBlends(mode),
                                    depthFormat));
                }
                #if MC >= 26.3
                for (var subpass : subpasses) pipeline.subpassHandle(subpass);
                #endif
                return pipeline;
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(task, mesh, frag);
                if (t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(folded ? ProgramAvailability.Feature.LOCAL_READ
                                    : bindless ? ProgramAvailability.Feature.BINDLESS : ProgramAvailability.Feature.MESH,
                            failure);
                }
                throw t;
            }
        });
    }

    /**
     * The newest built insert producer, null before the first; builds the current generation's.
     * {@code ORDER_INDEPENDENT_ADDITIVE} materials take the emission reader drawn after the inserts.
     */
    public @Nullable Selection mlabPipeline(InstanceType<?> type, Material material, boolean embedded,
                                            OitInsertMode oitMode, int depthFormat) {
        return select(mlab, new MlabKey(OitKey.of(type, material, embedded), oitMode,
                        OitTransparency.additive(material), depthFormat), ProgramGeneration.current().materials(),
                VkMeshVisualPipelines::requestMlab);
    }

    private static VkAsyncBuilds.Build<?> requestMlab(MlabKey mlabKey, ProgramGeneration generation) {
        OitKey key = mlabKey.key();
        OitInsertMode oitMode = mlabKey.oitMode();
        boolean emission = mlabKey.emission();
        boolean bindless = bindless();
        String taskSource = MeshVisualShaders.assembleVkTask(key.mesh().type());
        String meshSource = meshSource(key.mesh(), key.debug(), bindless);
        Consumer<Compilation> extra = fragmentExtra(key.mesh(), key.debug(), false, bindless);
        String fsGl = emission
                ? MeshVisualShaders.assembleMlabEmissionFragment(oitMode, key.light(),
                key.mesh().shaders().fragmentSource(), key.smoothness(), extra)
                : MeshVisualShaders.assembleMlabOitFragment(oitMode, key.light(),
                key.mesh().shaders().fragmentSource(), key.smoothness(), extra);
        List<VkDescriptorLayout.Binding> bindings = drawBindings(false, false, key.light(), key.mesh().shaders(),
                bindless, !key.mesh().type().structs().isEmpty());
        VkOitPipelines.mlabBindings(bindings, oitMode);
        #if MC < 26.3
        if (emission) VkOitPipelines.mlabLayerBindings(bindings);
        #endif
        #if MC >= 26.3
        List<VkGraphicsPipeline.Subpass> subpasses = VkNativeOitPass.engineSubpasses(oitMode, emission);
        #endif
        return build(generation, () -> {
            long task = 0;
            long mesh = 0;
            long frag = 0;
            VkDescriptorLayout layout = null;
            try {
                task = compileTask(taskSource);
                mesh = compileMesh(meshSource, key.debug());
                frag = compileFragment(fsGl, "meshvisual_vk_mlab_" + oitMode + (emission ? "_emission" : "")
                        + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug().getSerializedName()));
                layout = new VkDescriptorLayout(bindings, PUSH_BYTES, TASK | MESH, bindless);
                VkMeshPipeline pipeline = new VkMeshPipeline(layout, task, mesh, frag, emission
                        ? producerConfig(VkOitPipelines.MLAB_EMISSION_COLOR, VkOitPipelines.MLAB_EMISSION_BLEND,
                        mlabKey.depthFormat())
                        : producerConfig(VkOitPipelines.MLAB_NO_COLOR, VkOitPipelines.MLAB_NO_BLEND,
                        mlabKey.depthFormat()));
                #if MC >= 26.3
                for (var subpass : subpasses) pipeline.subpassHandle(subpass);
                #endif
                return pipeline;
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(task, mesh, frag);
                if (t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.insert(oitMode), failure);
                }
                throw t;
            }
        });
    }

    // No depth writes; depth test, cull and polygon offset from the material through MaterialState.
    private static VkGraphicsPipeline.Config producerConfig(int[] colorFormats, VkGraphicsPipeline.Blend[] blends,
                                                            int depthFormat) {
        return new VkGraphicsPipeline.Config(colorFormats, blends, true, false, VK10.VK_COMPARE_OP_ALWAYS,
                VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE, depthFormat)
                .withDynamic(VkGraphicsPipeline.Dynamic.material());
    }

    public VkComputePipeline builderPipeline() {
        if (builder == null) {
            long module = 0;
            VkDescriptorLayout layout = null;
            try {
                module = VkShaderCompiler.compileModule("meshvisual_vk_command_builder",
                        MeshVisualShaders.assembleVkCommandBuilder(), VkShaderCompiler.KIND_COMPUTE);
                layout = new VkDescriptorLayout(BUILDER_BINDINGS, Integer.BYTES, COMP);
                builder = new VkComputePipeline(layout, module);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(module);
                if (t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.Feature.MESH, failure);
                }
                throw t;
            }
        }
        return builder;
    }

    /**
     * After {@link VkAsyncBuilds#join}.
     */
    public void delete() {
        solid.release();
        crumbling.values().forEach(ProgramVersions::release);
        crumbling.clear();
        oit.values().forEach(ProgramVersions::release);
        oit.clear();
        mlab.values().forEach(ProgramVersions::release);
        mlab.clear();
        if (builder != null) {
            builder.delete();
            builder = null;
        }
    }

    private record MeshKey(InstanceType<?> type, MaterialShaders shaders, boolean embedded) {
        static MeshKey of(InstanceType<?> type, Material material, boolean embedded) {
            return new MeshKey(type, material.shaders(), embedded);
        }
    }

    private record OitKey(MeshKey mesh, LightShader light, DebugMode debug, LightSmoothness smoothness) {
        static OitKey of(InstanceType<?> type, Material material, boolean embedded) {
            return new OitKey(MeshKey.of(type, material, embedded), material.light(), FrameUniforms.debugMode(),
                    BackendConfig.INSTANCE.lightSmoothness());
        }
    }

    private record OitGroupKey(OitKey key, boolean additive, boolean localRead, int depthFormat) {
    }

    private record MlabKey(OitKey key, OitInsertMode oitMode, boolean emission, int depthFormat) {
    }

    private record CrumblingKey(InstanceType<?> type, DebugMode debug, LightSmoothness smoothness, int colorFormat,
                                int depthFormat) {
    }
}
