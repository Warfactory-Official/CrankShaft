package dev.engine_room.flywheel.backend.vk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
#if MC >= 26.4
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
#endif
#if MC >= 26.3
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
#endif
import dev.engine_room.flywheel.backend.NoiseTextures;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
#endif
import dev.engine_room.flywheel.backend.compile.VkCompilationTasks;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorHeap;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#endif
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

public final class VkContext {
    #if MC >= 26.4
    private static final Map<RenderPassLayout.Subpass, VkGraphicsPipeline.Subpass> SUBPASSES = new HashMap<>();
    #endif
    private static final Supplier<String> RAW_COMMANDS = () -> "flw/raw";
    private static final Map<String, Label> LABELS = new HashMap<>();
    private static boolean labelsUnavailable;

    private VkContext() {
    }

    public static boolean isVulkanHost() {
        return activeBackend() instanceof VulkanDevice;
    }

    public static VulkanDevice device() {
        if (!(activeBackend() instanceof VulkanDevice vulkanDevice)) {
            throw new IllegalStateException("Flywheel's Vulkan backend requires an active Vulkan GpuDevice");
        }
        return vulkanDevice;
    }

    public static VkDevice vkDevice() {
        return device().vkDevice();
    }

    public static long vma() {
        return device().vma();
    }

    public static long imageView(GpuTextureView view) {
        return ((VulkanGpuTextureView) view).vkImageView();
    }

    public static long sampler(GpuSampler sampler) {
        return ((VulkanGpuSampler) sampler).vkSampler();
    }

    public static long buffer(GpuBuffer buffer) {
        return ((VulkanGpuBuffer) buffer).vkBuffer();
    }

    public static int colorFormat(GpuTextureView view) {
        return VulkanConst.toVk(view.texture().getFormat());
    }

    public static int mainColorFormat() {
        return colorFormat(Objects.requireNonNull(Minecraft.getInstance().gameRenderer.mainRenderTarget()
                                                                .getColorTextureView()));
    }

    public static int mainDepthFormat() {
        GpuTexture depth = Objects.requireNonNull(Minecraft.getInstance().gameRenderer.mainRenderTarget()
                                                           .getDepthTexture());
        return VulkanConst.toVk(depth.getFormat());
    }

    // Metal rejects a pipeline/attachment stencil-format mismatch; NVIDIA tolerates it.
    public static int stencilFormat(int depthFormat) {
        return depthFormat == VK12.VK_FORMAT_D32_SFLOAT_S8_UINT || depthFormat == VK12.VK_FORMAT_D24_UNORM_S8_UINT
                ? depthFormat : VK12.VK_FORMAT_UNDEFINED;
    }

    public static void attachDepth(MemoryStack stack, VkRenderingInfo rendering, GpuTextureView depthView) {
        long view = imageView(depthView);
        rendering.pDepthAttachment(loadStore(stack, view));
        if (depthView.texture().getFormat().hasStencilAspect()) {
            rendering.pStencilAttachment(loadStore(stack, view));
        }
    }

    private static VkRenderingAttachmentInfo loadStore(MemoryStack stack, long view) {
        return VkRenderingAttachmentInfo.calloc(stack)
                                        .sType$Default()
                                        .imageView(view)
                                        .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                                        .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
                                        .storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
    }

    public static VulkanCommandEncoder encoder() {
        return device().createCommandEncoder();
    }

    /** Render-thread access to the native pass while its host facade is open; the result cannot outlive it. */
    public static VulkanRenderPass renderPass(RenderPass pass) {
        #if MC >= 26.3
        return (VulkanRenderPass) ((FrontendRenderPass) pass).backend;
        #else
        return (VulkanRenderPass) pass.backend;
        #endif
    }

    #if MC >= 26.4
    /**
     * The device-lifetime render pass Minecraft begins for {@code layout}'s passes, compatible with every load/store
     * permutation of it.
     */
    public static long vkRenderPass(RenderPassLayout layout) {
        return device().renderpassCache().getRenderPass(layout);
    }

    /**
     * Render thread: {@link #subpass(RenderPassLayout.Subpass)} of the open pass's active subpass.
     */
    public static VkGraphicsPipeline.Subpass subpass(RenderPass pass) {
        return subpass(pass.activeSubpass());
    }

    /**
     * Render thread: the raw-pipeline compatibility of {@code subpass}, one instance per compatible subpass. A raw
     * pipeline's blend {@code i} writes color attachment {@code i}; attachments past its blends are not written.
     */
    public static VkGraphicsPipeline.Subpass subpass(RenderPassLayout.Subpass subpass) {
        return SUBPASSES.computeIfAbsent(subpass, key -> {
            var formats = key.renderPassLayout().attachmentFormats();
            int[] colorFormats = new int[key.colorAttachments().size()];
            int[] sources = new int[colorFormats.length];
            for (int i = 0; i < colorFormats.length; i++) {
                int attachment = key.colorAttachments().getByte(i);
                colorFormats[i] = attachment < 0 ? VK12.VK_FORMAT_UNDEFINED : VulkanConst.toVk(formats.get(attachment));
                sources[i] = i;
            }
            int depthFormat = key.depthStencilAttachment() < 0 ? VK12.VK_FORMAT_UNDEFINED
                    : VulkanConst.toVk(formats.get(key.depthStencilAttachment()));
            return new VkGraphicsPipeline.Subpass(vkRenderPass(key.renderPassLayout()), key.index(), depthFormat,
                    colorFormats, sources);
        });
    }
    #endif

    public static void deferDestroy(Destroyable destroyable) {
        if (VkCompilationTasks.deferCleanup(destroyable)) return;
        encoder().queueForDestroy(destroyable);
    }

    /**
     * Render thread, from {@code VulkanDevice.close} ahead of its encoder (which flushes deferred destroys), allocator
     * and device: the engine's process-lifetime objects. Per-world engines are gone with their level.
     */
    public static void shutdown() {
        VK12.vkDeviceWaitIdle(vkDevice());
        #if MC >= 26.3
        RenderPipelineCompiler.reset();
        #endif
        #if MC >= 26.4
        SUBPASSES.clear();
        #endif
        VkPrograms.kill();
        VkShaderCompiler.shutdown();
        VkPipelineCaches.shutdown();
        VkBindlessTable.destroy();
        VkDescriptorHeap.destroy();
        VkGpuTimer.setEnabled(false);
        if (NoiseTextures.BLUE_NOISE != null) {
            NoiseTextures.BLUE_NOISE.close();
            NoiseTextures.BLUE_NOISE = null;
        }
        LABELS.values().forEach(Label::free);
        LABELS.clear();
    }

    public static VkCommandBuffer beginCommands() {
        VulkanCommandEncoder encoder = encoder();
        if (encoder.currentRenderPass != null) {
            throw new IllegalStateException("Flywheel raw commands must not record inside an open vanilla RenderPass");
        }
        VkCommandBuffer cmd = encoder.commandBuffer();
        checkpoint(cmd, CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS, RAW_COMMANDS);
        return cmd;
    }

    public static void submitCommands(VkCommandBuffer cmd) {
        checkpoint(cmd, CheckpointExtension.CheckpointType.END_RENDER_PASS, RAW_COMMANDS);
    }

    private static void checkpoint(VkCommandBuffer cmd, CheckpointExtension.CheckpointType type,
                                   Supplier<String> name) {
        encoder().checkpointStorage.recordCheckpoint(cmd, type, name);
    }

    /**
     * Render thread. Each distinct {@code name} is encoded once and retained until {@link #shutdown}: pass only names
     * from a fixed set.
     */
    public static void pushLabel(VkCommandBuffer cmd, String name) {
        Label label = LABELS.computeIfAbsent(name, Label::new);
        checkpoint(cmd, CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS, label.name);
        VkGpuTimer.push(cmd, name);
        if (labelsUnavailable) {
            return;
        }
        try {
            EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT(cmd, label.info);
        } catch (Throwable _) {
            labelsUnavailable = true;
        }
    }

    public static void popLabel(VkCommandBuffer cmd) {
        VkGpuTimer.pop(cmd);
        if (labelsUnavailable) {
            return;
        }
        try {
            EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT(cmd);
        } catch (Throwable _) {
            labelsUnavailable = true;
        }
    }

    private static final class Label {
        final Supplier<String> name;
        final VkDebugUtilsLabelEXT info;

        Label(String name) {
            this.name = () -> name;
            info = VkDebugUtilsLabelEXT.calloc().sType$Default().pLabelName(MemoryUtil.memUTF8(name));
        }

        void free() {
            MemoryUtil.memFree(info.pLabelName());
            info.free();
        }
    }

    private static @Nullable GpuDeviceBackend activeBackend() {
        GpuDevice device = RenderSystem.tryGetDevice();
        #if MC >= 26.3
        return device == null ? null : ((FrontendGpuDevice) device).backend;
        #else
        return device == null ? null : device.backend;
        #endif
    }
}
