package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.engine.BerFamily;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.SortedLayer;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.vk.VkContext;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
#endif
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.*;

/**
 * The VK twin of the GL {@code OitPipelines}: the non-uber OIT producers (ber/chunk), the resolve,
 * and the shared OIT pipeline-config vocabulary.
 */
public final class VkOitPipelines {
    public static final int[] FOLDED_INPUT_INDICES = {0, 1, 2, 3, 4, VK10.VK_ATTACHMENT_UNUSED};
    static final int FMT_RGBA16F = VK10.VK_FORMAT_R16G16B16A16_SFLOAT;
    public static final int FMT_BOUNDS = VulkanConst.toVk(OitFramebuffer.depthBoundsFormat());
    public static final int FMT_INSTANCE_BOUNDS = VulkanConst.toVk(OitFramebuffer.INSTANCE_BOUNDS_FORMAT);
    public static final int[] FOLDED_FORMATS = {FMT_BOUNDS, FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F};
    static final int FMT_R32F = VK10.VK_FORMAT_R32_SFLOAT;
    static final int[] MLAB_NO_COLOR = new int[0];
    private static final VkGraphicsPipeline.Blend REPLACE = new VkGraphicsPipeline.Blend(false, 0, 0, 0, 0, 0, 0,
            VkGraphicsPipeline.COLOR_WRITE_RGBA);
    static final VkGraphicsPipeline.Blend[] MLAB_NO_BLEND = new VkGraphicsPipeline.Blend[0];
    // Insert emission readers: the RGBA16F emission target, additive.
    static final int[] MLAB_EMISSION_COLOR = {FMT_RGBA16F};
    static final VkGraphicsPipeline.Blend[] MLAB_EMISSION_BLEND = {VkGraphicsPipeline.additive()};
    private final VkGraphicsPipeline[][] berFolded = new VkGraphicsPipeline[BerFamily.VALUES.length][OitMode.COUNT];
    private final WarmupCache<BerKey, VkGraphicsPipeline> berMlab = new WarmupCache<>(key -> berMlab(key).get());
    #if MC >= 26.3
    private final WarmupCache<OitInsertMode, VkGraphicsPipeline> skyMlab =
            new WarmupCache<>(mode -> skyMlab(mode).get());
    #endif
    private final WarmupCache<ChunkKey, VkGraphicsPipeline> chunks = new WarmupCache<>(this::buildChunk);
    private final VkGraphicsPipeline[][] mlabResolve = new VkGraphicsPipeline[OitInsertMode.VALUES.length][2];
    private final VkGraphicsPipeline[] boundsMerge = new VkGraphicsPipeline[2];
    private final int depthFormat;
    private final int colorFormat;
    @Nullable
    private VkGraphicsPipeline composite;
    @Nullable
    private VkGraphicsPipeline compositeEmission;
    @Nullable
    private VkGraphicsPipeline emission;
    private final WarmupCache<OitInsertMode, VkGraphicsPipeline> mlabNearestDepth =
            new WarmupCache<>(mode -> nearestDepth(mode).get());
    private final Map<MlabResolveKey, VkAsyncBuilds.Build<VkGraphicsPipeline>> sortedResolves = new HashMap<>();
    @Nullable
    private VkGraphicsPipeline depth;
    #if MC < 26.4
    @Nullable
    private VkFabulousOitPipelines fabulous;
    #endif

    VkOitPipelines(int depthFormat, int colorFormat) {
        this.depthFormat = depthFormat;
        this.colorFormat = colorFormat;
    }

    #if MC < 26.4
    public VkFabulousOitPipelines fabulous() {
        if (fabulous == null) {
            fabulous = new VkFabulousOitPipelines(depthFormat);
        }
        return fabulous;
    }
    #endif

    // Shared, read-only attachment layouts. Pipeline variants changing a format copy it first.
    private static final int[] BOUNDS = {FMT_BOUNDS};
    private static final int[] INSTANCE_BOUNDS = {FMT_INSTANCE_BOUNDS};
    private static final int[] ACCUMULATION = {FMT_RGBA16F};
    private static final VkGraphicsPipeline.Blend MAX = VkGraphicsPipeline.max();
    private static final VkGraphicsPipeline.Blend ADD = VkGraphicsPipeline.additive();
    private static final VkGraphicsPipeline.Blend[] BOUNDS_BLEND = {MAX};
    private static final VkGraphicsPipeline.Blend[] ACCUMULATION_BLEND = {ADD};
    #if MC >= 26.4
    private static final int[] COEFFICIENTS = {FMT_RGBA16F, FMT_RGBA16F};
    private static final VkGraphicsPipeline.Blend[] COEFFICIENT_BLENDS = {ADD, ADD};
    #else
    private static final int[] COEFFICIENTS = {FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F};
    private static final VkGraphicsPipeline.Blend[] COEFFICIENT_BLENDS = {ADD, ADD, ADD, ADD};
    #endif

    public static int[] producerFormats(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> BOUNDS;
            case GENERATE_COEFFICIENTS -> COEFFICIENTS;
            case EVALUATE -> ACCUMULATION;
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    static int[] instanceFormats(OitMode mode) {
        return mode == OitMode.DEPTH_RANGE ? INSTANCE_BOUNDS : producerFormats(mode);
    }

    public static VkGraphicsPipeline.Blend[] producerBlends(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> BOUNDS_BLEND;
            case GENERATE_COEFFICIENTS -> COEFFICIENT_BLENDS;
            case EVALUATE -> ACCUMULATION_BLEND;
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    static VkGraphicsPipeline.Config oitProducerConfig(OitMode mode, int depthFormat) {
        return oitProducerConfig(mode, depthFormat, producerFormats(mode));
    }

    static VkGraphicsPipeline.Config instanceProducerConfig(OitMode mode, int depthFormat) {
        return oitProducerConfig(mode, depthFormat, instanceFormats(mode));
    }

    private static VkGraphicsPipeline.Config oitProducerConfig(OitMode mode, int depthFormat, int[] formats) {
        return new VkGraphicsPipeline.Config(formats, producerBlends(mode), true, false,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_BACK_BIT,
                depthFormat);
    }

    #if MC >= 26.4
    public static int[] foldedFormats(OitMode mode) {
        return producerFormats(mode);
    }

    public static VkGraphicsPipeline.Blend[] foldedBlends(OitMode mode) {
        return producerBlends(mode);
    }

    /**
     * Callers create the pipeline for its vanilla OIT subpass ({@link #foldedSubpass}), whose input attachments its
     * producers read.
     */
    static VkGraphicsPipeline.Config foldedProducerConfig(OitMode mode, int depthFormat) {
        return oitProducerConfig(mode, depthFormat);
    }

    static void foldedExtraBindings(List<Binding> b, OitMode mode) {
        if (mode != OitMode.DEPTH_RANGE) {
            b.add(new Binding(14, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
        }
        if (mode == OitMode.EVALUATE) {
            b.add(new Binding(24, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
            b.add(new Binding(25, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
        }
    }

    /** The depth-bin subpass drawing {@code mode}'s producers. */
    static VkGraphicsPipeline.Subpass foldedSubpass(OitMode mode) {
        return VkContext.subpass(DepthBinOit.subpass(DepthBinOit.stage(mode)));
    }
    #else
    private static final int UNUSED = VK10.VK_ATTACHMENT_UNUSED;
    private static final int[] BOUNDS_LOCATIONS = {0, UNUSED, UNUSED, UNUSED, UNUSED, UNUSED};
    private static final int[] COEFFICIENT_LOCATIONS = {UNUSED, 0, 1, 2, 3, UNUSED};
    private static final int[] ACCUMULATION_LOCATIONS = {UNUSED, UNUSED, UNUSED, UNUSED, UNUSED, 0};
    private static final VkGraphicsPipeline.Blend OFF = VkGraphicsPipeline.noColorWrite();
    private static final VkGraphicsPipeline.Blend[] FOLDED_BOUNDS = {MAX, OFF, OFF, OFF, OFF, OFF};
    private static final VkGraphicsPipeline.Blend[] FOLDED_COEFFICIENTS = {OFF, ADD, ADD, ADD, ADD, OFF};
    private static final VkGraphicsPipeline.Blend[] FOLDED_ACCUMULATION = {OFF, OFF, OFF, OFF, OFF, ADD};

    public static int[] foldedLocations(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> BOUNDS_LOCATIONS;
            case GENERATE_COEFFICIENTS -> COEFFICIENT_LOCATIONS;
            case EVALUATE -> ACCUMULATION_LOCATIONS;
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    public static VkGraphicsPipeline.Blend[] foldedBlends(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> FOLDED_BOUNDS;
            case GENERATE_COEFFICIENTS -> FOLDED_COEFFICIENTS;
            case EVALUATE -> FOLDED_ACCUMULATION;
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    static VkGraphicsPipeline.Config foldedProducerConfig(OitMode mode, int depthFormat) {
        return new VkGraphicsPipeline.Config(FOLDED_FORMATS, foldedBlends(mode), true, false,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_BACK_BIT,
                depthFormat)
                .withLocalRead(foldedLocations(mode), FOLDED_INPUT_INDICES);
    }
    #endif

    // SortedLayer's targets: colour under the transmittance so far, the nearest depth, transmittances that multiply up.
    static int[] sortedFormats(int sorted) {
        return Arrays.stream(SortedLayer.targets(sorted)).map(target -> VulkanConst.toVk(SortedLayer.format(target)))
                     .toArray();
    }

    static VkGraphicsPipeline.Blend[] sortedBlends(int sorted) {
        var blends = new VkGraphicsPipeline.Blend[SortedLayer.targets(sorted).length];
        Arrays.fill(blends, new VkGraphicsPipeline.Blend(true, VK10.VK_BLEND_FACTOR_ZERO,
                VK10.VK_BLEND_FACTOR_SRC_COLOR, VK10.VK_BLEND_OP_ADD, VK10.VK_BLEND_FACTOR_ZERO,
                VK10.VK_BLEND_FACTOR_SRC_ALPHA, VK10.VK_BLEND_OP_ADD, VkGraphicsPipeline.COLOR_WRITE_RGBA));
        blends[0] = new VkGraphicsPipeline.Blend(true, VK10.VK_BLEND_FACTOR_DST_ALPHA, VK10.VK_BLEND_FACTOR_ONE,
                VK10.VK_BLEND_OP_ADD, VK10.VK_BLEND_FACTOR_ZERO, VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                VK10.VK_BLEND_OP_ADD, VkGraphicsPipeline.COLOR_WRITE_RGBA);
        blends[1] = MAX;
        return blends;
    }

    static void sortedProducerBindings(List<Binding> b, int sorted, boolean emission) {
        if (sorted == 0) return;
        for (int target : SortedLayer.producerReads(sorted, emission)) {
            b.add(new Binding(VkShaderTransform.SORTED_TEXTURE + target, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
    }

    /**
     * The insert storage bindings every producer/resolve pipeline carries (24/25/26, +27 for the A-buffer).
     */
    public static void mlabBindings(List<Binding> b, OitInsertMode oitMode) {
        b.add(new Binding(24, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(25, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        b.add(new Binding(26, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
        if (oitMode.needsCounter()) {
            b.add(new Binding(27, TYPE_STORAGE_BUFFER, STAGE_FRAGMENT));
        }
    }

    #if MC < 26.3
    private static final int[] MLAB_LAYER_BINDINGS = {29, 30, 32, 33, 34, 35, 36, 37};

    /**
     * The Fabulous layer samplers of the insert resolve and emission readers.
     */
    public static void mlabLayerBindings(List<Binding> b) {
        for (int binding : MLAB_LAYER_BINDINGS) {
            b.add(new Binding(binding, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
    }
    #endif

    #if MC < 26.4
    static void foldedExtraBindings(List<Binding> b, OitMode mode) {
        if (mode != OitMode.DEPTH_RANGE) {
            b.add(new Binding(14, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
            b.add(new Binding(15, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        if (mode == OitMode.EVALUATE) {
            for (int i = 24; i <= 27; i++) {
                b.add(new Binding(i, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
            }
        }
    }
    #endif

    private static List<Binding> compositeBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(new Binding(28, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(14, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        for (int i = 24; i <= 27; i++) {
            b.add(new Binding(i, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        return b;
    }

    private static List<Binding> berFoldedBindings(BerFamily family, OitMode mode) {
        List<Binding> b = berBindings(family);
        foldedExtraBindings(b, mode);
        return b;
    }

    // The emissive family samples no lightmap and the beam reads no light: neither binds UV2.
    private static VkGraphicsPipeline.VertexInput berVertex(BerFamily family) {
        return switch (family) {
            case ENTITY, ITEM -> VkGraphicsPipeline.Vertex.ENTITY;
            case ENTITY_EMISSIVE -> VkGraphicsPipeline.Vertex.ENTITY.without(4);
            case MOVING_BLOCK -> VkGraphicsPipeline.Vertex.BLOCK;
            case BEAM -> VkGraphicsPipeline.Vertex.BLOCK.without(4);
        };
    }

    private static int berCullMode(BerFamily family) {
        return family.cull ? VK10.VK_CULL_MODE_BACK_BIT : VK10.VK_CULL_MODE_NONE;
    }

    private static List<Binding> berBindings(BerFamily family) {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        if (family.overlay) {
            b.add(new Binding(11, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_VERTEX));
        }
        if (family.lightmap) {
            b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_VERTEX));
        }
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        if (family.lighting) {
            b.add(new Binding(19, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        }
        return b;
    }

    private static List<Binding> chunkFoldedBindings(OitMode mode, boolean multidraw) {
        List<Binding> b = chunkBindings(multidraw);
        foldedExtraBindings(b, mode);
        return b;
    }

    private static List<Binding> chunkBindings(boolean multidraw) {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, vsfs));
        if (!multidraw) b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        #if MC >= 26.3
        b.add(new Binding(42, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        #endif
        return b;
    }

    static void destroyModules(long... modules) {
        VkDevice device = VkContext.vkDevice();
        for (long module : modules) {
            if (module != 0L) {
                VK10.vkDestroyShaderModule(device, module, null);
            }
        }
    }

    private VkGraphicsPipeline.Config writebackConfig() {
        return new VkGraphicsPipeline.Config(new int[]{colorFormat},
                new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.noColorWrite()}, true, true,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE,
                depthFormat);
    }

    /**
     * {@code emission}: frames with {@code ORDER_INDEPENDENT_ADDITIVE} producers; adds binding 38 inside the composite
     * write.
     */
    public VkGraphicsPipeline compositePipeline(boolean emission) {
        if (emission) {
            if (compositeEmission == null) {
                compositeEmission = buildComposite(true);
            }
            return compositeEmission;
        }
        if (composite == null) {
            composite = buildComposite(false);
        }
        return composite;
    }

    private VkGraphicsPipeline buildComposite(boolean emission) {
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("oit_fullscreen",
                    VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                            VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(emission ? "oit_composite_emission" : "oit_composite",
                    VkShaderTransform.toVulkan(RenderPassShaders.assembleOitComposite(emission),
                            VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(new int[]{colorFormat},
                    new VkGraphicsPipeline.Blend[]{emission ? VkGraphicsPipeline.premultiplied()
                            : VkGraphicsPipeline.composite()},
                    true, false, VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE,
                    depthFormat);
            List<Binding> bindings = compositeBindings();
            if (emission) {
                bindings.add(new Binding(38, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            }
            layout = new VkDescriptorLayout(bindings, 0, 0);
            return new VkGraphicsPipeline(layout, vs, fs, config);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    public VkGraphicsPipeline emissionPipeline() {
        if (emission == null) {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("oit_fullscreen",
                        VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("oit_emission",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleOitEmission(),
                                VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
                VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(new int[]{colorFormat},
                        new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive()},
                        true, false, VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE,
                        depthFormat);
                layout = new VkDescriptorLayout(List.of(new Binding(28, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT),
                        new Binding(38, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT)), 0, 0);
                emission = new VkGraphicsPipeline(layout, vs, fs, config);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                throw t;
            }
        }
        return emission;
    }

    public VkGraphicsPipeline oitDepthPipeline() {
        if (depth == null) {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("oit_fullscreen",
                        VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("oit_depth",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleOitDepth(),
                                VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
                List<Binding> bindings = new ArrayList<>(
                        List.of(new Binding(28, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT),
                                new Binding(14, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT)));
                if (OitFramebuffer.depthBoundsFormat().componentCount() == 2) {
                    bindings.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT));
                }
                layout = new VkDescriptorLayout(bindings, 0, 0);
                depth = new VkGraphicsPipeline(layout, vs, fs, writebackConfig());
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                throw t;
            }
        }
        return depth;
    }

    /**
     * {@code folded}: local-read rendering or native subpass; else a single bounds attachment.
     */
    public VkGraphicsPipeline boundsMergePipeline(boolean folded) {
        int i = folded ? 1 : 0;
        if (boundsMerge[i] == null) {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("oit_fullscreen",
                        VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("oit_bounds_merge",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleOitBoundsMerge(),
                                VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
                VkGraphicsPipeline.Config config = folded
                        #if MC >= 26.4
                        ? new VkGraphicsPipeline.Config(foldedFormats(OitMode.DEPTH_RANGE),
                        foldedBlends(OitMode.DEPTH_RANGE), false, false, VK10.VK_COMPARE_OP_ALWAYS,
                        VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE, depthFormat)
                        #else
                        ? new VkGraphicsPipeline.Config(FOLDED_FORMATS, foldedBlends(OitMode.DEPTH_RANGE), false, false,
                        VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE, depthFormat)
                          .withLocalRead(foldedLocations(OitMode.DEPTH_RANGE), FOLDED_INPUT_INDICES)
                        #endif
                        : new VkGraphicsPipeline.Config(new int[]{FMT_BOUNDS},
                        new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.max()}, false, false,
                        VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE, depthFormat);
                layout = new VkDescriptorLayout(List.of(new Binding(43, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT),
                        new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_FRAGMENT)), 0, 0);
                boundsMerge[i] = new VkGraphicsPipeline(layout, vs, fs, config);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                if (folded && t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.Feature.LOCAL_READ, failure);
                }
                throw t;
            }
        }
        return boundsMerge[i];
    }

    public VkGraphicsPipeline mlabNearestDepthPipeline(OitInsertMode mode) {
        return mlabNearestDepth.warm(mode);
    }

    private Supplier<VkGraphicsPipeline> nearestDepth(OitInsertMode mode) {
        return insertBuild(mode, "oit_fullscreen", RenderPassShaders.fullscreenVertex(), "mlab_nearest_depth",
                RenderPassShaders.assembleMlabNearestDepth(), writebackConfig(),
                List.of(new Binding(39, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT)));
    }

    /**
     * Builds an insert mode's pipeline from sources and state the caller captured, on any thread.
     */
    static Supplier<VkGraphicsPipeline> insertBuild(OitInsertMode mode, String vertexLabel, String vertex,
                                                    String fragmentLabel, String fragment,
                                                    VkGraphicsPipeline.Config config, List<Binding> bindings) {
        return () -> VkPrograms.optional(ProgramAvailability.insert(mode), () -> {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule(vertexLabel,
                        VkShaderTransform.toVulkan(vertex, VkShaderTransform.Stage.VERTEX),
                        VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule(fragmentLabel,
                        VkShaderTransform.toVulkan(fragment, VkShaderTransform.Stage.FRAGMENT),
                        VkShaderCompiler.KIND_FRAGMENT);
                layout = new VkDescriptorLayout(bindings, 0, 0);
                return new VkGraphicsPipeline(layout, vs, fs, config);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                throw t;
            }
        });
    }

    #if MC < 26.4
    /**
     * Whether whatever vanilla draws were captured replay into {@code mode}'s storage where no warm-up built that;
     * builds what is missing in the background. Render thread.
     */
    public boolean requestInserts(OitInsertMode mode) {
        boolean ready = mlabNearestDepth.request(mode, key -> VkAsyncBuilds.request(nearestDepth(key),
                VkGraphicsPipeline::delete));
        boolean linear = TerrainAtlasFilter.linear();
        for (boolean multidraw : new boolean[]{false #if MC >= 26.3 , true #endif}) {
            ready &= chunks.request(new ChunkKey(OitMode.OFF, mode, multidraw, linear),
                    key -> VkAsyncBuilds.request(chunkMlab(key), VkGraphicsPipeline::delete));
        }
        for (BerFamily family : BerFamily.VALUES) {
            ready &= berMlab.request(new BerKey(family, mode),
                    key -> VkAsyncBuilds.request(berMlab(key), VkGraphicsPipeline::delete));
        }
        #if MC < 26.3
        ready &= fabulous().requestWeatherMlab(mode);
        #else
        ready &= skyMlab.request(mode, key -> VkAsyncBuilds.request(skyMlab(key), VkGraphicsPipeline::delete));
        #endif
        return ready;
    }
    #endif

    public VkGraphicsPipeline berFoldedPipeline(BerFamily family, OitMode mode) {
        VkGraphicsPipeline p = berFolded[family.ordinal()][mode.ordinal()];
        if (p == null) {
            String fsGl = RenderPassShaders.assembleBerOitFragment(family, mode, VkPrograms.LOCAL_READ);
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("ber_oit" + family.suffix + "_vertex",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleBerOitVertex(family),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("ber_oit" + family.suffix + mode.name,
                        VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT),
                        VkShaderCompiler.KIND_FRAGMENT);
                #if MC >= 26.4
                VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(foldedFormats(mode),
                        foldedBlends(mode), true, false, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, berVertex(family),
                        berCullMode(family), depthFormat);
                layout = new VkDescriptorLayout(berFoldedBindings(family, mode), 0, 0);
                p = new VkGraphicsPipeline(layout, vs, fs, config, foldedSubpass(mode));
                #else
                VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(FOLDED_FORMATS, foldedBlends(mode),
                        true, false,
                        VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, berVertex(family), berCullMode(family), depthFormat)
                        .withLocalRead(foldedLocations(mode), FOLDED_INPUT_INDICES);
                layout = new VkDescriptorLayout(berFoldedBindings(family, mode), 0, 0);
                p = new VkGraphicsPipeline(layout, vs, fs, config);
                #endif
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                if (t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.Feature.LOCAL_READ, failure);
                }
                throw t;
            }
            berFolded[family.ordinal()][mode.ordinal()] = p;
        }
        return p;
    }

    public VkGraphicsPipeline chunkFoldedPipeline(OitMode mode) {
        return chunkFoldedPipeline(mode, false);
    }

    public VkGraphicsPipeline chunkFoldedPipeline(OitMode mode, boolean multidraw) {
        return chunks.warm(new ChunkKey(mode, null, multidraw, TerrainAtlasFilter.linear()));
    }

    private VkGraphicsPipeline buildChunkFolded(OitMode mode, boolean multidraw, boolean linear) {
        String fsGl = RenderPassShaders.assembleChunkOitFragment(mode, linear, VkPrograms.LOCAL_READ);
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("chunk_oit_block" + (multidraw ? "_multidraw" : ""),
                    VkShaderTransform.toVulkan(RenderPassShaders.assembleChunkOitVertex(multidraw),
                            VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("chunk_oit_block" + mode.name,
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT),
                    VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(
                    #if MC >= 26.4 foldedFormats(mode) #else FOLDED_FORMATS #endif, foldedBlends(mode), true, false,
                    VK10.VK_COMPARE_OP_GREATER_OR_EQUAL,
                    multidraw ? VkGraphicsPipeline.Vertex.BLOCK_MULTIDRAW : VkGraphicsPipeline.Vertex.BLOCK,
                    VK10.VK_CULL_MODE_BACK_BIT, depthFormat)
                    #if MC < 26.4
                    .withLocalRead(foldedLocations(mode), FOLDED_INPUT_INDICES)
                    #endif
                    ;
            layout = new VkDescriptorLayout(chunkFoldedBindings(mode, multidraw), 0, 0);
            return new VkGraphicsPipeline(layout, vs, fs, config #if MC >= 26.4 , foldedSubpass(mode) #endif);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            if (t instanceof BackendUnavailableException failure) {
                throw VkPrograms.tagged(ProgramAvailability.Feature.LOCAL_READ, failure);
            }
            throw t;
        }
    }

    #if MC >= 26.3
    public VkGraphicsPipeline skyMlabPipeline(OitInsertMode mode) {
        return skyMlab.warm(mode);
    }

    private Supplier<VkGraphicsPipeline> skyMlab(OitInsertMode mode) {
        List<Binding> bindings = new ArrayList<>();
        mlabBindings(bindings, mode);
        bindings.add(new Binding(29, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        bindings.add(new Binding(30, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        var config = new VkGraphicsPipeline.Config(MLAB_NO_COLOR, MLAB_NO_BLEND, false, false,
                VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE, VK10.VK_CULL_MODE_NONE, depthFormat);
        return insertBuild(mode, "oit_fullscreen", RenderPassShaders.fullscreenVertex(), "sky_mlab_" + mode,
                RenderPassShaders.assembleSkyMlabFragment(mode), config, bindings);
    }
    #endif

    public VkGraphicsPipeline berMlabPipeline(BerFamily family, OitInsertMode oitMode) {
        return berMlab.warm(new BerKey(family, oitMode));
    }

    private Supplier<VkGraphicsPipeline> berMlab(BerKey key) {
        BerFamily family = key.family();
        OitInsertMode oitMode = key.mode();
        List<Binding> b = berBindings(family);
        mlabBindings(b, oitMode);
        return insertBuild(oitMode, "ber_oit" + family.suffix + "_vertex", RenderPassShaders.assembleBerOitVertex(family),
                "ber_mlab" + family.suffix + "_" + oitMode, RenderPassShaders.assembleBerMlabFragment(family, oitMode),
                insertConfig(berVertex(family), berCullMode(family), depthFormat), b);
    }

    static VkGraphicsPipeline.Config insertConfig(VkGraphicsPipeline.VertexInput vertex, int cullMode, int depthFormat) {
        return new VkGraphicsPipeline.Config(MLAB_NO_COLOR, MLAB_NO_BLEND, true, false,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, vertex, cullMode, depthFormat);
    }

    public VkGraphicsPipeline chunkMlabPipeline(OitInsertMode oitMode) {
        return chunkMlabPipeline(oitMode, false);
    }

    public VkGraphicsPipeline chunkMlabPipeline(OitInsertMode oitMode, boolean multidraw) {
        return chunks.warm(new ChunkKey(OitMode.OFF, oitMode, multidraw, TerrainAtlasFilter.linear()));
    }

    private VkGraphicsPipeline buildChunk(ChunkKey key) {
        return key.insert() == null ? buildChunkFolded(key.mode(), key.multidraw(), key.linear())
                : chunkMlab(key).get();
    }

    private Supplier<VkGraphicsPipeline> chunkMlab(ChunkKey key) {
        OitInsertMode oitMode = key.insert();
        boolean multidraw = key.multidraw();
        List<Binding> b = chunkBindings(multidraw);
        mlabBindings(b, oitMode);
        return insertBuild(oitMode, "chunk_oit_block" + (multidraw ? "_multidraw" : ""),
                RenderPassShaders.assembleChunkOitVertex(multidraw), "chunk_mlab_block_" + oitMode,
                RenderPassShaders.assembleChunkMlabFragment(oitMode, key.linear()),
                insertConfig(multidraw ? VkGraphicsPipeline.Vertex.BLOCK_MULTIDRAW : VkGraphicsPipeline.Vertex.BLOCK,
                        VK10.VK_CULL_MODE_BACK_BIT, depthFormat), b);
    }

    /**
     * {@code emission}: frames with {@code ORDER_INDEPENDENT_ADDITIVE} producers; adds binding 38 inside the resolve
     * write.
     */
    public VkGraphicsPipeline mlabResolvePipeline(OitInsertMode oitMode, boolean emission) {
        int variant = emission ? 1 : 0;
        if (mlabResolve[oitMode.ordinal()][variant] == null) {
            mlabResolve[oitMode.ordinal()][variant] = VkPrograms.optional(ProgramAvailability.insert(oitMode),
                    () -> buildMlabResolve(oitMode, emission));
        }
        return mlabResolve[oitMode.ordinal()][variant];
    }

    private record MlabResolveKey(OitInsertMode mode, boolean emission, int sorted) {
    }

    /**
     * {@link #mlabResolvePipeline} with a sorted block; null until built, requesting it. {@code sorted}:
     * {@link SortedLayer}'s flags.
     */
    public @Nullable VkGraphicsPipeline sortedResolvePipeline(OitInsertMode oitMode, boolean emission, int sorted) {
        return sortedResolves.computeIfAbsent(new MlabResolveKey(oitMode, emission, sorted), key -> {
            #if MC >= 26.4
            VkGraphicsPipeline.Subpass subpass = VkContext.subpass(NativeOitWarmup.resolveSubpass());
            #endif
            String vertex = RenderPassShaders.fullscreenVertex();
            String fragment = RenderPassShaders.assembleMlabResolve(oitMode, emission, sorted);
            return VkAsyncBuilds.request(() -> VkPrograms.optional(ProgramAvailability.Feature.SORTED_BLOCKS, () -> {
                var pipeline = buildMlabResolve(key, vertex, fragment);
                #if MC >= 26.4 pipeline.variant(subpass, null); #else pipeline.handle(colorFormat); #endif
                return pipeline;
            }), VkGraphicsPipeline::delete);
        }).result();
    }

    private VkGraphicsPipeline buildMlabResolve(OitInsertMode oitMode, boolean emission) {
        return buildMlabResolve(new MlabResolveKey(oitMode, emission, 0), RenderPassShaders.fullscreenVertex(),
                RenderPassShaders.assembleMlabResolve(oitMode, emission));
    }

    private VkGraphicsPipeline buildMlabResolve(MlabResolveKey key, String vertex, String fragment) {
        OitInsertMode oitMode = key.mode;
        boolean emission = key.emission;
        int sorted = key.sorted;
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("mlab_fullscreen",
                    VkShaderTransform.toVulkan(vertex, VkShaderTransform.Stage.VERTEX),
                    VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("mlab_resolve_" + oitMode + (emission ? "_emission" : "")
                            + (sorted == 0 ? "" : "_sorted" + sorted),
                    VkShaderTransform.toVulkan(fragment, VkShaderTransform.Stage.FRAGMENT),
                    VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(new int[]{colorFormat, FMT_R32F},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.premultiplied(), REPLACE},
                    true, false, VK10.VK_COMPARE_OP_ALWAYS, VkGraphicsPipeline.Vertex.NONE,
                    VK10.VK_CULL_MODE_NONE, depthFormat);
            List<Binding> b = new ArrayList<>();
            mlabBindings(b, oitMode);
            #if MC < 26.3
            mlabLayerBindings(b);
            #endif
            if (emission) {
                b.add(new Binding(38, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
            }
            if (sorted != 0) {
                for (int target : SortedLayer.targets(sorted)) {
                    b.add(new Binding(VkShaderTransform.SORTED_TEXTURE + target, TYPE_COMBINED_IMAGE_SAMPLER,
                            STAGE_FRAGMENT));
                }
            }
            layout = new VkDescriptorLayout(b, 0, 0);
            return new VkGraphicsPipeline(layout, vs, fs, config);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    void delete() {
        sortedResolves.values().forEach(VkAsyncBuilds.TRACKER::release);
        sortedResolves.clear();
        if (composite != null) {
            composite.delete();
            composite = null;
        }
        if (compositeEmission != null) {
            compositeEmission.delete();
            compositeEmission = null;
        }
        if (emission != null) {
            emission.delete();
            emission = null;
        }
        mlabNearestDepth.delete(VkGraphicsPipeline::delete);
        if (depth != null) {
            depth.delete();
            depth = null;
        }
        for (int i = 0; i < boundsMerge.length; i++) {
            if (boundsMerge[i] != null) {
                boundsMerge[i].delete();
                boundsMerge[i] = null;
            }
        }
        #if MC < 26.4
        if (fabulous != null) {
            fabulous.delete();
        }
        #endif
        for (VkGraphicsPipeline[] perFamily : berFolded) {
            for (int i = 0; i < perFamily.length; i++) {
                if (perFamily[i] != null) {
                    perFamily[i].delete();
                    perFamily[i] = null;
                }
            }
        }
        chunks.delete(VkGraphicsPipeline::delete);
        for (VkGraphicsPipeline[] variants : mlabResolve) {
            for (int v = 0; v < variants.length; v++) {
                if (variants[v] != null) {
                    variants[v].delete();
                    variants[v] = null;
                }
            }
        }
        berMlab.delete(VkGraphicsPipeline::delete);
        #if MC >= 26.3
        skyMlab.delete(VkGraphicsPipeline::delete);
        #endif
    }

    private record BerKey(BerFamily family, OitInsertMode mode) {
    }

    // mode is OFF for an insert producer.
    private record ChunkKey(OitMode mode, @Nullable OitInsertMode insert, boolean multidraw, boolean linear) {
    }
}
