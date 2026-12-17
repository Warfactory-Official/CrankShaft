package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VK10;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Engine-owned OIT targets: vanilla's depth-bin attachments for frames without vanilla Improved Transparency
 * ({@link #depthBinDescriptor}), and the insert chain's emission and nearest-depth targets.
 */
public class OitFramebuffer {
    /** The transmittance bin targets. */
    public static final GpuFormat COEFFICIENTS_FORMAT = GpuFormat.RGBA16_FLOAT;
    public static final GpuFormat ACCUMULATE_FORMAT = GpuFormat.RGBA16_FLOAT;
    public static final GpuFormat NEAREST_DEPTH_FORMAT = GpuFormat.R32_FLOAT;
    private static final GpuFormat DEPTH_BOUNDS_FORMAT = blendableBoundsFormat(GpuFormat.RGBA32_FLOAT);
    /** The instance coverage target; FP16 depth bounds share their format. */
    public static final GpuFormat INSTANCE_BOUNDS_FORMAT = DEPTH_BOUNDS_FORMAT == GpuFormat.RGBA16_FLOAT
            ? DEPTH_BOUNDS_FORMAT : blendableBoundsFormat(GpuFormat.RG32_FLOAT);
    /** Instance producers write the bounds of vanilla's depth-bounds subpass directly. */
    public static final boolean SPLIT_INSTANCE_BOUNDS = false;
    public static final int BINS = LevelRenderer.OIT_TRANSMITTANCE_TARGET_COUNT;

    private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    private final GpuTexture[] bins = new GpuTexture[BINS];
    private final GpuTextureView[] binsView = new GpuTextureView[BINS];
    private GpuTexture depthBounds;
    private GpuTextureView depthBoundsView;
    private GpuTexture culledBounds;
    private GpuTextureView culledBoundsView;
    private GpuTexture accumulate;
    private GpuTextureView accumulateView;
    private GpuTexture emission;
    private GpuTextureView emissionView;
    private long emissionBytes;
    private GpuTexture nearestDepth;
    private GpuTextureView nearestDepthView;
    private long nearestDepthBytes;

    private int lastWidth = -1;
    private int lastHeight = -1;
    private long boundsBytes;
    private long binBytes;

    public OitFramebuffer() {
    }

    /**
     * Vanilla's RGBA32_FLOAT, or its blendable fallback: engine-owned targets then use {@link DepthBinOit#LAYOUT}.
     */
    public static GpuFormat depthBoundsFormat() {
        return DEPTH_BOUNDS_FORMAT;
    }

    private static GpuFormat blendableBoundsFormat(GpuFormat preferred) {
        // The depth bounds use MAX blending, which some Vulkan drivers only support at reduced precision.
        int required = VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT;
        if (VkContext.isVulkanHost() && !VkCaps.supportsFormat(VulkanConst.toVk(preferred), required)) {
            if (VkCaps.supportsFormat(VK10.VK_FORMAT_R32G32B32A32_SFLOAT, required)) {
                return GpuFormat.RGBA32_FLOAT;
            }
            if (VkCaps.supportsFormat(VK10.VK_FORMAT_R16G16B16A16_SFLOAT, required)) {
                return GpuFormat.RGBA16_FLOAT;
            }
        }
        return preferred;
    }

    public void prepare() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepare(target.width, target.height);
    }

    /**
     * Allocates the depth-bin targets for the caller's viewport, outside any frontend render pass.
     */
    public void prepare(int width, int height) {
        prepareSize(width, height);
        ensureBoundsTargets();
        ensureBinTargets();
    }

    /**
     * Allocates the depth-bounds targets alone, for insert's depth bounds without {@link DepthBinOit#VANILLA_PASS}.
     */
    public void prepareBounds(int width, int height) {
        prepareSize(width, height);
        ensureBoundsTargets();
    }

    public void prepareSize() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepareSize(target.width, target.height);
    }

    public void prepareSize(int width, int height) {
        if (lastWidth == width && lastHeight == height) {
            return;
        }
        lastWidth = width;
        lastHeight = height;
        deleteTargets();
    }

    /** Insert frames: the bins, and the depth bounds where vanilla's targets take insert's. */
    public void releaseChainTargets() {
        deleteBinTargets();
        if (DepthBinOit.VANILLA_PASS) deleteBoundsTargets();
    }

    public GpuTextureView depthBoundsView() {
        return depthBoundsView;
    }

    public GpuTextureView culledBoundsView() {
        return culledBoundsView;
    }

    public GpuTextureView coefficientsView(int bin) {
        return binsView[bin];
    }

    public GpuTextureView accumulateView() {
        return accumulateView;
    }

    public GpuTextureView emissionView() {
        return emissionView;
    }

    public GpuTextureView nearestDepthView() {
        return nearestDepthView;
    }

    /**
     * Vanilla's {@code executeOit} attachments and clears over these targets ({@link DepthBinOit#LAYOUT}).
     */
    public RenderPassDescriptor depthBinDescriptor(GpuTextureView color, GpuTextureView depth) {
        var builder = RenderPassDescriptor.builder(() -> "flywheel:oit", DepthBinOit.LAYOUT);
        builder.withAttachment(color);
        builder.withAttachment(depth);
        builder.withAttachmentDontStore(depthBoundsView, LevelRenderer.DEPTH_BOUNDS_CLEAR_COLOR);
        builder.withAttachmentDontLoadDontStore(culledBoundsView);
        for (GpuTextureView view : binsView) builder.withAttachmentDontStore(view, LevelRenderer.ZERO_CLEAR_COLOR);
        builder.withAttachmentDontStore(accumulateView, LevelRenderer.ZERO_CLEAR_COLOR);
        return builder.build(fullArea());
    }

    public void prepareNearestDepth() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepareNearestDepth(target.width, target.height);
    }

    public void prepareNearestDepth(int width, int height) {
        prepareSize(width, height);
        if (nearestDepth != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        nearestDepth = device.createTexture(() -> "flywheel:oit/mlab_nearest_depth", USAGE, NEAREST_DEPTH_FORMAT,
                lastWidth, lastHeight, 1, 1);
        nearestDepthView = device.createTextureView(nearestDepth);
        nearestDepthBytes = (long) lastWidth * lastHeight * 4L;
        FlwMemoryTracker._allocGpuMemory(nearestDepthBytes);
    }

    public void prepareEmission() {
        if (emission != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        emission = device.createTexture(() -> "flywheel:oit/emission", USAGE, ACCUMULATE_FORMAT, lastWidth,
                lastHeight, 1, 1);
        emissionView = device.createTextureView(emission);
        emissionBytes = (long) lastWidth * lastHeight * 8L;
        FlwMemoryTracker._allocGpuMemory(emissionBytes);
    }

    public RenderPassDescriptor emissionDescriptor(GpuTextureView mainDepth) {
        return RenderPassOps.builder(() -> "flywheel:oit/emission")
                            .withColorAttachment(emissionView, Optional.of(new Vector4f(0.0f, 0.0f, 0.0f, 0.0f)))
                            .withDepthAttachment(mainDepth, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    private RenderPass.RenderArea fullArea() {
        return new RenderPass.RenderArea(0, 0, lastWidth, lastHeight);
    }

    public void delete() {
        deleteTargets();
    }

    private void ensureBoundsTargets() {
        if (depthBounds != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        GpuFormat boundsFormat = depthBoundsFormat();
        depthBounds = device.createTexture(() -> "flywheel:oit/depth_bounds", USAGE, boundsFormat, lastWidth,
                lastHeight, 1, 1);
        depthBoundsView = device.createTextureView(depthBounds);
        culledBounds = device.createTexture(() -> "flywheel:oit/depth_bounds_culled", USAGE, boundsFormat, lastWidth,
                lastHeight, 1, 1);
        culledBoundsView = device.createTextureView(culledBounds);
        boundsBytes = (long) lastWidth * lastHeight * 2L * boundsFormat.blockSize();
        FlwMemoryTracker._allocGpuMemory(boundsBytes);
    }

    private void ensureBinTargets() {
        if (accumulate != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        for (int i = 0; i < BINS; i++) {
            int bin = i;
            bins[i] = device.createTexture(() -> "flywheel:oit/transmittance" + bin, USAGE, COEFFICIENTS_FORMAT,
                    lastWidth, lastHeight, 1, 1);
            binsView[i] = device.createTextureView(bins[i]);
        }
        accumulate = device.createTexture(() -> "flywheel:oit/accumulate", USAGE, ACCUMULATE_FORMAT, lastWidth,
                lastHeight, 1, 1);
        accumulateView = device.createTextureView(accumulate);
        binBytes = (long) lastWidth * lastHeight * (BINS * COEFFICIENTS_FORMAT.blockSize()
                + ACCUMULATE_FORMAT.blockSize());
        FlwMemoryTracker._allocGpuMemory(binBytes);
    }

    private void deleteBoundsTargets() {
        if (depthBounds != null) {
            depthBoundsView.close();
            depthBounds.close();
            culledBoundsView.close();
            culledBounds.close();
            depthBoundsView = culledBoundsView = null;
            depthBounds = culledBounds = null;
        }
        FlwMemoryTracker._freeGpuMemory(boundsBytes);
        boundsBytes = 0;
    }

    private void deleteBinTargets() {
        if (accumulate != null) {
            for (int i = 0; i < BINS; i++) {
                binsView[i].close();
                bins[i].close();
                binsView[i] = null;
                bins[i] = null;
            }
            accumulateView.close();
            accumulate.close();
            accumulateView = null;
            accumulate = null;
        }
        FlwMemoryTracker._freeGpuMemory(binBytes);
        binBytes = 0;
    }

    private void deleteTargets() {
        deleteBinTargets();
        deleteBoundsTargets();
        if (emission != null) {
            emissionView.close();
            emission.close();
            emissionView = null;
            emission = null;
        }
        FlwMemoryTracker._freeGpuMemory(emissionBytes);
        emissionBytes = 0;
        if (nearestDepth != null) {
            nearestDepthView.close();
            nearestDepth.close();
            nearestDepthView = null;
            nearestDepth = null;
        }
        FlwMemoryTracker._freeGpuMemory(nearestDepthBytes);
        nearestDepthBytes = 0;
    }
}
