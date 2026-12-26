package dev.engine_room.flywheel.backend.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.indirect.ClassicSky;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Vanilla's depth-bin Improved Transparency as the engine's non-insert OIT: engine producers draw inside the
 * {@code RenderPassLayouts.OIT} subpass of their stage, either in vanilla's {@code executeOit} pass or, while vanilla
 * Improved Transparency is off, in the same pass over engine-owned targets ({@link #run}). Without
 * {@link #VANILLA_PASS}, every frame takes the engine-owned pass. Render thread only.
 */
public final class DepthBinOit {
    public static final String DEPTH_BOUNDS_SAMPLER = "DepthBoundsSampler";
    public static final String ACCUMULATE_SAMPLER = "AccumulateSampler";
    public static final String BINS0 = "Bins0";
    public static final String BINS1 = "Bins1";
    /**
     * Insert's preparation: vanilla's depth-bounds producers and opacity cull of main depth (attachment 0), without
     * the bins; its bounds in {@link OitFramebuffer#depthBoundsFormat()}.
     */
    public static final RenderPassLayout INSERT_BOUNDS;

    static {
        var builder = RenderPassLayout.builder("flywheel:oit/insert_bounds");
        var depth = builder.withAttachment(GpuFormat.D32_FLOAT);
        var bounds = builder.withAttachment(OitFramebuffer.depthBoundsFormat());
        var culled = builder.withAttachment(OitFramebuffer.depthBoundsFormat());
        var boundsSubpass = builder.withSubpass("Depth Bounds");
        boundsSubpass.withColorAttachment(bounds);
        boundsSubpass.withDepthAttachment(depth);
        var cullSubpass = builder.withSubpass("Depth Bounds Cull");
        cullSubpass.withInputAttachment(bounds);
        cullSubpass.withColorAttachment(culled);
        cullSubpass.withDepthAttachment(depth);
        INSERT_BOUNDS = builder.build();
    }

    /**
     * The engine-owned pass ({@link #run}): vanilla's {@code RenderPassLayouts.OIT} with its depth bounds in
     * {@link OitFramebuffer#depthBoundsFormat()}. Vanilla's own pass keeps RGBA32_FLOAT.
     */
    public static final RenderPassLayout LAYOUT = OitFramebuffer.depthBoundsFormat() == GpuFormat.RGBA32_FLOAT
            ? RenderPassLayouts.OIT
            : withFormat(RenderPassLayouts.OIT, GpuFormat.RGBA32_FLOAT, OitFramebuffer.depthBoundsFormat());
    /**
     * Whether vanilla's {@code executeOit} pass hosts the engine's producers and vanilla's targets take the insert
     * depth bounds: false where vanilla's RGBA32_FLOAT depth bounds cannot blend, whose producers then replay into the
     * engine-owned pass.
     */
    public static final boolean VANILLA_PASS = LAYOUT == RenderPassLayouts.OIT;

    /**
     * Vanilla's composite ({@code RenderPipelines.OIT_COMPOSITE}) writes the nearest bound's depth unconditionally, which
     * moves main depth behind opaque geometry under depth-test-off engine producers. Its program runs twice instead:
     * color without depth writes, then depth only under vanilla's reversed-Z test, keeping the nearer of the two.
     */
    private static final RenderPipeline COMPOSITE_COLOR = new CompositeVariant("color",
            RenderPipelines.OIT_COMPOSITE.getColorTargetStates().getFirst(),
            new DepthStencilState(CompareOp.ALWAYS_PASS, false));
    private static final RenderPipeline COMPOSITE_DEPTH = new CompositeVariant("depth",
            new ColorTargetState(Optional.empty(), 0), DepthStencilState.DEFAULT);

    private static @Nullable Inputs active;

    private DepthBinOit() {
    }

    public static OitMode mode(OitStage stage) {
        return switch (stage) {
            case DEPTH_BOUNDS -> OitMode.DEPTH_RANGE;
            case TRANSMITTANCE -> OitMode.GENERATE_COEFFICIENTS;
            case ACCUMULATE -> OitMode.EVALUATE;
        };
    }

    /**
     * The subpass drawing {@code stage}'s producers, in {@link #LAYOUT}.
     */
    public static RenderPassLayout.Subpass subpass(OitStage stage) {
        return LAYOUT.subpass(stage.subpass().index());
    }

    public static OitStage stage(OitMode mode) {
        return switch (mode) {
            case DEPTH_RANGE -> OitStage.DEPTH_BOUNDS;
            case GENERATE_COEFFICIENTS -> OitStage.TRANSMITTANCE;
            case EVALUATE -> OitStage.ACCUMULATE;
            case OFF -> throw new IllegalArgumentException("OitMode.OFF is not a producer stage");
        };
    }

    /**
     * Vanilla's {@code input_attachment_index} of an OIT input ({@code include/oit_depth_sample.glsl},
     * {@code include/oit_sample.glsl}, {@code core/oit_composite.fsh}); engine GL programs declare these inputs as
     * plain samplers, so their pipelines take the index from here.
     */
    public static int inputAttachmentIndex(String uniform) {
        return switch (uniform) {
            case DEPTH_BOUNDS_SAMPLER -> 0;
            case ACCUMULATE_SAMPLER -> 1;
            case BINS0 -> 2;
            case BINS1 -> 3;
            case "Bins2" -> 4;
            case "Bins3" -> 5;
            default -> throw new IllegalArgumentException("Not a vanilla OIT input attachment: " + uniform);
        };
    }

    @FunctionalInterface
    public interface StageDraw {
        /**
         * Inside {@code stage.subpass()}; the pass already holds {@code inputs} as its {@code DepthBoundsSampler} and
         * {@code Bins} uniforms.
         */
        void draw(OitStage stage, RenderPass pass, Inputs inputs);
    }

    /**
     * A stage's input attachments: {@code depthBounds} is the culled bounds after {@link OitStage#DEPTH_BOUNDS}.
     */
    public record Inputs(GpuTextureView depthBounds, GpuTextureView bins0, GpuTextureView bins1) {
    }

    /**
     * Runs engine producers recorded into {@code pass}'s current subpass; Vulkan selects their pipelines for it.
     * {@code inputs}: a depth-bin stage's input attachments.
     */
    public static void draw(RenderPass pass, @Nullable Inputs inputs, Runnable draws) {
        if (VkContext.isVulkanHost()) {
            VkNativeOitPass.within(pass, inputs, draws);
            return;
        }
        active = inputs;
        try {
            draws.run();
        } finally {
            active = null;
        }
    }

    /**
     * GL: the drawing depth-bin stage's input attachments, for producers that bind raw textures; inside {@link #draw}.
     */
    public static Inputs inputs() {
        return Objects.requireNonNull(active, "Depth-bin inputs outside a producer stage");
    }

    /**
     * Vanilla's {@code executeOit} pass over {@code framebuffer}'s prepared targets with only {@code draw}'s
     * producers, composited into {@code color}/{@code depth}. Outside any render pass.
     */
    public static void run(CommandEncoder encoder, OitFramebuffer framebuffer, GpuTextureView color,
                           GpuTextureView depth, StageDraw draw) {
        try (RenderPass pass = encoder.createRenderPass(framebuffer.depthBinDescriptor(color, depth))) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform(DEPTH_BOUNDS_SAMPLER, framebuffer.depthBoundsView());
            pass.setUniform(BINS0, framebuffer.coefficientsView(0));
            pass.setUniform(BINS1, framebuffer.coefficientsView(1));
            var inputs = new Inputs(framebuffer.depthBoundsView(), framebuffer.coefficientsView(0),
                    framebuffer.coefficientsView(1));
            for (OitStage stage : OitMode.NATIVE_STAGES) {
                if (ClassicSky.hasLayers()) {
                    var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
                    pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.blitClouds(stage),
                            pass.activeSubpass()));
                    if (ClassicSky.clouds()) {
                        blitLayer(pass, nearest, framebuffer.cloudsColorView(), framebuffer.cloudsDepthView());
                    }
                    if (ClassicSky.weather()) {
                        blitLayer(pass, nearest, framebuffer.weatherColorView(), framebuffer.weatherDepthView());
                    }
                }
                draw.draw(stage, pass, inputs);
                if (stage == OitStage.DEPTH_BOUNDS) {
                    pass.nextSubpass();
                    pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.BLIT_DEPTH_BOUNDS,
                            pass.activeSubpass()));
                    pass.draw(3, 1, 0, 0);
                    pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.OIT_DEPTH_BOUNDS_CULL,
                            pass.activeSubpass()));
                    pass.draw(3, 1, 0, 0);
                    pass.setUniform(DEPTH_BOUNDS_SAMPLER, framebuffer.culledBoundsView());
                    inputs = new Inputs(framebuffer.culledBoundsView(), inputs.bins0(), inputs.bins1());
                }
                pass.nextSubpass();
            }
            pass.setUniform(ACCUMULATE_SAMPLER, framebuffer.accumulateView());
            composite(pass);
        }
    }

    // Vanilla's blit_clouds takes premultiplied color and reads the layer's depth for each OIT stage.
    private static void blitLayer(RenderPass pass, GpuSampler nearest, GpuTextureView color, GpuTextureView depth) {
        pass.setUniform("InSampler", color, nearest);
        pass.setUniform("InDepthSampler", depth, nearest);
        pass.draw(3, 1, 0, 0);
    }

    /**
     * The composite subpass's draws, in place of vanilla's single composite draw; the pass holds the composite inputs.
     */
    public static void composite(RenderPass pass) {
        pass.setPipeline(RenderSystem.getCompiledPipeline(COMPOSITE_COLOR, pass.activeSubpass()));
        pass.draw(3, 1, 0, 0);
        pass.setPipeline(RenderSystem.getCompiledPipeline(COMPOSITE_DEPTH, pass.activeSubpass()));
        pass.draw(3, 1, 0, 0);
    }

    /**
     * Warm the depth-bin composite, the cloud blits vanilla only precompiles under Improved Transparency,
     * and the bounds cull where it differs from vanilla's.
     */
    public static void precompileComposite() {
        for (OitStage stage : OitMode.NATIVE_STAGES) {
            RenderSystem.getCompiledPipeline(RenderPipelines.blitClouds(stage), subpass(stage));
        }
        var composite = LAYOUT.subpass(RenderPassLayouts.OIT_COMPOSITE_SUBPASS.index());
        RenderSystem.getCompiledPipeline(COMPOSITE_COLOR, composite);
        RenderSystem.getCompiledPipeline(COMPOSITE_DEPTH, composite);
        if (!VANILLA_PASS) {
            var cull = LAYOUT.subpass(RenderPassLayouts.OIT_DEPTH_BOUNDS_CULL_SUBPASS.index());
            RenderSystem.getCompiledPipeline(RenderPipelines.BLIT_DEPTH_BOUNDS, cull);
            RenderSystem.getCompiledPipeline(RenderPipelines.OIT_DEPTH_BOUNDS_CULL, cull);
        }
    }

    /**
     * {@code layout} with its {@code from} attachments in {@code to}; its subpasses unchanged.
     */
    private static RenderPassLayout withFormat(RenderPassLayout layout, GpuFormat from, GpuFormat to) {
        var builder = RenderPassLayout.builder("flywheel:oit");
        var attachments = new ArrayList<RenderPassLayout.Builder.Attachment>();
        for (GpuFormat format : layout.attachmentFormats()) {
            attachments.add(builder.withAttachment(format == from ? to : format));
        }
        for (RenderPassLayout.Subpass subpass : layout.subpasses()) {
            var copy = builder.withSubpass(subpass.name());
            for (byte i : subpass.inputAttachments()) copy.withInputAttachment(i < 0 ? null : attachments.get(i));
            for (byte i : subpass.colorAttachments()) copy.withColorAttachment(i < 0 ? null : attachments.get(i));
            if (subpass.depthStencilAttachment() >= 0) {
                copy.withDepthAttachment(attachments.get(subpass.depthStencilAttachment()));
            }
        }
        return builder.build();
    }

    private static final class CompositeVariant extends RenderPipeline {
        private CompositeVariant(String target, ColorTargetState color, DepthStencilState depth) {
            RenderPipeline base = RenderPipelines.OIT_COMPOSITE;
            super(ResourceUtil.rl("pipeline/oit_composite_" + target), base.getShaders(), base.getShaderDefines(),
                    base.getBindGroupLayouts(), new ColorTargetState[]{color}, depth, base.getPolygonMode(),
                    base.isCull(), base.getVertexFormatBindings().toArray(VertexFormat[]::new),
                    base.getPrimitiveTopology(), base.pushConstantSize());
        }
    }
}
