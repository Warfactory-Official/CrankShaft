package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.*;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.component.HeapComponent;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.SortedLayer;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.lib.material.LightShaders;
import dev.engine_room.flywheel.lib.material.StandardMaterialShaders;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.*;

/**
 * The uber instance draw pipelines (opaque, the wavelet OIT producers + folded twins, insert producers, crumbling).
 * Type/cutout/fog/embedded are RUNTIME-dispatched and material fixed-function state is dynamic
 * ({@link VkGraphicsPipeline.MaterialState}), so only light + material shaders (+ the
 * {@link RenderPassShaders#readsEmbedded} variant, + the {@link VkGraphicsPipeline#bakedBlend} class of draw pipelines)
 * key a pipeline, per {@link ProgramGeneration}. Draws select the
 * newest built generation; the current one builds through {@link VkAsyncBuilds} from GLSL assembled on the render
 * thread.
 */
public final class VkUberPipelines {
    private static final Binding LINE_FRAME = new Binding(41, TYPE_UNIFORM_BUFFER, STAGE_VERTEX);
    private static final Binding HEAP = new Binding(BufferBindings.HEAP_DRAW, TYPE_STORAGE_BUFFER, STAGE_VERTEX);
    private final VkDrawPipelines draws = new VkDrawPipelines(this::requestDraw);
    private final Map<UberOitKey, ProgramVersions<VkAsyncBuilds.Build<?>[]>> oits = new HashMap<>();
    private final Map<UberMlabKey, ProgramVersions<VkAsyncBuilds.Build<?>>> mlabs = new HashMap<>();
    private final Map<UberOitKey, ProgramVersions<VkAsyncBuilds.Build<?>>> additiveRanges = new HashMap<>();
    private final Map<CrumblingKey, ProgramVersions<VkAsyncBuilds.Build<?>>> crumblings = new HashMap<>();
    private final BiFunction<UberOitKey, ProgramGeneration, VkAsyncBuilds.Build<?>[]> buildOit = this::requestOitProducers;
    private final BiFunction<UberMlabKey, ProgramGeneration, VkAsyncBuilds.Build<?>> buildMlab = this::requestMlabProducer;
    private final BiFunction<UberOitKey, ProgramGeneration, VkAsyncBuilds.Build<?>> buildAdditiveRange =
            this::requestAdditiveRange;
    private final BiFunction<CrumblingKey, ProgramGeneration, VkAsyncBuilds.Build<?>> buildCrumbling = this::requestCrumbling;
    private final int depthFormat;

    VkUberPipelines(int depthFormat) {
        this.depthFormat = depthFormat;
    }

    private static void destroyModules(long... modules) {
        VkDevice device = VkContext.vkDevice();
        for (long module : modules) {
            if (module != 0L) {
                VK10.vkDestroyShaderModule(device, module, null);
            }
        }
    }

    private static List<Binding> withLineFrame(List<Binding> bindings, MaterialShaders shaders) {
        if (shaders.vertexSource().equals(StandardMaterialShaders.LINE.vertexSource()))
            bindings.add(LINE_FRAME);
        return bindings;
    }

    // From the text: a type registered since may have joined the program.
    private static List<Binding> withHeap(List<Binding> bindings, String vsGl) {
        if (HeapComponent.declaredIn(vsGl)) bindings.add(HEAP);
        return bindings;
    }

    /**
     * The limit the heap exceeds in a layout that fits without it, or null.
     */
    static @Nullable String heapLimit(boolean bindless) {
        String limit = HeapSupport.addedLimit(crumblingBindings(), HEAP, 0, 0, false);
        if (limit != null) return limit;
        var layouts = new ArrayList<List<Binding>>();
        layouts.add(drawBindings(true, bindless, LightShaders.SMOOTH));
        for (OitMode mode : OitMode.PRODUCERS) {
            layouts.add(oitProducerBindings(mode, true, false, bindless, LightShaders.SMOOTH));
            layouts.add(oitProducerBindings(mode, true, true, bindless, LightShaders.SMOOTH));
        }
        for (OitInsertMode mode : OitInsertMode.values()) {
            layouts.add(mlabProducerBindings(bindless, mode, false, LightShaders.SMOOTH));
            layouts.add(mlabProducerBindings(bindless, mode, true, LightShaders.SMOOTH));
        }
        for (var layout : layouts) {
            limit = HeapSupport.addedLimit(layout, HEAP, 0, 0, bindless);
            if (limit != null) return limit;
            layout.add(LINE_FRAME);
            limit = HeapSupport.addedLimit(layout, HEAP, 0, 0, bindless);
            if (limit != null) return limit;
        }
        return null;
    }

    private static List<Binding> drawBindings(boolean embedded, boolean bindless, LightShader _) {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(2, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(4, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(5, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(7, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(19, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(22, TYPE_UNIFORM_BUFFER, vsfs));
        if (!bindless) {
            b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(11, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        if (embedded || bindless) {
            b.add(new Binding(23, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        }
        return b;
    }

    private static List<Binding> oitProducerBindings(OitMode mode, boolean embedded, boolean folded, boolean bindless,
                                                     LightShader _) {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(2, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(4, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(22, TYPE_UNIFORM_BUFFER, vsfs));
        int oitRead = folded ? TYPE_INPUT_ATTACHMENT : TYPE_COMBINED_IMAGE_SAMPLER;
        b.add(new Binding(5, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(19, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        if (!bindless) {
            b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(11, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        #if MC >= 26.4
        // 26.4: depth-bin producers read vanilla's input attachments only.
        VkOitPipelines.foldedExtraBindings(b, mode);
        #else
        if (mode != OitMode.DEPTH_RANGE) {
            if (!bindless) {
                b.add(new Binding(15, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            }
            if (folded || !bindless) {
                b.add(new Binding(14, oitRead, STAGE_FRAGMENT));
            }
        }
        if (mode == OitMode.EVALUATE && (folded || !bindless)) {
            for (int i = 24; i <= 27; i++) {
                b.add(new Binding(i, oitRead, STAGE_FRAGMENT));
            }
        }
        #endif
        if (embedded) {
            b.add(new Binding(7, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        }
        if (embedded || bindless) {
            b.add(new Binding(23, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        }
        return b;
    }

    private static List<Binding> mlabProducerBindings(boolean bindless, OitInsertMode oitMode, boolean emission,
                                                      LightShader _) {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(2, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(4, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(5, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(19, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(22, TYPE_UNIFORM_BUFFER, vsfs));
        if (!bindless) {
            b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(11, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        b.add(new Binding(7, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(23, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        VkOitPipelines.mlabBindings(b, oitMode);
        #if MC < 26.3
        if (emission) VkOitPipelines.mlabLayerBindings(b);
        #endif
        return b;
    }

    private static List<Binding> crumblingBindings() {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(5, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(19, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(22, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(11, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(13, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        return b;
    }

    private static Consumer<Compilation> baseExtra(boolean bindless, boolean embedded, boolean drawIndex) {
        return (bindless ? VkPrograms.BINDLESS : ShaderAssembly.NO_EXTRA)
                .andThen(embedded ? RenderPassShaders.EMBEDDED : ShaderAssembly.NO_EXTRA)
                .andThen(ctx -> {
                    if (!drawIndex) {
                        ctx.define("_FLW_VK_SINGLE_DRAW");
                    }
                });
    }

    private static VkGraphicsPipeline graphicsPipeline(VkDescriptorLayout layout, long vertex, long fragment,
                                                       VkGraphicsPipeline.Config config, boolean drawIndex) {
        #if MC >= 26.4
        return graphicsPipeline(layout, vertex, fragment, config, drawIndex, null);
    }

    /**
     * {@code base}: the only subpass the pipeline draws in, whose input attachments it reads; null = dynamic rendering.
     */
    private static VkGraphicsPipeline graphicsPipeline(VkDescriptorLayout layout, long vertex, long fragment,
                                                       VkGraphicsPipeline.Config config, boolean drawIndex,
                                                       VkGraphicsPipeline.@Nullable Subpass base) {
        #endif
        try {
            #if MC >= 26.4
            return base == null ? new VkGraphicsPipeline(layout, vertex, fragment, config)
                    : new VkGraphicsPipeline(layout, vertex, fragment, config, base);
            #else
            return new VkGraphicsPipeline(layout, vertex, fragment, config);
            #endif
        } catch (ProgramAvailability.Failure failure) {
            throw failure;
        } catch (BackendUnavailableException failure) {
            if (drawIndex) {
                throw new ProgramAvailability.Failure(ProgramAvailability.Feature.DRAW_INDEX, failure);
            }
            throw failure;
        }
    }

    /**
     * Render-thread capture for a worker build: the bindless and draw-index modes, whether types reading structs have a
     * case, the shared bindless layout and (26.3) the fused native OIT subpasses a producer runs in.
     */
    private record Capture(boolean bindless, boolean drawIndex, boolean heap) {
        static Capture take() {
            boolean bindless = VkPrograms.bindlessTexturesEnabled();
            if (bindless) VkBindlessTable.setLayoutHandle();
            var programs = VkPrograms.get();
            return new Capture(bindless, programs.drawIndex(), programs.heap());
        }
    }

    private static VkAsyncBuilds.Build<?> build(ProgramGeneration generation, Supplier<VkGraphicsPipeline> create) {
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
     * A built pipeline and the generation it covers.
     */
    public record Selection(VkGraphicsPipeline pipeline, ProgramGeneration generation) {
    }

    /**
     * The newest built opaque uber pipeline of the material, null before the first; builds the current generation's.
     */
    public @Nullable Selection drawPipeline(Material material, boolean embedded, LightSmoothness smoothness,
                                            int colorFormat, int depthFormat) {
        var build = draws.select(null, material, embedded, smoothness, colorFormat, depthFormat,
                ProgramGeneration.current());
        return build == null ? null : (Selection) build.result();
    }

    private VkAsyncBuilds.Build<?> requestDraw(VkDrawPipelines.Key key, ProgramGeneration generation) {
        Capture capture = Capture.take();
        Consumer<Compilation> extra = baseExtra(capture.bindless(), key.embedded(), capture.drawIndex());
        String vsGl = RenderPassShaders.assembleUberIndirectVertex(key.materialShaders(), key.debug() != DebugMode.OFF,
                extra, false, capture.heap());
        String fsGl = RenderPassShaders.uberFragment(key.light(), key.materialShaders(), key.smoothness(), key.debug(),
                extra);
        #if MC >= 26.4
        var main = mainSubpass();
        return build(generation, () -> VkPrograms.bindless(capture.bindless(),
                () -> createDraw(key, capture, vsGl, fsGl, main)));
        #else
        return build(generation, () -> VkPrograms.bindless(capture.bindless(),
                () -> createDraw(key, capture, vsGl, fsGl)));
        #endif
    }

    #if MC >= 26.4
    /**
     * 26.4: Minecraft's main pass subpass, where solid and crumbling draws run. Built pipelines carry its variant, as
     * warm-up's do, so a late build leaves the draw nothing to create. Render thread.
     */
    static VkGraphicsPipeline.Subpass mainSubpass() {
        return VkContext.subpass(NativeOitWarmup.insertSubpass(true));
    }
    #endif

    private VkGraphicsPipeline createDraw(VkDrawPipelines.Key key, Capture capture, String vsGl, String fsGl
                                          #if MC >= 26.4 , VkGraphicsPipeline.Subpass main #endif) {
        boolean bindless = capture.bindless();
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("indirect_uber_vertex",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(
                    "flw_indirect_uber" + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug()
                                                                                              .getSerializedName()),
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            var config = VkGraphicsPipeline.material(VkGraphicsPipeline.Vertex.INTERNAL, key.colorFormat(),
                    key.depthFormat(), key.blend());
            layout = new VkDescriptorLayout(withHeap(withLineFrame(drawBindings(true, bindless, key.light()),
                    key.materialShaders()), vsGl), 0, 0, bindless);
            VkGraphicsPipeline pipeline = graphicsPipeline(layout, vs, fs, config, capture.drawIndex());
            #if MC >= 26.4
            pipeline.subpassHandle(main);
            #endif
            return pipeline;
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    /**
     * {@code (mode, folded)}'s wavelet producer of the material from the newest generation whose every producer the
     * chain draws is built (they draw together), null before the first; builds the current generation's.
     */
    public @Nullable Selection oitProducerPipeline(Material material, boolean embedded, LightSmoothness smoothness,
                                                   OitMode mode, boolean folded) {
        var key = new UberOitKey(material.shaders(), material.light(), smoothness, FrameUniforms.debugMode(),
                OitTransparency.additive(material), embedded, VkPrograms.get().localRead());
        var entry = oits.computeIfAbsent(key, _ -> new ProgramVersions<>(VkAsyncBuilds.GROUP));
        var group = entry.selectWithGeneration(ProgramGeneration.current(), key, buildOit);
        return group == null ? null : (Selection) group[producerSlot(mode, folded)].result();
    }

    /**
     * Writes the depth range of an {@code ORDER_INDEPENDENT_ADDITIVE} material's draws in dynamic rendering; null until
     * built, requesting it.
     */
    public @Nullable Selection additiveRangePipeline(Material material, boolean embedded, LightSmoothness smoothness) {
        var key = new UberOitKey(material.shaders(), material.light(), smoothness, FrameUniforms.debugMode(), true,
                embedded, VkPrograms.get().localRead());
        return select(additiveRanges, key, ProgramGeneration.current(), buildAdditiveRange);
    }

    private VkAsyncBuilds.Build<?> requestAdditiveRange(UberOitKey key, ProgramGeneration generation) {
        return requestOitProducer(new UberOitProducer(key, OitMode.DEPTH_RANGE, false, false), generation,
                ProgramAvailability.Feature.SORTED_BLOCKS);
    }

    private static int producerSlot(OitMode mode, boolean folded) {
        return mode.ordinal() * 2 + (folded ? 1 : 0);
    }

    // Mirrors ShaderWarmup.warmVk: additive draws only in the emission pass, which never folds; otherwise local read
    // folds every mode, plus unfolded split instance bounds.
    private VkAsyncBuilds.Build<?>[] requestOitProducers(UberOitKey key, ProgramGeneration generation) {
        List<VkAsyncBuilds.Build<?>> members = new ArrayList<>();
        int[] slots = new int[OitMode.COUNT * 2];
        Arrays.fill(slots, -1);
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
                if (!drawn) continue;
                slots[producerSlot(mode, folded)] = members.size();
                members.add(requestOitProducer(new UberOitProducer(key, mode, folded, key.additive()), generation));
            }
        }
        var group = new VkAsyncBuilds.Build<?>[slots.length];
        for (int slot = 0; slot < slots.length; slot++) {
            group[slot] = slots[slot] < 0 ? null : members.get(slots[slot]);
        }
        return group;
    }

    private VkAsyncBuilds.Build<?> requestOitProducer(UberOitProducer producer, ProgramGeneration generation) {
        // 26.4: render-pass input attachments are core Vulkan; no local-read feature gates them.
        return requestOitProducer(producer, generation, #if MC >= 26.4 null #else producer.folded()
                ? ProgramAvailability.Feature.LOCAL_READ : null #endif);
    }

    private VkAsyncBuilds.Build<?> requestOitProducer(UberOitProducer producer, ProgramGeneration generation,
                                                      ProgramAvailability.@Nullable Feature owner) {
        UberOitKey key = producer.key();
        Capture capture = Capture.take();
        Consumer<Compilation> extra = baseExtra(capture.bindless(), key.embedded(), capture.drawIndex());
        String vsGl = RenderPassShaders.assembleUberIndirectVertex(key.materialShaders(), key.debug() != DebugMode.OFF,
                extra, false, capture.heap());
        Consumer<Compilation> fsExtra = producer.emission() ? extra.andThen(RenderPassShaders.EMISSION_PRODUCER)
                : extra;
        String fsGl = RenderPassShaders.assembleUberOitFragment(producer.mode(), key.light(), key.materialShaders(),
                key.smoothness(), key.debug(),
                producer.folded() ? fsExtra.andThen(VkPrograms.LOCAL_READ) : fsExtra);
        #if MC >= 26.3
        List<VkGraphicsPipeline.Subpass> subpasses = producer.folded() || producer.emission()
                ? VkNativeOitPass.engineSubpasses(producer.mode(), producer.emission()) : List.of();
        #endif
        Supplier<VkGraphicsPipeline> create = () -> createOitProducer(producer, capture, vsGl, fsGl
                #if MC >= 26.3 , subpasses #endif);
        return build(generation, () -> VkPrograms.bindless(capture.bindless(),
                owner == null ? create : () -> VkPrograms.optional(owner, create)));
    }

    private VkGraphicsPipeline createOitProducer(UberOitProducer producer, Capture capture, String vsGl, String fsGl
                                                 #if MC >= 26.3 , List<VkGraphicsPipeline.Subpass> subpasses #endif) {
        UberOitKey key = producer.key();
        boolean bindless = capture.bindless();
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("oit_uber_vertex",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(
                    "oit_uber_" + producer.mode() + (producer.emission() ? "_emission" : "")
                            + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug()
                                                                                  .getSerializedName()),
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            var config = (producer.folded() ? VkOitPipelines.foldedProducerConfig(producer.mode(), depthFormat)
                    : VkOitPipelines.instanceProducerConfig(producer.mode(), depthFormat))
                    .withDynamic(VkGraphicsPipeline.Dynamic.material());
            layout = new VkDescriptorLayout(withHeap(withLineFrame(oitProducerBindings(producer.mode(), true,
                    producer.folded(), bindless, key.light()), key.materialShaders()), vsGl), 0, 0, bindless);
            #if MC >= 26.4
            // 26.4: a folded producer is built for its vanilla OIT subpass, whose input attachments it reads.
            return graphicsPipeline(layout, vs, fs, config, capture.drawIndex(),
                    producer.folded() ? subpasses.getFirst() : null);
            #else
            VkGraphicsPipeline pipeline = graphicsPipeline(layout, vs, fs, config, capture.drawIndex());
            #if MC >= 26.3
            for (var subpass : subpasses) pipeline.subpassHandle(subpass);
            #endif
            return pipeline;
            #endif
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    /**
     * The newest built insert producer of the material, null before the first; builds the current generation's.
     * {@code ORDER_INDEPENDENT_ADDITIVE} materials take the emission reader drawn after the inserts.
     */
    public @Nullable Selection mlabProducerPipeline(OitInsertMode oitMode, Material material, boolean embedded,
                                                    LightSmoothness smoothness) {
        return mlabProducerPipeline(oitMode, material, embedded, smoothness, 0);
    }

    /**
     * {@code sorted}: 0, or {@link SortedLayer}'s flags for the producer of a block, or {@link SortedLayer#ACTIVE} for
     * an additive one behind it.
     */
    public @Nullable Selection mlabProducerPipeline(OitInsertMode oitMode, Material material, boolean embedded,
                                                    LightSmoothness smoothness, int sorted) {
        var key = new UberMlabKey(oitMode, material.shaders(), material.light(), smoothness, FrameUniforms.debugMode(),
                OitTransparency.additive(material), embedded, sorted);
        return select(mlabs, key, ProgramGeneration.current(), buildMlab);
    }

    private VkAsyncBuilds.Build<?> requestMlabProducer(UberMlabKey key, ProgramGeneration generation) {
        Capture capture = Capture.take();
        Consumer<Compilation> extra = baseExtra(capture.bindless(), key.embedded(), capture.drawIndex());
        boolean block = key.block();
        String vsGl = RenderPassShaders.assembleUberIndirectVertex(key.materialShaders(), key.debug() != DebugMode.OFF,
                block ? extra.andThen(ctx -> ctx.define("_FLW_SORTED_PRODUCER")) : extra, false, capture.heap());
        String fsGl = block ? RenderPassShaders.assembleUberSortedFragment(key.oitMode(), key.sorted(), key.light(),
                key.materialShaders(), key.smoothness(), key.debug(), extra)
                : key.sorted() != 0 ? RenderPassShaders.assembleUberSortedEmissionFragment(key.oitMode(), key.light(),
                key.materialShaders(), key.smoothness(), key.debug(), extra)
                : key.emission()
                ? RenderPassShaders.assembleUberMlabEmissionFragment(key.oitMode(), key.light(), key.materialShaders(),
                key.smoothness(), key.debug(), extra)
                : RenderPassShaders.assembleUberMlabFragment(key.oitMode(), key.light(), key.materialShaders(),
                key.smoothness(), key.debug(), extra);
        #if MC >= 26.3
        List<VkGraphicsPipeline.Subpass> subpasses = block ? List.of()
                : VkNativeOitPass.engineSubpasses(key.oitMode(), key.emission());
        #endif
        return build(generation, () -> VkPrograms.bindless(capture.bindless(),
                () -> VkPrograms.optional(key.sorted() != 0 ? ProgramAvailability.Feature.SORTED_BLOCKS
                                : ProgramAvailability.insert(key.oitMode()),
                        () -> createMlabProducer(key, capture, vsGl, fsGl #if MC >= 26.3 , subpasses #endif))));
    }

    private VkGraphicsPipeline createMlabProducer(UberMlabKey key, Capture capture, String vsGl, String fsGl
                                                  #if MC >= 26.3 , List<VkGraphicsPipeline.Subpass> subpasses #endif) {
        boolean bindless = capture.bindless();
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("mlab_uber_vertex",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(
                    "mlab_uber_" + key.oitMode() + (key.emission() ? "_emission" : "")
                            + (key.sorted() == 0 ? "" : "_sorted" + key.sorted())
                            + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug()
                                                                                  .getSerializedName()),
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            var config = new VkGraphicsPipeline.Config(key.block() ? VkOitPipelines.sortedFormats(key.sorted())
                    : key.emission() ? VkOitPipelines.MLAB_EMISSION_COLOR : VkOitPipelines.MLAB_NO_COLOR,
                    key.block() ? VkOitPipelines.sortedBlends(key.sorted())
                    : key.emission() ? VkOitPipelines.MLAB_EMISSION_BLEND : VkOitPipelines.MLAB_NO_BLEND, true, false,
                    VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE,
                    depthFormat).withDynamic(VkGraphicsPipeline.Dynamic.material());
            var bindings = mlabProducerBindings(bindless, key.oitMode(),
                    key.emission() || (key.sorted() & SortedLayer.LAYERS) != 0, key.light());
            VkOitPipelines.sortedProducerBindings(bindings, key.sorted(), key.emission());
            layout = new VkDescriptorLayout(withHeap(withLineFrame(bindings, key.materialShaders()), vsGl), 0, 0,
                    bindless);
            VkGraphicsPipeline pipeline = graphicsPipeline(layout, vs, fs, config, capture.drawIndex());
            #if MC >= 26.3
            for (var subpass : subpasses) pipeline.subpassHandle(subpass);
            #endif
            return pipeline;
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    /**
     * Null until built; builds it.
     */
    public @Nullable VkGraphicsPipeline crumblingPipeline(InstanceType<?> type, LightSmoothness smoothness,
                                                          int colorFormat, int depthFormat) {
        var selection = select(crumblings, new CrumblingKey(type, smoothness, FrameUniforms.debugMode(), colorFormat,
                depthFormat), ProgramGeneration.NONE, buildCrumbling);
        return selection == null ? null : selection.pipeline();
    }

    private VkAsyncBuilds.Build<?> requestCrumbling(CrumblingKey key, ProgramGeneration generation) {
        String vsGl = RenderPassShaders.assembleIndirectCrumblingVertex(key.instanceType(),
                key.debug() != DebugMode.OFF);
        String fsGl = RenderPassShaders.crumblingFragment(true, key.smoothness(), key.debug());
        #if MC >= 26.4
        var main = mainSubpass();
        return build(generation, () -> createCrumbling(key, vsGl, fsGl, main));
        #else
        return build(generation, () -> createCrumbling(key, vsGl, fsGl));
        #endif
    }

    private VkGraphicsPipeline createCrumbling(CrumblingKey key, String vsGl, String fsGl
                                               #if MC >= 26.4 , VkGraphicsPipeline.Subpass main #endif) {
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("crumbling_vertex",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("crumbling_frag",
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            var config = new VkGraphicsPipeline.Config(new int[]{key.colorFormat()},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.crumbling()}, true, false,
                    VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_NONE,
                    key.depthFormat()).withDynamic(VkGraphicsPipeline.Dynamic.material());
            layout = new VkDescriptorLayout(withHeap(crumblingBindings(), vsGl), 0, 0);
            var pipeline = new VkGraphicsPipeline(layout, vs, fs, config);
            #if MC >= 26.4
            pipeline.subpassHandle(main);
            #endif
            return pipeline;
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    /**
     * After {@link VkAsyncBuilds#join}.
     */
    void delete() {
        draws.release();
        oits.values().forEach(ProgramVersions::release);
        oits.clear();
        mlabs.values().forEach(ProgramVersions::release);
        mlabs.clear();
        additiveRanges.values().forEach(ProgramVersions::release);
        additiveRanges.clear();
        crumblings.values().forEach(ProgramVersions::release);
        crumblings.clear();
    }

    private record UberOitKey(MaterialShaders materialShaders, LightShader light, LightSmoothness smoothness,
                              DebugMode debug, boolean additive, boolean embedded, boolean localRead) {
    }

    private record UberOitProducer(UberOitKey key, OitMode mode, boolean folded, boolean emission) {
    }

    private record UberMlabKey(OitInsertMode oitMode, MaterialShaders materialShaders, LightShader light,
                               LightSmoothness smoothness, DebugMode debug, boolean emission, boolean embedded,
                               int sorted) {
        boolean block() {
            return sorted != 0 && !emission;
        }
    }

    private record CrumblingKey(InstanceType<?> instanceType, LightSmoothness smoothness, DebugMode debug,
                                int colorFormat, int depthFormat) {
    }
}
