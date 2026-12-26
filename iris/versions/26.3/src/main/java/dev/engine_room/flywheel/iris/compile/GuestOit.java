package dev.engine_room.flywheel.iris.compile;

import com.google.common.collect.ImmutableSet;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlConst;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.engine.FullscreenProgram;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.iris.mixin.ProgramFallbackResolverAccessor;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.framebuffer.ViewportData;
#if MC >= 26.4
import net.irisshaders.iris.gl.IrisLimits;
#endif
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.CompositeProgram;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.targets.RenderTargetMipmapState;
import net.irisshaders.iris.targets.WorldRenderTargets.Phase;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkFormatProperties;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Pipeline-owned Colorwheel wavelet OIT with 2D coefficient attachments.
 */
public final class GuestOit implements AutoCloseable {
    private static final Slot[] SLOTS = Slot.values();
    private static final GuestOit[] CACHED = new GuestOit[SLOTS.length];
    private static int checkedSlots;
    private static final Map<Slot, List<Producer>> PRODUCERS = new EnumMap<>(Slot.class);
    private static IrisRenderingPipeline owner;
    private final IrisRenderingPipeline parent;
    private final Plan plan;
    private final List<GpuTextureView> coefficients = new ArrayList<>();
    private final List<GpuTextureView> accumulate = new ArrayList<>();
    private final List<GpuTextureView> waterPayloads = new ArrayList<>();
    private final Map<String, GpuTextureView> textures = new HashMap<>();
    // Iris 1.12.4 holds a heap storage-image slot per image supplier for the pack's lifetime; programs share these.
    private final Map<String, Supplier<GpuTextureView>> images = new HashMap<>();
    private final CompositeProgram composite;
    private final RenderFramebuffer output;
    private final FullscreenProgram depthFill;
    private final GpuBuffer indices;
    private final GpuBuffer command;
    private final ForwardWater forwardWater;
    private final boolean packedForward;
    private GpuTextureView range;
    private GpuTextureView forwardBackground;
    private ForwardOit.SnapshotRect forwardSnapshot;
    private ForwardOit.SnapshotRect forwardCapture;
    private GpuTextureView forwardSurfaceClaim;
    private GpuTextureView forwardTarget;
    private List<GpuTextureView> forwardColors;
    private int width, height;
    private int storageWidth, storageHeight;

    /**
     * The color attachments one Iris framebuffer binds at most.
     */
    static int maxColorAttachments() {
        #if MC >= 26.4
        // 26.4: the frontend's device limits dropped the bound; Iris queries the device.
        return IrisLimits.maxColorAttachments();
        #else
        return RenderSystem.getDevice().getDeviceInfo().limits().maxColorAttachments();
        #endif
    }

    private GuestOit(IrisRenderingPipeline parent, Plan plan) {
        this.parent = parent;
        this.plan = plan;
        String name = "flywheel_wavelet_composite_" + plan.slot().name().toLowerCase(Locale.ROOT);
        var access = parent;
        var phase = plan.shadow() ? Phase.SHADOW : Phase.TRANSLUCENT;
        var forward = plan.properties().oit(plan.shadow()).forward();
        packedForward = forward != null && forward.packed();
        var resolveBuffers = forward == null ? plan.buffers() : forward.resolveBuffers();
        var attachments = new ColorAttachmentPlan.Builder().program(name, resolveBuffers,
                                                                   plan.shadow() ? parent.getFlippedBeforeShadow() : parent.getWorldTargets().getFlippedBuffers(phase))
                                                           .build(maxColorAttachments());
        var outputs = attachments.program(name);
        output = plan.shadow() ? ((IrisRenderingPipelineAccessor) access).flywheel$shadowTargets().get()
                                                                         .createMergedFramebuffer(attachments)
                : ((IrisRenderingPipelineAccessor) access).flywheel$renderTargets()
                                                          .createMergedFramebuffer(attachments, plan.slot() == Slot.MAIN);
        var blends = plan.slot() == Slot.DH ? Arrays.asList(sourceBlends(plan.source())) : contractBlends(plan, resolveBuffers);
        String vertex = ShaderAssembly.assemble(ShaderAssembly.NO_EXTRA,
                List.of(new ShaderAssembly.RawSource("wavelet fullscreen quad", """
                        void main() {
                            vec2 corner = vec2(gl_VertexID == 1 || gl_VertexID == 2 ? 1.0 : 0.0, gl_VertexID >= 2 ? 1.0 : 0.0);
                            gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
                        }
                        """)));
        String fragment = GuestOitCodegen.compositeFragment(spec(null));
        var sources = Map.of(PatchShaderType.VERTEX, NativeShaderPreprocessor.preprocessKind(vertex, name,
                        Shaderc.shaderc_vertex_shader, Map.of()), PatchShaderType.FRAGMENT,
                NativeShaderPreprocessor.preprocessKind(fragment, name, Shaderc.shaderc_fragment_shader, Map.of()));
        composite = new CompositeProgram(parent.getPackSamplers(), name, sources, outputs, outputs.remapBlends(blends));
        var resources = composite.getSamplers();
        for (String sampler : samplerNames())
            resources.addDrawTextureSampler(new TextureBinding("flywheel/oit/" + sampler,
                    () -> textures.get(sampler), () -> GlSampler.NEAREST), false, sampler);
        resources.finish();
        // Iris's generic shadow pass is forward; a native-depth pack's is reversed like the main pass.
        boolean reversed = !plan.shadow() || NativeDepth.active();
        depthFill = new FullscreenProgram(parent, "native_oit_depth.frag", compilation -> {
            if (!reversed) compilation.define("FLW_OIT_FORWARD_DEPTH");
        }, reversed ? CompareOp.GREATER_THAN_OR_EQUAL : CompareOp.LESS_THAN_OR_EQUAL, "_flw_depthRange");
        ByteBuffer indexData = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder());
        indexData.asShortBuffer().put(new short[]{0, 1, 2, 2, 3, 0});
        indices = RenderSystem.getDevice()
                              .createBuffer(() -> "flywheel wavelet quad", GpuBuffer.USAGE_INDEX, indexData);
        command = Iris.getRenderBackend().createStorageBuffer("flywheel wavelet depth command", 20, null);
        ByteBuffer commandData = ByteBuffer.allocateDirect(20).order(ByteOrder.nativeOrder());
        commandData.putInt(6).putInt(1).putInt(0).putInt(0).putInt(0).flip();
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(command.slice(), commandData);
        forwardWater = forward == null ? null : new ForwardWater(parent, forward, textures,
                indices, command);
    }

    public static GuestOit get(IrisRenderingPipeline parent, boolean shadow) {
        return get(parent, shadow ? Slot.SHADOW : Slot.MAIN);
    }

    public static @Nullable GuestOit get(IrisRenderingPipeline parent, Slot slot) {
        if (owner != parent) {
            release();
            owner = parent;
        }
        int index = slot.ordinal();
        int bit = 1 << index;
        if ((checkedSlots & bit) == 0) {
            var plan = find(parent, slot);
            if (plan != null) CACHED[index] = new GuestOit(parent, plan);
            checkedSlots |= bit;
        }
        return CACHED[index];
    }

    /**
     * Adds content drawn into every pass of {@code slot}'s wavelet, during backend registration on the render thread.
     */
    public static void register(Slot slot, Producer producer) {
        PRODUCERS.computeIfAbsent(slot, _ -> new ArrayList<>()).add(producer);
    }

    /**
     * Whether a producer registered for {@code slot} draws this frame. Render thread.
     */
    public static boolean producersActive(Slot slot) {
        for (var producer : PRODUCERS.getOrDefault(slot, List.of()))
            if (producer.active()) return true;
        return false;
    }

    /**
     * The registered producers' contribution to {@code pass}, inside this wavelet's window. Render thread.
     */
    public void drawProducers(OitPass pass) {
        for (var producer : PRODUCERS.getOrDefault(plan.slot(), List.of()))
            if (producer.active()) producer.draw(this, pass);
    }

    /**
     * One window over the registered producers alone: clear, every pass, resolve and depth fill. Render thread.
     */
    public void drawProducerWindow() {
        prepare();
        for (var pass : OitPass.VALUES) {
            if (pass == OitPass.COEFFICIENTS && !hasCoefficients()) continue;
            drawProducers(pass);
        }
        composite();
    }

    /**
     * Warm-up: the composite and depth-fill programs, ahead of the first resolve.
     */
    public void warm() {
        composite.prepare(output.getColorViews());
        if (forwardWater == null) depthFill.prepare(List.of(), depth());
    }

    /**
     * Register active dimension plans on the render thread before Iris seals its sampler heap.
     */
    public static void registerSamplers(IrisRenderingPipeline parent) {
        for (var kind : SLOTS) {
            var plan = find(parent, kind);
            if (plan == null) continue;
            boolean shadow = plan.shadow();
            var pack = parent.getPackSamplers();
            if (kind == Slot.MAIN && plan.properties().oit(shadow).forward() != null) registerForwardLighting(parent);
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/oit/_flw_depthRange", true);
            pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/oit/_flw_blueNoise", true);
            var ranks = plan.properties().oit(shadow).ranks();
            for (int set = 0; set < ranks.length; set++)
                for (int layer = 0; layer < GuestOitCodegen.layers(ranks[set]); layer++)
                    pack.register(SamplerHeapLayout.Type.SAMPLER2D,
                            "flywheel/oit/_flw_coefficients" + set + '_' + layer, true);
            for (int slot = 0; slot < plan.buffers().length; slot++)
                pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/oit/_flw_accumulate" + slot, true);
            var forward = plan.properties().oit(shadow).forward();
            if (forward != null) {
                pack.register(SamplerHeapLayout.Type.SAMPLER2D, "flywheel/oit/_flw_forwardBackground", true);
                for (int slot = 0; slot < forward.waterBuffers().length; slot++)
                    pack.register(SamplerHeapLayout.Type.USAMPLER2D,
                            "flywheel/oit/_flw_forwardWaterRead" + slot, true);
            }
        }
    }

    // Forward lighting may be the only reader of colortex15. Vulkan builds its descriptor heap before
    // guest compilation, so both sides of the target need actual texture bindings during pack discovery.
    private static void registerForwardLighting(IrisRenderingPipeline parent) {
        var sampler = new ShaderResourceLayout.Descriptor("colortex15", ShaderResourceLayout.Kind.SAMPLER,
                "SAMPLER2D", 1, 0, 0, null, Set.of(PatchShaderType.FRAGMENT));
        var layout = new ShaderResourceLayout(0, Map.of(), List.of(sampler));
        var targets = ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets();
        for (var flipped : List.of(ImmutableSet.<Integer>of(), ImmutableSet.of(15))) {
            var resources = new ProgramSamplers(parent.getPackSamplers(), layout);
            IrisSamplers.addRenderTargetSamplers(resources, () -> flipped, targets, false, parent,
                    RenderTargetMipmapState.BASE);
            resources.finish();
        }
    }

    private static @Nullable Plan find(IrisRenderingPipeline parent, Slot slot) {
        if (slot == Slot.DH) return DistantHorizonsCompat.ACTIVE && FarVisuals.available() ? Dh.find(parent) : null;
        boolean shadow = slot == Slot.SHADOW;
        var properties = GuestProgramResolver.oitProperties(parent, shadow);
        if (properties == null || !properties.oit(shadow).enabled()) return null;
        var access = parent;
        var _ = ((ProgramFallbackResolverAccessor) ((IrisRenderingPipelineAccessor) access).flywheel$resolver()).flywheel$programs();
        var source = GuestProgramResolver.oitSource(parent, shadow);
        if (source == null || source.getGeometrySource().isPresent() || source.getTessControlSource().isPresent()
                || source.getTessEvalSource().isPresent()) return null;
        var directives = source.getDirectives();
        int[] buffers = shadow && directives.hasUnknownDrawBuffers()
                ? GuestProgramResolver.DEFAULT_SHADOW_BUFFERS : directives.getDrawBuffers();
        return admits(properties, source, buffers, shadow) ? new Plan(properties, source, buffers, slot) : null;
    }

    private static boolean admits(ContractProperties properties, ProgramSource source, int[] buffers, boolean shadow) {
        int count = 0;
        for (int rank : properties.oit(shadow).ranks()) count += GuestOitCodegen.layers(rank);
        int maximum = maxColorAttachments();
        if (count > maximum || buffers.length > maximum || !blendable(GpuFormat.RGBA32_FLOAT)
                || count != 0 && !blendable(GpuFormat.RGBA16_FLOAT)) {
            FlwBackend.LOGGER.info("Forward OIT unavailable for {}: coefficient attachments or blending unsupported",
                    source.getName());
            return false;
        }
        for (int buffer : buffers)
            if (!blendable(accumulateFormat(properties.oit(shadow).accumulate(buffer)))) {
                FlwBackend.LOGGER.info("Forward OIT unavailable for {}: accumulator blending unsupported for target {}",
                        source.getName(), buffer);
                return false;
            }
        return true;
    }

    private static List<BlendMode> contractBlends(Plan plan, int[] resolveBuffers) {
        var contract = ContractProgram.byName(plan.source().getName());
        BlendModeOverride override = plan.properties().blend(contract);
        BlendMode blend = override == null ? plan.shadow() ? null : new BlendMode(GL11C.GL_SRC_ALPHA,
                GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA) : override.blendMode();
        var blends = new ArrayList<>(Collections.nCopies(resolveBuffers.length, blend));
        for (var information : plan.properties().bufferBlend(contract))
            for (int i = 0; i < resolveBuffers.length; i++)
                if (resolveBuffers[i] == information.index()) blends.set(i, information.blendMode());
        return blends;
    }

    // Iris's DH program blend: source-over unless the pack's directives override it, globally or per buffer.
    private static BlendMode[] sourceBlends(ProgramSource source) {
        int[] buffers = source.getDirectives().getDrawBuffers();
        var global = source.getDirectives().getBlendModeOverride().orElse(null);
        var blends = new BlendMode[buffers.length];
        for (int slot = 0; slot < buffers.length; slot++) {
            blends[slot] = global == null ? new BlendMode(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                    GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA) : global.blendMode();
            for (var buffer : source.getDirectives().getBufferBlendOverrides())
                if (buffer.index() == buffers[slot]) blends[slot] = buffer.blendMode();
        }
        return blends;
    }

    // Weighted sums over every layer need float range; declared formats hold only the frontmost surface.
    private static GpuFormat accumulateFormat(ContractProperties.Accumulate accumulate) {
        return accumulate.coefficient() == ContractProperties.Accumulate.FRONTMOST ? accumulate.format().toGpuFormat()
                : GpuFormat.RGBA32_FLOAT;
    }

    static boolean blendable(GpuFormat format) {
        if (VkContext.isVulkanHost()) {
            try (var stack = MemoryStack.stackPush()) {
                var properties = VkFormatProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceFormatProperties(VkContext.device().vkDevice().getPhysicalDevice(),
                        VulkanConst.toVk(format), properties);
                return (properties.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT) != 0;
            }
        }
        var caps = GlCompat.CAPABILITIES;
        if (!(caps.OpenGL43 || caps.GL_ARB_internalformat_query2)) return false;
        return GL42C.glGetInternalformati(GL11C.GL_TEXTURE_2D, GlConst.toGlInternalId(format),
                GL43C.GL_FRAMEBUFFER_BLEND) != GL11C.GL_NONE;
    }

    static void retire(GpuTextureView view) {
        var texture = view.texture();
        Iris.getRenderBackend().retire(() -> {
            view.close();
            texture.close();
        });
    }

    public static void release(IrisRenderingPipeline pipeline) {
        if (owner == pipeline) release();
    }

    private static void release() {
        for (int i = 0; i < CACHED.length; i++) {
            if (CACHED[i] != null) CACHED[i].close();
            CACHED[i] = null;
        }
        checkedSlots = 0;
        owner = null;
    }

    GuestShaders.OitSpec spec(OitPass pass) {
        return new GuestShaders.OitSpec(pass, plan.properties().oit(plan.shadow()), plan.buffers(), plan.shadow());
    }

    private List<String> samplerNames() {
        var names = new ArrayList<>(List.of("_flw_depthRange", "_flw_blueNoise"));
        var forward = plan.properties().oit(plan.shadow()).forward();
        if (forward != null) names.add("_flw_forwardBackground");
        var ranks = plan.properties().oit(plan.shadow()).ranks();
        for (int set = 0; set < ranks.length; set++)
            for (int layer = 0; layer < GuestOitCodegen.layers(ranks[set]); layer++)
                names.add("_flw_coefficients" + set + '_' + layer);
        for (int slot = 0; slot < plan.buffers().length; slot++) names.add("_flw_accumulate" + slot);
        return names;
    }

    public boolean hasCoefficients() {
        return plan.properties().oit(plan.shadow()).ranks().length != 0;
    }

    public void prepare() {
        var depth = depth();
        if (width != depth.getWidth(0) || height != depth.getHeight(0)) {
            releaseTargets();
            width = depth.getWidth(0);
            height = depth.getHeight(0);
            storageWidth = width;
            storageHeight = height;
            var forward = plan.properties().oit(plan.shadow()).forward();
            if (forward != null) {
                forwardSnapshot = forward.snapshotRect(width, height);
                forwardCapture = forward.captureRect(width, height);
                storageWidth = forwardCapture.width();
                storageHeight = forwardCapture.height();
            }
            range = texture(GpuFormat.RGBA32_FLOAT);
            textures.put("_flw_depthRange", range);
            var ranks = plan.properties().oit(plan.shadow()).ranks();
            for (int set = 0; set < ranks.length; set++)
                for (int layer = 0; layer < GuestOitCodegen.layers(ranks[set]); layer++) {
                    var view = texture(GpuFormat.RGBA16_FLOAT);
                    coefficients.add(view);
                    textures.put("_flw_coefficients" + set + '_' + layer, view);
                }
            for (int slot = 0; slot < plan.buffers().length; slot++) {
                var view = texture(
                        accumulateFormat(plan.properties().oit(plan.shadow()).accumulate(plan.buffers()[slot])));
                accumulate.add(view);
                textures.put("_flw_accumulate" + slot, view);
            }
            if (forward != null) {
                forwardBackground = texture(forward.format.toGpuFormat(), 0, width, height);
                textures.put("_flw_forwardBackground", forwardBackground);
                forwardSurfaceClaim = texture(GpuFormat.R32_UINT, ShaderStorageBuffer.USAGE_STORAGE);
                textures.put("_flw_forwardSurfaceClaim", forwardSurfaceClaim);
                for (int slot = 0; slot < forward.waterBuffers().length; slot++) {
                    var payload = texture(GpuFormat.RGBA32_UINT, ShaderStorageBuffer.USAGE_STORAGE);
                    waterPayloads.add(payload);
                    textures.put("_flw_forwardWater" + slot, payload);
                    textures.put("_flw_forwardWaterRead" + slot, payload);
                }
            }
        }
        textures.put("_flw_blueNoise",
                NoiseTextures.BLUE_NOISE.#if MC >= 26.4 textureView() #else getTextureView() #endif);
        Iris.getRenderBackend().clearColors(List.of(range), new Vector4f(-1e30f, -1e30f, 0, 0));
        if (!coefficients.isEmpty())
            Iris.getRenderBackend().clearColors(coefficients, new Vector4f(0, 0, 0, 0));
        Iris.getRenderBackend().clearColors(accumulate, new Vector4f(0, 0, 0, 0));
        if (forwardSurfaceClaim != null)
            Iris.getRenderBackend().clearColors(List.of(forwardSurfaceClaim), new Vector4f(0, 0, 0, 0));
    }

    GpuTextureView depth() {
        if (plan.slot() == Slot.DH) return Dh.depth(parent);
        var access = parent;
        return plan.shadow() ? ((IrisRenderingPipelineAccessor) access).flywheel$shadowTargets().get()
                                                                       .getDepthTextureView(
                                                                               0) : ((IrisRenderingPipelineAccessor) access).flywheel$renderTargets()
                                                                                                                            .getDepthTextureView(
                                                                                                                                    0);
    }

    /**
     * The attachments {@link #colors} gives {@code pass}, from the plan's formats: producer programs build before
     * {@link #prepare} allocates them.
     */
    FramebufferDescription description(OitPass pass) {
        var formats = new GpuFormat[FramebufferDescription.MAX_COLOR_ATTACHMENTS];
        int count = 0;
        switch (pass) {
            case DEPTH_RANGE -> formats[count++] = GpuFormat.RGBA32_FLOAT;
            case COEFFICIENTS -> {
                for (int rank : plan.properties().oit(plan.shadow()).ranks())
                    for (int layer = 0; layer < GuestOitCodegen.layers(rank); layer++)
                        formats[count++] = GpuFormat.RGBA16_FLOAT;
            }
            case EVALUATE -> {
                for (int buffer : plan.buffers())
                    formats[count++] = accumulateFormat(plan.properties().oit(plan.shadow()).accumulate(buffer));
            }
        }
        return new FramebufferDescription(formats, count, depth().texture().getFormat());
    }

    List<GpuTextureView> colors(OitPass pass) {
        return switch (pass) {
            case DEPTH_RANGE -> List.of(range);
            case COEFFICIENTS -> coefficients;
            case EVALUATE -> accumulate;
        };
    }

    GpuTextureView texture(String name) {
        return textures.get(name);
    }

    /**
     * {@link #texture} bound as a storage image.
     */
    Supplier<GpuTextureView> image(String name) {
        return images.computeIfAbsent(name, key -> () -> texture(key));
    }

    public void composite() {
        var forward = plan.properties().oit(plan.shadow()).forward();
        if (forward != null) {
            forwardWater.draw(depth(), forwardCapture);
            forward.gathered();
            return;
        }
        composite(output.getColorViews(), null);
    }

    /**
     * Render-thread late resolve into the native lighting result, before the next pack stage consumes it.
     */
    public void compositeForward(GpuTextureView target) {
        if (forwardSnapshot.empty()) return;
        copy(target, forwardBackground,
                forwardSnapshot.x(), forwardSnapshot.y(), forwardSnapshot.width(), forwardSnapshot.height());
        if (forwardTarget != target) {
            forwardTarget = target;
            forwardColors = List.of(target);
        }
        composite(forwardColors, packedForward ? forwardSnapshot : null);
    }

    private void composite(List<GpuTextureView> colors, ForwardOit.SnapshotRect scissor) {
        long tick = Minecraft.getInstance().level.getGameTime();
        long frame = SystemTimeUniforms.COUNTER.getAsInt();
        if (scissor == null) composite.draw(colors, new ViewportData(1, 0, 0), tick, frame);
        else composite.flywheel$drawIndirect(colors, new ViewportData(1, 0, 0),
                command.slice(), scissor, tick, frame);
        if (plan.properties().oit(plan.shadow()).forward() == null)
            depthFill.draw(List.of(), depth(), textures, indices, command.slice());
    }

    /**
     * Copies a rectangle at matching source and destination coordinates.
     */
    private static void copy(GpuTextureView source, GpuTextureView destination, int x, int y, int width, int height) {
        RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(source.texture(), destination.texture(),
                0, x, y, x, y, width, height);
    }

    private GpuTextureView texture(GpuFormat format) {
        return texture(format, 0);
    }

    private GpuTextureView texture(GpuFormat format, int additionalUsage) {
        return texture(format, additionalUsage, storageWidth, storageHeight);
    }

    private GpuTextureView texture(GpuFormat format, int additionalUsage, int textureWidth, int textureHeight) {
        var texture = RenderSystem.getDevice()
                                  .createTexture("flywheel wavelet target", GpuTexture.USAGE_RENDER_ATTACHMENT
                                                  | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST | additionalUsage,
                                          format, textureWidth, textureHeight, 1, 1);
        return RenderSystem.getDevice().createTextureView(texture);
    }

    void bindViewport(IrisRenderPass pass) {
        if (packedForward) {
            pass.setViewport(0, 0, width, height);
            pass.enableScissor(0, 0, storageWidth, storageHeight);
        }
    }

    private void releaseTargets() {
        if (range != null) retire(range);
        if (forwardBackground != null) retire(forwardBackground);
        if (forwardSurfaceClaim != null) retire(forwardSurfaceClaim);
        forwardBackground = forwardTarget = null;
        forwardSurfaceClaim = null;
        forwardColors = null;
        coefficients.forEach(GuestOit::retire);
        coefficients.clear();
        accumulate.forEach(GuestOit::retire);
        accumulate.clear();
        waterPayloads.forEach(GuestOit::retire);
        waterPayloads.clear();
        textures.clear();
        range = null;
        width = height = 0;
    }

    @Override
    public void close() {
        releaseTargets();
        composite.destroy();
        depthFill.close();
        if (forwardWater != null) forwardWater.close();
        Iris.getRenderBackend().retire(indices::close);
        Iris.getRenderBackend().retire(command::close);
    }

    private record Plan(ContractProperties properties, ProgramSource source, int[] buffers, Slot slot) {
        boolean shadow() {
            return slot == Slot.SHADOW;
        }
    }

    /**
     * The main and shadow translucent passes, and DH's transparent terrain pass under the pack: its own targets,
     * blends and depth, resolved into DH's translucent framebuffer.
     */
    public enum Slot {
        MAIN, SHADOW, DH
    }

    /**
     * Content drawn into each pass of a slot's wavelet. Render thread.
     */
    public interface Producer {
        /**
         * Whether this frame has anything to draw.
         */
        boolean active();

        void draw(GuestOit oit, OitPass pass);
    }

    // Separate class: Iris's DH integration resolves only beside DH.
    private static final class Dh {
        // The 26.2 host graph's admission. Iris draws water with the terrain program when the pack has none; a deferred
        // profile captures its translucents instead.
        static @Nullable Plan find(IrisRenderingPipeline parent) {
            var source = parent.getDHWaterShader().or(parent::getDHTerrainShader).orElse(null);
            if (source == null || source.getParent().flywheel$deferredOit() != null
                    || source.getGeometrySource().isPresent() || source.getTessControlSource().isPresent()
                    || source.getTessEvalSource().isPresent() || source.getDirectives().hasUnknownDrawBuffers())
                return null;
            var admitted = GuestProgramResolver.oitProperties(parent, false);
            var authored = admitted == null ? ContractProperties.EMPTY.oit(false) : admitted.oit(false);
            int[] buffers = source.getDirectives().getDrawBuffers();
            boolean certified = Arrays.stream(buffers).allMatch(buffer -> authored.declared(buffer) != null);
            var formats = new InternalTextureFormat[buffers.length];
            for (int slot = 0; slot < buffers.length; slot++)
                formats[slot] = PackTargetSettings.of(source.getParent().getPackDirectives().getRenderTargetDirectives())
                                                  .get(buffers[slot]).getInternalFormat();
            var properties = ContractProperties.nativeForwardOit(source.getName(),
                    ContractProperties.hostEffects(source.getVertexSource().orElseThrow(), "main"),
                    ContractProperties.hostEffects(source.getFragmentSource().orElseThrow(), "main"), buffers, formats,
                    sourceBlends(source), certified, certified ? authored : ContractProperties.EMPTY.oit(false));
            if (properties == null || properties.oit(false).ranks().length == 0
                    || !admits(properties, source, buffers, false)) return null;
            return new Plan(properties, source, buffers, Slot.DH);
        }

        // The parent's own: its programs prepare while it is constructed, before it is the current pipeline.
        static GpuTextureView depth(IrisRenderingPipeline parent) {
            return parent.getDHCompat().getInstance().getDepthTexture(false);
        }
    }
}
