package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.engine.BerFamily;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
    private final VkGraphicsPipeline[][] berFolded = new VkGraphicsPipeline[BerFamily.VALUES.length][OitMode.values().length];
    private final VkGraphicsPipeline[][] berMlab = new VkGraphicsPipeline[BerFamily.VALUES.length][OitInsertMode.values().length];
    private final Map<ChunkKey, VkGraphicsPipeline> chunks = new HashMap<>();
    private final VkGraphicsPipeline[][] mlabResolve = new VkGraphicsPipeline[OitInsertMode.values().length][2];
    private final VkGraphicsPipeline[] boundsMerge = new VkGraphicsPipeline[2];
    private final int depthFormat;
    private final int colorFormat;
    @Nullable
    private VkGraphicsPipeline composite;
    @Nullable
    private VkGraphicsPipeline compositeEmission;
    @Nullable
    private VkGraphicsPipeline emission;
    @Nullable
    private VkGraphicsPipeline mlabNearestDepth;
    @Nullable
    private VkGraphicsPipeline depth;
    #if MC < 26.3
    @Nullable
    private VkFabulousOitPipelines fabulous;
    #endif

    VkOitPipelines(int depthFormat, int colorFormat) {
        this.depthFormat = depthFormat;
        this.colorFormat = colorFormat;
    }

    #if MC < 26.3
    public VkFabulousOitPipelines fabulous() {
        if (fabulous == null) {
            fabulous = new VkFabulousOitPipelines(depthFormat);
        }
        return fabulous;
    }
    #endif

    static VkGraphicsPipeline.Config oitProducerConfig(OitMode mode, int depthFormat) {
        return oitProducerConfig(mode, depthFormat, FMT_BOUNDS);
    }

    static VkGraphicsPipeline.Config instanceProducerConfig(OitMode mode, int depthFormat) {
        return oitProducerConfig(mode, depthFormat, FMT_INSTANCE_BOUNDS);
    }

    private static VkGraphicsPipeline.Config oitProducerConfig(OitMode mode, int depthFormat, int boundsFormat) {
        int ge = VK10.VK_COMPARE_OP_GREATER_OR_EQUAL;
        int cull = VK10.VK_CULL_MODE_BACK_BIT;
        return switch (mode) {
            case DEPTH_RANGE -> new VkGraphicsPipeline.Config(new int[]{boundsFormat},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.max()}, true, false, ge,
                    VkGraphicsPipeline.Vertex.INTERNAL, cull, depthFormat);
            #if MC >= 26.4
            case GENERATE_COEFFICIENTS -> new VkGraphicsPipeline.Config(new int[]{FMT_RGBA16F, FMT_RGBA16F},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive(), VkGraphicsPipeline.additive()},
                    true, false, ge, VkGraphicsPipeline.Vertex.INTERNAL, cull, depthFormat);
            #else
            case GENERATE_COEFFICIENTS -> new VkGraphicsPipeline.Config(
                    new int[]{FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F, FMT_RGBA16F},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive(), VkGraphicsPipeline.additive(), VkGraphicsPipeline.additive(), VkGraphicsPipeline.additive()},
                    true, false, ge, VkGraphicsPipeline.Vertex.INTERNAL, cull, depthFormat);
            #endif
            case EVALUATE -> new VkGraphicsPipeline.Config(new int[]{FMT_RGBA16F},
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive()}, true, false, ge,
                    VkGraphicsPipeline.Vertex.INTERNAL, cull, depthFormat);
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    #if MC >= 26.4
    /**
     * 26.4: the color formats of the vanilla OIT subpass drawing {@code mode}'s producers, which read its input
     * attachments.
     */
    public static int[] foldedFormats(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> new int[]{FMT_BOUNDS};
            case GENERATE_COEFFICIENTS -> new int[]{FMT_RGBA16F, FMT_RGBA16F};
            case EVALUATE -> new int[]{FMT_RGBA16F};
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    public static VkGraphicsPipeline.Blend[] foldedBlends(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.max()};
            case GENERATE_COEFFICIENTS ->
                    new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive(), VkGraphicsPipeline.additive()};
            case EVALUATE -> new VkGraphicsPipeline.Blend[]{VkGraphicsPipeline.additive()};
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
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
    public static int[] foldedLocations(OitMode mode) {
        int u = VK10.VK_ATTACHMENT_UNUSED;
        return switch (mode) {
            case DEPTH_RANGE -> new int[]{0, u, u, u, u, u};
            case GENERATE_COEFFICIENTS -> new int[]{u, 0, 1, 2, 3, u};
            case EVALUATE -> new int[]{u, u, u, u, u, 0};
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        };
    }

    public static VkGraphicsPipeline.Blend[] foldedBlends(OitMode mode) {
        VkGraphicsPipeline.Blend off = VkGraphicsPipeline.noColorWrite();
        VkGraphicsPipeline.Blend[] b = {off, off, off, off, off, off};
        switch (mode) {
            case DEPTH_RANGE -> b[0] = VkGraphicsPipeline.max();
            case GENERATE_COEFFICIENTS -> {
                for (int i = 1; i <= 4; i++) {
                    b[i] = VkGraphicsPipeline.additive();
                }
            }
            case EVALUATE -> b[5] = VkGraphicsPipeline.additive();
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer mode");
        }
        return b;
    }

    static VkGraphicsPipeline.Config foldedProducerConfig(OitMode mode, int depthFormat) {
        return new VkGraphicsPipeline.Config(FOLDED_FORMATS, foldedBlends(mode), true, false,
                VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.INTERNAL, VK10.VK_CULL_MODE_BACK_BIT,
                depthFormat)
                .withLocalRead(foldedLocations(mode), FOLDED_INPUT_INDICES);
    }
    #endif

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
    /**
     * The Fabulous layer samplers of the insert resolve and emission readers.
     */
    public static void mlabLayerBindings(List<Binding> b) {
        for (int binding : new int[]{29, 30, 32, 33, 34, 35, 36, 37}) {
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
        if (mlabNearestDepth == null) {
            return VkPrograms.optional(ProgramAvailability.insert(mode), this::mlabNearestDepthPipeline);
        }
        return mlabNearestDepth;
    }

    public VkGraphicsPipeline mlabNearestDepthPipeline() {
        if (mlabNearestDepth == null) {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("oit_fullscreen",
                        VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("mlab_nearest_depth",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleMlabNearestDepth(),
                                VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
                VkGraphicsPipeline.Config config = writebackConfig();
                layout = new VkDescriptorLayout(List.of(new Binding(39, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT)),
                        0, 0);
                mlabNearestDepth = new VkGraphicsPipeline(layout, vs, fs, config);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                throw t;
            }
        }
        return mlabNearestDepth;
    }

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
        return chunk(new ChunkKey(mode, null, multidraw, TerrainAtlasFilter.linear()));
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

    public VkGraphicsPipeline berMlabPipeline(BerFamily family, OitInsertMode oitMode) {
        if (berMlab[family.ordinal()][oitMode.ordinal()] == null) {
            long vs = 0;
            long fs = 0;
            VkDescriptorLayout layout = null;
            try {
                vs = VkShaderCompiler.compileModule("ber_oit" + family.suffix + "_vertex",
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleBerOitVertex(family),
                                VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
                fs = VkShaderCompiler.compileModule("ber_mlab" + family.suffix + "_" + oitMode,
                        VkShaderTransform.toVulkan(RenderPassShaders.assembleBerMlabFragment(family, oitMode),
                                VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
                VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(MLAB_NO_COLOR, MLAB_NO_BLEND, true,
                        false,
                        VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, berVertex(family), berCullMode(family), depthFormat);
                List<Binding> b = berBindings(family);
                mlabBindings(b, oitMode);
                layout = new VkDescriptorLayout(b, 0, 0);
                berMlab[family.ordinal()][oitMode.ordinal()] = new VkGraphicsPipeline(layout, vs, fs, config);
            } catch (Throwable t) {
                if (layout != null) {
                    layout.delete();
                }
                destroyModules(vs, fs);
                if (t instanceof BackendUnavailableException failure) {
                    throw VkPrograms.tagged(ProgramAvailability.insert(oitMode), failure);
                }
                throw t;
            }
        }
        return berMlab[family.ordinal()][oitMode.ordinal()];
    }

    public VkGraphicsPipeline chunkMlabPipeline(OitInsertMode oitMode) {
        return chunkMlabPipeline(oitMode, false);
    }

    public VkGraphicsPipeline chunkMlabPipeline(OitInsertMode oitMode, boolean multidraw) {
        return chunk(new ChunkKey(OitMode.OFF, oitMode, multidraw, TerrainAtlasFilter.linear()));
    }

    private VkGraphicsPipeline chunk(ChunkKey key) {
        return chunks.computeIfAbsent(key, k -> k.insert() == null
                ? buildChunkFolded(k.mode(), k.multidraw(), k.linear())
                : buildChunkMlab(k.insert(), k.multidraw(), k.linear()));
    }

    private VkGraphicsPipeline buildChunkMlab(OitInsertMode oitMode, boolean multidraw, boolean linear) {
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("chunk_oit_block" + (multidraw ? "_multidraw" : ""),
                    VkShaderTransform.toVulkan(RenderPassShaders.assembleChunkOitVertex(multidraw),
                            VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("chunk_mlab_block_" + oitMode,
                    VkShaderTransform.toVulkan(RenderPassShaders.assembleChunkMlabFragment(oitMode, linear),
                            VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(MLAB_NO_COLOR, MLAB_NO_BLEND, true,
                    false,
                    VK10.VK_COMPARE_OP_GREATER_OR_EQUAL,
                    multidraw ? VkGraphicsPipeline.Vertex.BLOCK_MULTIDRAW : VkGraphicsPipeline.Vertex.BLOCK,
                    VK10.VK_CULL_MODE_BACK_BIT, depthFormat);
            List<Binding> b = chunkBindings(multidraw);
            mlabBindings(b, oitMode);
            layout = new VkDescriptorLayout(b, 0, 0);
            return new VkGraphicsPipeline(layout, vs, fs, config);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            if (t instanceof BackendUnavailableException failure) {
                throw VkPrograms.tagged(ProgramAvailability.insert(oitMode), failure);
            }
            throw t;
        }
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

    private VkGraphicsPipeline buildMlabResolve(OitInsertMode oitMode, boolean emission) {
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("mlab_fullscreen",
                    VkShaderTransform.toVulkan(RenderPassShaders.fullscreenVertex(),
                            VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("mlab_resolve_" + oitMode + (emission ? "_emission" : ""),
                    VkShaderTransform.toVulkan(RenderPassShaders.assembleMlabResolve(oitMode, emission),
                            VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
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
        if (mlabNearestDepth != null) {
            mlabNearestDepth.delete();
            mlabNearestDepth = null;
        }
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
        #if MC < 26.3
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
        chunks.values().forEach(VkGraphicsPipeline::delete);
        chunks.clear();
        for (VkGraphicsPipeline[] variants : mlabResolve) {
            for (int v = 0; v < variants.length; v++) {
                if (variants[v] != null) {
                    variants[v].delete();
                    variants[v] = null;
                }
            }
        }
        for (VkGraphicsPipeline[] perFamily : berMlab) {
            for (int m = 0; m < perFamily.length; m++) {
                if (perFamily[m] != null) {
                    perFamily[m].delete();
                    perFamily[m] = null;
                }
            }
        }
    }

    // mode is OFF for an insert producer.
    private record ChunkKey(OitMode mode, @Nullable OitInsertMode insert, boolean multidraw, boolean linear) {
    }
}
