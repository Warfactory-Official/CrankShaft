package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.VkFarPrograms;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkImage;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.function.Consumer;

/**
 * A Vulkan chain's extra producers for one frame, the main view's {@link MainOitHooks} or a LoD host's: the opaque
 * depth they test against, taken before any window opens, and their draws into the chain's windows. Render thread.
 */
final class VkOitProducers {
    private static final int SOURCE = 16 + VkShaderTransform.FAR_SAMPLER_BASE;
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private @Nullable VkImage snapshot;
    private MainOitHooks.@Nullable Provider provider;
    private @Nullable Consumer<VkRawOitPass> producer;
    private boolean emission;
    private @Nullable RawOitTarget target;
    private int depthFormat;

    /**
     * Selects this frame's producers for {@code mode}'s chain; none while the snapshot kernel is unbuilt.
     */
    boolean select(@Nullable OitInsertMode mode) {
        provider = snapshotReady() ? MainOitHooks.select(mode) : null;
        producer = provider == null ? null : provider::draw;
        emission = provider != null && provider.hasEmission();
        return provider != null;
    }

    /**
     * Selects a host's producers drawing into {@code target}'s chain; {@code emission}: they include emissive ones.
     */
    void host(RawOitTarget target, boolean emission, Consumer<VkRawOitPass> producer) {
        provider = null;
        this.target = target;
        this.emission = emission;
        this.producer = producer;
    }

    static boolean snapshotReady() {
        return VkPrograms.get().far().kernel(VkFarPrograms.Source.OPAQUE_SNAPSHOT) != null;
    }

    boolean hasEmission() {
        return producer != null && emission;
    }

    /**
     * Begins the selected producers' view and snapshots {@code depth}'s opaque scene, outside any pass.
     */
    void begin(GpuTextureView color, GpuTextureView depth, int width, int height) {
        if (producer == null) return;
        if (provider != null) target = provider.begin(color, depth, width, height);
        depthFormat = VkContext.colorFormat(depth);
        var cmd = VkContext.beginCommands();
        if (snapshot == null || snapshot.width() != width || snapshot.height() != height) {
            if (snapshot != null) snapshot.delete();
            snapshot = new VkImage(cmd, VK10.VK_FORMAT_R32_SFLOAT, width, height, 1, 1,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, false);
        }
        var kernel = VkPrograms.get().far().kernel(VkFarPrograms.Source.OPAQUE_SNAPSHOT);
        // The opaque passes publish depth to fragment readers only; the last frame's producers still sample it.
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                        | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.pipeline().handle());
        writer.sampler(SOURCE, VkContext.imageView(depth), sampler())
              .image(VkShaderTransform.FAR_IMAGE_BASE, snapshot.view());
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.pipeline().layout());
        VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(width, 8), Mth.positiveCeilDiv(height, 8), 1);
        VkCmd.publish(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.submitCommands(cmd);
    }

    /**
     * Draws the producers into the chain's window open on {@code cmd}; {@code reads}: the window's transparency
     * reads, bound with each draw rather than through the reserved bindless slots.
     */
    void draw(VkCommandBuffer cmd, @Nullable OitMode wavelet, @Nullable OitInsertMode insert, boolean emission,
              VkRawOitPass.Route route, Consumer<VkDescriptorWriter> reads, @Nullable VkMlabBuffers storage) {
        if (producer == null || emission && !this.emission) return;
        producer.accept(new VkRawOitPass(target, wavelet, insert, emission, cmd, route,
                #if MC >= 26.3 VkNativeOitPass.engineSubpass() #else null #endif, reads, storage, snapshot.view(),
                sampler(), depthFormat));
    }

    private static long sampler() {
        return VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
    }

    void delete() {
        if (snapshot != null) snapshot.delete();
        snapshot = null;
    }
}
