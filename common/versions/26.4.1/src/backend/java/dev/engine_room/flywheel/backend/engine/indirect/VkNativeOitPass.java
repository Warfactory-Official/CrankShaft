package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkMaterialPipeline;
import net.minecraft.client.renderer.oit.OitStage;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * 26.4: the Renderpearl render pass whose current subpass engine Vulkan producers record into (vanilla's OIT pass, an
 * engine-owned depth-bin pass, or the insert emission pass); outside one, producers draw in engine-owned dynamic
 * rendering with their own handles. Render thread only.
 */
public final class VkNativeOitPass {
    private static @Nullable Active active;

    private VkNativeOitPass() {
    }

    /**
     * Records {@code draws} into {@code pass}'s current subpass; {@code inputs}: a depth-bin stage's input
     * attachments.
     */
    public static void within(RenderPass pass, DepthBinOit.@Nullable Inputs inputs, Runnable draws) {
        RenderSystem.assertOnRenderThread();
        if (active != null) throw new IllegalStateException("Engine Vulkan render pass scopes cannot nest");
        active = new Active(VkContext.subpass(pass), inputs);
        try {
            draws.run();
        } finally {
            active = null;
        }
    }

    /**
     * The current subpass, which engine pipelines drawing there take as their variant; null outside a scope.
     */
    public static VkGraphicsPipeline.@Nullable Subpass engineSubpass() {
        return active == null ? null : active.subpass;
    }

    /**
     * Explicitly used by OIT bind sites; ordinary pipeline handles and classic paths remain direct.
     */
    public static long enginePipeline(VkMaterialPipeline pipeline) {
        return enginePipeline(pipeline, null);
    }

    /**
     * {@code depth}: a material pipeline's baked depth state.
     */
    public static long enginePipeline(VkMaterialPipeline pipeline, VkGraphicsPipeline.@Nullable DepthState depth) {
        return pipeline.variant(active == null ? null : active.subpass, depth);
    }

    /**
     * The drawing depth-bin stage's input attachments read by {@code mode}'s producers.
     */
    public static void writeInputs(VkDescriptorWriter writer, OitMode mode) {
        if (mode == OitMode.DEPTH_RANGE) return;
        var inputs = Objects.requireNonNull(Objects.requireNonNull(active, "OIT inputs outside a render pass").inputs,
                "OIT inputs outside a depth-bin stage");
        writer.inputAttachment(14, VkContext.imageView(inputs.depthBounds()));
        if (mode == OitMode.EVALUATE) {
            writer.inputAttachment(24, VkContext.imageView(inputs.bins0()));
            writer.inputAttachment(25, VkContext.imageView(inputs.bins1()));
        }
    }

    /**
     * Render thread, ahead of worker builds: resolves every subpass their producers request through
     * {@link #engineSubpasses}, as {@code VkContext.subpass} resolves on the render thread only.
     */
    public static void prepareSubpasses() {
        RenderSystem.assertOnRenderThread();
        for (OitStage stage : OitMode.NATIVE_STAGES) VkContext.subpass(DepthBinOit.subpass(stage));
        VkContext.subpass(NativeOitWarmup.emissionSubpass());
    }

    /**
     * The depth-bin subpass drawing {@code mode}'s producers (as {@code NativeVkEngineWarmup} warms them).
     */
    public static List<VkGraphicsPipeline.Subpass> engineSubpasses(OitMode mode, boolean _) {
        return List.of(VkContext.subpass(DepthBinOit.subpass(DepthBinOit.stage(mode))));
    }

    /**
     * Insert producers draw in engine-owned dynamic rendering; {@code emission}: the emission readers' pass.
     */
    public static List<VkGraphicsPipeline.Subpass> engineSubpasses(OitInsertMode _, boolean emission) {
        return emission ? List.of(VkContext.subpass(NativeOitWarmup.emissionSubpass())) : List.of();
    }

    private record Active(VkGraphicsPipeline.Subpass subpass, DepthBinOit.@Nullable Inputs inputs) {
    }
}
