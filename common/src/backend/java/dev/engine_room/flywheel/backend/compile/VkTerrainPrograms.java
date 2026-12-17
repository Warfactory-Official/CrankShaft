package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainFog;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;

import dev.engine_room.flywheel.backend.engine.terrain.TerrainPipelines;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import java.util.ArrayList;
import java.util.List;

import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.*;

/**
 * The terrain pipelines of one {@link VkPrograms}. Base variants build on a draw-time miss; overlay variants,
 * receiver-data culls included, come from {@link #warm} alone ({@link WarmupCache#get}).
 */
public final class VkTerrainPrograms {
    private static final Identifier CULL = ResourceUtil.rl("internal/indirect/terrain_cull.comp");
    private static final Identifier TRANSLUCENT_OIT_CULL = ResourceUtil.rl(
            "internal/indirect/terrain_translucent_oit_cull.comp");

    private static final Consumer<Compilation> TRANSLUCENT_INSTANCED = ctx -> {
        ctx.define("_FLW_TRANSLUCENT_INSTANCED");
        ctx.requireExtension("GL_EXT_buffer_reference2");
        ctx.requireExtension("GL_EXT_buffer_reference_uvec2");
    };

    private static final Consumer<Compilation> VK_BDA = ctx -> {
        ctx.define("_FLW_VK_BDA");
        ctx.requireExtension("GL_EXT_buffer_reference2");
        ctx.requireExtension("GL_EXT_buffer_reference_uvec2");
    };

    private final ShaderSources sources;
    private final int depthFormat;
    private final WarmupCache<CullKey, VkComputePipeline> culls = new WarmupCache<>(this::buildCull);
    private final WarmupCache<DrawKey, VkGraphicsPipeline> draws = new WarmupCache<>(this::buildDraw);
    private final WarmupCache<TranslucentKey, VkGraphicsPipeline> translucents =
            new WarmupCache<>(this::buildTranslucent);

    VkTerrainPrograms(ShaderSources sources, int depthFormat) {
        this.sources = sources;
        this.depthFormat = depthFormat;
    }

    private static List<Binding> cullBindings() {
        List<Binding> b = new ArrayList<>();
        for (int i = 0; i <= 7; i++) {
            b.add(new Binding(i, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        }
        b.add(new Binding(8, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(9, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_COMPUTE));
        b.add(new Binding(11, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        return b;
    }

    private static List<Binding> translucentOitCullBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(new Binding(0, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(4, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(5, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(8, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(9, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_COMPUTE));
        return b;
    }

    private static List<Binding> drawBindings() {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(2, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        return b;
    }

    private static List<Binding> translucentProducerBindings(OitMode mode, boolean folded) {
        List<Binding> b = translucentBaseBindings();
        #if MC >= 26.4
        // 26.4: depth-bin producers read vanilla's depth bounds and transmittance bins as subpass inputs.
        if (mode != OitMode.DEPTH_RANGE) b.add(new Binding(14, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
        if (mode == OitMode.EVALUATE) {
            b.add(new Binding(24, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
            b.add(new Binding(25, TYPE_INPUT_ATTACHMENT, STAGE_FRAGMENT));
        }
        #else
        int oitRead = folded ? TYPE_INPUT_ATTACHMENT : TYPE_COMBINED_IMAGE_SAMPLER;
        if (mode != OitMode.DEPTH_RANGE) {
            b.add(new Binding(14, oitRead, STAGE_FRAGMENT));
            b.add(new Binding(15, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        }
        if (mode == OitMode.EVALUATE) {
            for (int i = 24; i <= 27; i++) {
                b.add(new Binding(i, oitRead, STAGE_FRAGMENT));
            }
        }
        #endif
        return b;
    }

    private static List<Binding> translucentBaseBindings() {
        List<Binding> b = new ArrayList<>();
        int vsfs = STAGE_VERTEX | STAGE_FRAGMENT;
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_VERTEX));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_FRAGMENT));
        b.add(new Binding(12, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_VERTEX));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(20, TYPE_UNIFORM_BUFFER, vsfs));
        b.add(new Binding(21, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        return b;
    }

    private static void destroyModules(long... modules) {
        VkDevice device = VkContext.vkDevice();
        for (long module : modules) {
            if (module != 0L) {
                VK10.vkDestroyShaderModule(device, module, null);
            }
        }
    }

    private static List<Binding> classicBindings(List<Binding> bindings) {
        bindings.removeIf(binding -> binding.binding() == 1);
        bindings.add(new Binding(23, TYPE_UNIFORM_BUFFER, STAGE_VERTEX));
        return bindings;
    }

    private static void addOverlayBindings(List<Binding> bindings, List<Identifier> overlays, boolean classic) {
        TerrainOverlayPipelines.vulkanLayouts(bindings, overlays, STAGE_VERTEX);
        if (classic && !overlays.isEmpty()) {
            bindings.add(new Binding(TerrainOverlayPipelines.RECEIVER_BINDING,
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER, STAGE_VERTEX));
        }
    }

    /**
     * Loading/configuration warm-up job of {@code programs}, this set's owner: every variant its terrain draws request
     * under the current pixel filter, fog shape and overlay registrations. A warm-up worker while the render thread
     * waits. 26.4: {@code opaque} names the engine terrain pass the opaque draws bind their variant for, resolved on the
     * render thread.
     */
    void warm(VkPrograms programs, int colorFormat, #if MC >= 26.4 VkGraphicsPipeline.Subpass opaque, #endif
              List<OitInsertMode> insertModes) {
        var variants = TerrainOverlayPipelines.warmVariants();
        boolean receiverData = variants.size() > 1;
        boolean linear = TerrainAtlasFilter.linear();
        boolean spherical = TerrainFog.spherical();
        if (programs.usesGpuTerrain()) {
            ProgramAvailability.run(ProgramAvailability.Feature.OPAQUE_TERRAIN, () -> {
                warmCulls(false, receiverData);
                for (var sources : variants) {
                    for (boolean cutout : new boolean[]{false, true}) {
                        draws.warm(new DrawKey(cutout, linear, spherical, colorFormat, sources))
                                #if MC >= 26.4 .variant(opaque, null) #endif;
                    }
                }
            });
        }
        boolean localRead = programs.localRead();
        if (programs.usesGpuTranslucentTerrain()) {
            ProgramAvailability.run(ProgramAvailability.Feature.TERRAIN_OIT, () -> {
                warmCulls(true, receiverData);
                warmProducers(false, localRead, insertModes, linear, spherical, variants);
            });
        } else {
            warmProducers(true, localRead, insertModes, linear, spherical, variants);
        }
    }

    private void warmCulls(boolean translucent, boolean receiverData) {
        culls.warm(new CullKey(translucent, false));
        if (receiverData) culls.warm(new CullKey(translucent, true));
    }

    private void warmProducers(boolean classic, boolean localRead, List<OitInsertMode> insertModes, boolean linear,
                               boolean spherical, List<List<Identifier>> variants) {
        #if MC >= 26.4
        // 26.4: depth-bin producers draw in vanilla's Improved Transparency subpasses, which provide their inputs.
        if (insertModes.isEmpty()) {
            for (OitMode mode : OitMode.values()) {
                if (mode == OitMode.OFF) continue;
                for (var sources : variants) {
                    var pipeline = translucents.warm(new TranslucentKey(classic, mode, null, true, linear, spherical,
                            sources));
                    for (var subpass : VkNativeOitPass.engineSubpasses(mode, false)) pipeline.variant(subpass, null);
                }
            }
        }
        #else
        Runnable wavelet = () -> {
            for (OitMode mode : OitMode.values()) {
                if (mode == OitMode.OFF) continue;
                for (var sources : variants) {
                    translucents.warm(new TranslucentKey(classic, mode, null, localRead, linear, spherical, sources));
                }
            }
        };
        if (insertModes.isEmpty()) {
            if (localRead) ProgramAvailability.run(ProgramAvailability.Feature.LOCAL_READ, wavelet);
            else wavelet.run();
        }
        #endif
        for (OitInsertMode insert : insertModes) {
            ProgramAvailability.run(ProgramAvailability.insert(insert), () -> {
                for (var sources : variants) {
                    translucents.warm(new TranslucentKey(classic, OitMode.OFF, insert, false, linear, spherical,
                            sources));
                }
            });
        }
    }

    public VkComputePipeline cullPipeline(boolean receiverData) {
        return cull(new CullKey(false, receiverData));
    }

    public VkComputePipeline translucentOitCullPipeline(boolean receiverData) {
        return cull(new CullKey(true, receiverData));
    }

    private VkComputePipeline cull(CullKey key) {
        return key.receiverData() ? culls.get(key) : culls.warm(key);
    }

    private VkComputePipeline buildCull(CullKey key) {
        return key.translucent()
                ? VkPrograms.optional(ProgramAvailability.Feature.TERRAIN_OIT,
                () -> buildCompute("terrain/translucent_oit_cull", TRANSLUCENT_OIT_CULL, translucentOitCullBindings(),
                        key.receiverData()))
                : VkPrograms.optional(ProgramAvailability.Feature.OPAQUE_TERRAIN,
                () -> buildCompute("terrain/cull", CULL, cullBindings(), key.receiverData()));
    }

    private VkComputePipeline buildCompute(String name, Identifier source, List<Binding> bindings,
                                           boolean receiverData) {
        var defines = receiverData ? new String[]{"_FLW_TERRAIN_RECEIVER_DATA"} : new String[0];
        var module = VkPrograms.compileCompute(receiverData ? name + "_receivers" : name,
                List.of(sources.get(source)), defines);
        VkDescriptorLayout layout = null;
        try {
            layout = new VkDescriptorLayout(bindings, 0, 0);
            return new VkComputePipeline(layout, module);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(module);
            throw t;
        }
    }

    public VkGraphicsPipeline drawPipeline(boolean cutout, int colorFormat) {
        return draws.warm(drawKey(cutout, colorFormat, List.of()));
    }

    public VkGraphicsPipeline overlayPipeline(boolean cutout, int colorFormat, List<Identifier> overlay) {
        return draws.get(drawKey(cutout, colorFormat, overlay));
    }

    private static DrawKey drawKey(boolean cutout, int colorFormat, List<Identifier> overlays) {
        return new DrawKey(cutout, TerrainAtlasFilter.linear(), TerrainFog.spherical(), colorFormat, overlays);
    }

    private VkGraphicsPipeline buildDraw(DrawKey key) {
        return VkPrograms.optional(ProgramAvailability.Feature.OPAQUE_TERRAIN,
                () -> compileDraw(key.cutout(), key.linear(), key.colorFormat(), key.overlays()));
    }

    private VkGraphicsPipeline compileDraw(boolean cutout, boolean linear, int colorFormat, List<Identifier> overlay) {
        String vsGl = overlay.isEmpty() ? TerrainPipelines.assembleVertex(VkPrograms.VK.andThen(VK_BDA))
                : TerrainPipelines.assembleOverlayVertex(VkPrograms.VK.andThen(VK_BDA));
        String fsGl = overlay.isEmpty() ? TerrainPipelines.assembleFragment(cutout, linear)
                : TerrainPipelines.assembleOverlay(cutout, linear, overlay);
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule("terrain_vertex",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule(cutout ? "terrain_cutout" : "terrain_solid",
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            var blend = new VkGraphicsPipeline.Blend(false, 0, 0, 0, 0, 0, 0, VkGraphicsPipeline.COLOR_WRITE_RGBA);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(new int[]{colorFormat},
                    new VkGraphicsPipeline.Blend[]{blend},
                    true, true, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL, VkGraphicsPipeline.Vertex.NONE,
                    VK10.VK_CULL_MODE_BACK_BIT, depthFormat);
            var bindings = drawBindings();
            TerrainOverlayPipelines.vulkanLayouts(bindings, overlay, STAGE_VERTEX);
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

    #if MC >= 26.4
    public VkGraphicsPipeline translucentProducerPipeline(OitMode mode) {
        return translucent(false, mode, null, true);
    }

    public VkGraphicsPipeline classicTranslucentProducerPipeline(OitMode mode) {
        return translucent(true, mode, null, true);
    }
    #else
    public VkGraphicsPipeline translucentProducerPipeline(OitMode mode, boolean folded) {
        return translucent(false, mode, null, folded);
    }

    public VkGraphicsPipeline classicTranslucentProducerPipeline(OitMode mode, boolean folded) {
        return translucent(true, mode, null, folded);
    }
    #endif

    public VkGraphicsPipeline translucentMlabPipeline(OitInsertMode oitMode) {
        return translucent(false, OitMode.OFF, oitMode, false);
    }

    public VkGraphicsPipeline classicTranslucentMlabPipeline(OitInsertMode oitMode) {
        return translucent(true, OitMode.OFF, oitMode, false);
    }

    /**
     * Every variant of a translucent producer the draws can request under the current pixel filter, fog shape and
     * overlay registrations, built when absent. Render thread, or a warm-up job while it waits.
     */
    public List<VkGraphicsPipeline> translucentVariants(boolean classic, OitMode mode, @Nullable OitInsertMode insert,
                                                        boolean folded) {
        boolean linear = TerrainAtlasFilter.linear();
        boolean spherical = TerrainFog.spherical();
        var pipelines = new ArrayList<VkGraphicsPipeline>();
        for (var sources : TerrainOverlayPipelines.warmVariants()) {
            pipelines.add(translucents.warm(new TranslucentKey(classic, mode, insert, folded, linear, spherical,
                    sources)));
        }
        return pipelines;
    }

    private VkGraphicsPipeline translucent(boolean classic, OitMode mode, @Nullable OitInsertMode insert,
                                           boolean folded) {
        var key = new TranslucentKey(classic, mode, insert, folded, TerrainAtlasFilter.linear(),
                TerrainFog.spherical(), TerrainOverlayDraw.sources());
        return key.overlays().isEmpty() ? translucents.warm(key) : translucents.get(key);
    }

    private VkGraphicsPipeline buildTranslucent(TranslucentKey key) {
        Supplier<VkGraphicsPipeline> compile = () -> key.insert() == null
                ? buildTranslucentProducer(key.mode(), key.folded(), key.linear(), key.classic(), key.overlays())
                : buildTranslucentMlab(key.insert(), key.linear(), key.classic(), key.overlays());
        var available = compile;
        if (key.insert() != null) {
            available = () -> VkPrograms.optional(ProgramAvailability.insert(key.insert()), compile);
        }
        #if MC < 26.4
        else if (key.folded()) {
            available = () -> VkPrograms.optional(ProgramAvailability.Feature.LOCAL_READ, compile);
        }
        #endif
        return key.classic() ? available.get() : VkPrograms.optional(ProgramAvailability.Feature.TERRAIN_OIT,
                available);
    }

    private VkGraphicsPipeline buildTranslucentProducer(OitMode mode, boolean folded, boolean linear, boolean classic,
                                                        List<Identifier> overlays) {
        var vsGl = RenderPassShaders.assembleSodiumChunkOitVertex(false, false,
                classic ? VkPrograms.VK : VkPrograms.VK.andThen(TRANSLUCENT_INSTANCED), overlays);
        var fsGl = RenderPassShaders.assembleChunkOitFragment(mode, linear,
                folded ? VkPrograms.LOCAL_READ : ShaderAssembly.NO_EXTRA, overlays);
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule(classic ? "chunk_oit_sodium_classic" : "chunk_oit_sodium",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("chunk_oit" + mode.name,
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config base = folded ? VkOitPipelines.foldedProducerConfig(
                    mode, depthFormat) : VkOitPipelines.oitProducerConfig(mode, depthFormat);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(base.colorFormats(), base.blends(),
                    base.depthTest(), base.depthWrite(),
                    base.depthCompareOp(), classic ? VkGraphicsPipeline.Vertex.COMPACT_CHUNK
                    : VkGraphicsPipeline.Vertex.NONE, base.cullMode(), base.depthFormat(),
                    0.0F, 0.0F, base.attachmentLocations(), base.inputAttachmentIndices());
            List<Binding> bindings = translucentProducerBindings(mode, folded);
            addOverlayBindings(bindings, overlays, classic);
            layout = new VkDescriptorLayout(classic ? classicBindings(bindings) : bindings, 0, 0);
            #if MC >= 26.4
            // 26.4: built for the producer's vanilla OIT subpass, whose input attachments it reads.
            if (folded) {
                return new VkGraphicsPipeline(layout, vs, fs, config,
                        VkNativeOitPass.engineSubpasses(mode, false).getFirst());
            }
            #endif
            return new VkGraphicsPipeline(layout, vs, fs, config);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModules(vs, fs);
            throw t;
        }
    }

    private VkGraphicsPipeline buildTranslucentMlab(OitInsertMode oitMode, boolean linear, boolean classic,
                                                    List<Identifier> overlays) {
        var vsGl = RenderPassShaders.assembleSodiumChunkOitVertex(false, false,
                classic ? VkPrograms.VK : VkPrograms.VK.andThen(TRANSLUCENT_INSTANCED), overlays);
        var fsGl = RenderPassShaders.assembleChunkMlabFragment(oitMode, linear, ShaderAssembly.NO_EXTRA, overlays);
        long vs = 0;
        long fs = 0;
        VkDescriptorLayout layout = null;
        try {
            vs = VkShaderCompiler.compileModule(classic ? "chunk_mlab_sodium_classic" : "chunk_mlab_sodium",
                    VkShaderTransform.toVulkan(vsGl, VkShaderTransform.Stage.VERTEX), VkShaderCompiler.KIND_VERTEX);
            fs = VkShaderCompiler.compileModule("chunk_mlab_" + oitMode,
                    VkShaderTransform.toVulkan(fsGl, VkShaderTransform.Stage.FRAGMENT), VkShaderCompiler.KIND_FRAGMENT);
            VkGraphicsPipeline.Config config = new VkGraphicsPipeline.Config(VkOitPipelines.MLAB_NO_COLOR,
                    VkOitPipelines.MLAB_NO_BLEND, true, false, VK10.VK_COMPARE_OP_GREATER_OR_EQUAL,
                    classic ? VkGraphicsPipeline.Vertex.COMPACT_CHUNK : VkGraphicsPipeline.Vertex.NONE,
                    VK10.VK_CULL_MODE_BACK_BIT, depthFormat);
            List<Binding> bindings = translucentBaseBindings();
            VkOitPipelines.mlabBindings(bindings, oitMode);
            addOverlayBindings(bindings, overlays, classic);
            layout = new VkDescriptorLayout(classic ? classicBindings(bindings) : bindings, 0, 0);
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
        culls.delete(VkComputePipeline::delete);
        draws.delete(VkGraphicsPipeline::delete);
        translucents.delete(VkGraphicsPipeline::delete);
    }

    private record CullKey(boolean translucent, boolean receiverData) {
    }

    // spherical: the fog shape the assembled vertex stage reads from TerrainFog.
    private record DrawKey(boolean cutout, boolean linear, boolean spherical, int colorFormat,
                           List<Identifier> overlays) {
    }

    // mode is OFF for an insert producer; spherical as in DrawKey.
    private record TranslucentKey(boolean classic, OitMode mode, @Nullable OitInsertMode insert, boolean folded,
                                  boolean linear, boolean spherical, List<Identifier> overlays) {
    }
}
