package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.Samplers;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.gl.GlLayerTexture;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import net.minecraft.client.Minecraft;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.opengl.*;
import org.lwjgl.vulkan.VK10;

import java.util.Optional;
import java.util.OptionalDouble;

public class OitFramebuffer {
    public static final GpuFormat COEFFICIENTS_FORMAT = GpuFormat.RGBA16_FLOAT;
    public static final GpuFormat ACCUMULATE_FORMAT = GpuFormat.RGBA16_FLOAT;
    public static final GpuFormat NEAREST_DEPTH_FORMAT = GpuFormat.R32_FLOAT;
    #if MC >= 26.3
    private static final GpuFormat DEPTH_BOUNDS_FORMAT = blendableBoundsFormat(GpuFormat.RGBA32_FLOAT);
    #endif
    /**
     * Two-channel instance bounds save blend bandwidth. When the attachment has only {@code .rg},
     * resolve reconstructs device depth from the near bound.
     */
    public static final GpuFormat INSTANCE_BOUNDS_FORMAT = instanceBoundsFormat();
    /**
     * Instance producers -> {@link #instanceBoundsView}; oit_bounds_merge.frag MAXes it into the bounds.
     */
    public static final boolean SPLIT_INSTANCE_BOUNDS = depthBoundsFormat() != INSTANCE_BOUNDS_FORMAT;

    private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    private static final long BYTES_PER_PIXEL = 8L * 4L + 8L;
    private static final Vector4fc ZERO = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
    private final GpuTexture[] coefficients = new GpuTexture[4];
    private final GpuTextureView[] coefficientsView = new GpuTextureView[4];
    private GpuTexture depthBounds;
    private GpuTexture accumulate;
    private int glCoefficientsArrayId;
    private GpuTextureView depthBoundsView;
    private GpuTexture instanceBounds;
    private GpuTextureView instanceBoundsView;
    // Borrowed until the level frame completes; the native opacity-cull pass owns this view.
    private GpuTextureView nativeDepthBoundsView;
    private GpuTextureView accumulateView;
    private GpuTexture emission;
    private GpuTextureView emissionView;
    private long emissionBytes;
    private GpuTexture nearestDepth;
    private GpuTextureView nearestDepthView;
    private long nearestDepthBytes;

    #if MC < 26.3
    private GpuTexture cloudsColor;
    private GpuTexture cloudsDepth;
    private GpuTextureView cloudsColorView;
    private GpuTextureView cloudsDepthView;
    private long cloudsBytes;

    private GpuTexture weatherColor;
    private GpuTexture weatherDepth;
    private GpuTextureView weatherColorView;
    private GpuTextureView weatherDepthView;
    private long weatherBytes;
    #endif

    private int lastWidth = -1;
    private int lastHeight = -1;
    private long trackedBytes;

    public OitFramebuffer() {
    }

    private static int createGlCoefficientsArray(int width, int height) {
        int id = GlStateOps._genTexture();
        GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, id);
        GL42C.glTexStorage3D(GL30C.GL_TEXTURE_2D_ARRAY, 1, GL30C.GL_RGBA16F, width, height, 4);
        GL11C.glTexParameteri(GL30C.GL_TEXTURE_2D_ARRAY, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL30C.GL_TEXTURE_2D_ARRAY, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL30C.GL_TEXTURE_2D_ARRAY, GL12C.GL_TEXTURE_MAX_LEVEL, 0);
        GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, 0);
        return id;
    }

    public void prepare() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepare(target.width, target.height);
    }

    /**
     * Allocates wavelet targets for the caller's viewport, outside any frontend render pass.
     */
    public void prepare(int width, int height) {
        prepareSize(width, height);
        ensureChainTargets();
    }

    public void prepareSize() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepareSize(target.width, target.height);
    }

    public void prepareSize(int width, int height) {
        nativeDepthBoundsView = null;
        maybeResize(width, height);
    }

    public void releaseChainTargets() {
        deleteChainTargets();
    }

    public GpuTextureView depthBoundsView() {
        return nativeDepthBoundsView != null ? nativeDepthBoundsView : depthBoundsView;
    }

    public void useDepthBounds(GpuTextureView view) {
        nativeDepthBoundsView = view;
    }

    public GpuTextureView instanceBoundsView() {
        return instanceBoundsView;
    }

    public GpuTextureView coefficientsView(int layer) {
        return coefficientsView[layer];
    }

    public void bindOitReads(RenderPass pass, OitMode mode, GpuTextureView blueNoiseView, GpuSampler oitSampler,
                             GpuSampler noiseSampler) {
        if (mode == OitMode.DEPTH_RANGE) {
            return;
        }
        pass.setUniform("_flw_depthRange", depthBoundsView(), oitSampler);
        pass.setUniform("_flw_blueNoise", blueNoiseView, noiseSampler);
        if (mode == OitMode.EVALUATE) {
            bindCoefficients(pass, oitSampler);
        }
    }

    public void bindCoefficients(RenderPass pass, GpuSampler sampler) {
        if (glCoefficientsArrayId != 0) {
            bindCoefficientsArrayRaw();
            return;
        }
        pass.setUniform("_flw_coefficients0", coefficientsView[0], sampler);
        pass.setUniform("_flw_coefficients1", coefficientsView[1], sampler);
        pass.setUniform("_flw_coefficients2", coefficientsView[2], sampler);
        pass.setUniform("_flw_coefficients3", coefficientsView[3], sampler);
    }

    public void bindCoefficientsArrayRaw() {
        Samplers.COEFFICIENTS_ARRAY.makeActive();
        GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, glCoefficientsArrayId);
        GL33C.glBindSampler(Samplers.COEFFICIENTS_ARRAY.number, 0);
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

    public void prepareNearestDepth() {
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        prepareNearestDepth(target.width, target.height);
    }

    public void prepareNearestDepth(int width, int height) {
        maybeResize(width, height);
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

    #if MC < 26.3
    public void prepareCloudsLayer() {
        if (cloudsColor != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        cloudsColor = device.createTexture(() -> "flywheel:oit/clouds_color", USAGE, GpuFormat.RGBA8_UNORM, lastWidth,
                lastHeight, 1, 1);
        cloudsColorView = device.createTextureView(cloudsColor);
        cloudsDepth = device.createTexture(() -> "flywheel:oit/clouds_depth", USAGE, GpuFormat.D32_FLOAT, lastWidth,
                lastHeight, 1, 1);
        cloudsDepthView = device.createTextureView(cloudsDepth);
        cloudsBytes = (long) lastWidth * lastHeight * 8L;
        FlwMemoryTracker._allocGpuMemory(cloudsBytes);
    }

    public GpuTextureView cloudsColorView() {
        return cloudsColorView;
    }

    public GpuTextureView cloudsDepthView() {
        return cloudsDepthView;
    }

    public void seedCloudsDepth(CommandEncoder encoder, GpuTexture mainDepth) {
        encoder.copyTextureToTexture(mainDepth, cloudsDepth, 0, 0, 0, 0, 0, lastWidth, lastHeight);
    }

    public RenderPassDescriptor cloudsLayerDescriptor() {
        return RenderPassOps.builder(() -> "flywheel:oit/clouds_layer")
                            .withColorAttachment(cloudsColorView,
                                    Optional.of(new Vector4f(0.0f, 0.0f, 0.0f, 0.0f)))
                            .withDepthAttachment(cloudsDepthView, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    public void prepareWeatherLayer() {
        if (weatherColor != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        weatherColor = device.createTexture(() -> "flywheel:oit/weather_color", USAGE, GpuFormat.RGBA8_UNORM, lastWidth,
                lastHeight, 1, 1);
        weatherColorView = device.createTextureView(weatherColor);
        weatherDepth = device.createTexture(() -> "flywheel:oit/weather_depth", USAGE, GpuFormat.D32_FLOAT, lastWidth,
                lastHeight, 1, 1);
        weatherDepthView = device.createTextureView(weatherDepth);
        weatherBytes = (long) lastWidth * lastHeight * 8L;
        FlwMemoryTracker._allocGpuMemory(weatherBytes);
    }

    public GpuTextureView weatherColorView() {
        return weatherColorView;
    }

    public GpuTextureView weatherDepthView() {
        return weatherDepthView;
    }

    public void seedWeatherDepth(CommandEncoder encoder, GpuTexture mainDepth) {
        encoder.copyTextureToTexture(mainDepth, weatherDepth, 0, 0, 0, 0, 0, lastWidth, lastHeight);
    }

    public RenderPassDescriptor weatherLayerDescriptor() {
        return RenderPassOps.builder(() -> "flywheel:oit/weather_layer")
                            .withColorAttachment(weatherColorView,
                                    Optional.of(new Vector4f(0.0f, 0.0f, 0.0f, 0.0f)))
                            .withDepthAttachment(weatherDepthView, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }
    #endif

    public static GpuFormat depthBoundsFormat() {
        #if MC >= 26.3
        // Vanilla BLIT_DEPTH_BOUNDS / OIT_DEPTH_BOUNDS_CULL read .ba.
        return DEPTH_BOUNDS_FORMAT;
        #else
        return INSTANCE_BOUNDS_FORMAT;
        #endif
    }

    private static GpuFormat instanceBoundsFormat() {
        #if MC >= 26.3
        // Both instance and terrain producers use the same shader encoding with FP16 bounds.
        if (DEPTH_BOUNDS_FORMAT == GpuFormat.RGBA16_FLOAT) {
            return DEPTH_BOUNDS_FORMAT;
        }
        #endif
        return blendableBoundsFormat(GpuFormat.RG32_FLOAT);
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

    public RenderPassDescriptor depthRangeDescriptor(GpuTextureView mainDepth, float far) {
        return RenderPassOps.builder(() -> "flywheel:oit/depth_range")
                            .withColorAttachment(depthBoundsView,
                                    Optional.of(new Vector4f(-far, -far, 0.0f, 0.0f)))
                            .withDepthAttachment(mainDepth, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    public RenderPassDescriptor instanceDepthRangeDescriptor(GpuTextureView mainDepth, float far) {
        return RenderPassOps.builder(() -> "flywheel:oit/instance_depth_range")
                            .withColorAttachment(instanceBoundsView,
                                    Optional.of(new Vector4f(-far, -far, 0.0f, 0.0f)))
                            .withDepthAttachment(mainDepth, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    public RenderPassDescriptor coefficientsDescriptor(GpuTextureView mainDepth) {
        return coefficientsDescriptor(mainDepth, Optional.of(ZERO));
    }

    /**
     * {@link #coefficientsDescriptor} without its clears, after {@link #clearCoefficients}: Blaze3D's GL backend
     * clears a pass's colour attachment i > 0 only once its cached framebuffer draws to i (26.2: from that
     * framebuffer's first draw, which a pass without engine producers never issues; 26.3: from its second pass).
     */
    public RenderPassDescriptor glCoefficientsDescriptor(GpuTextureView mainDepth) {
        return coefficientsDescriptor(mainDepth, Optional.empty());
    }

    public void clearCoefficients(CommandEncoder encoder) {
        for (GpuTexture coefficient : coefficients) encoder.clearColorTexture(coefficient, ZERO);
    }

    private RenderPassDescriptor coefficientsDescriptor(GpuTextureView mainDepth, Optional<Vector4fc> clear) {
        return RenderPassOps.builder(() -> "flywheel:oit/coefficients")
                            .withColorAttachment(coefficientsView[0], clear)
                            .withColorAttachment(coefficientsView[1], clear)
                            .withColorAttachment(coefficientsView[2], clear)
                            .withColorAttachment(coefficientsView[3], clear)
                            .withDepthAttachment(mainDepth, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    public RenderPassDescriptor accumulateDescriptor(GpuTextureView mainDepth) {
        return RenderPassOps.builder(() -> "flywheel:oit/accumulate")
                            .withColorAttachment(accumulateView,
                                    Optional.of(new Vector4f(0.0f, 0.0f, 0.0f, 0.0f)))
                            .withDepthAttachment(mainDepth, OptionalDouble.empty())
                            .withRenderArea(fullArea())
                            .build();
    }

    public RenderPassDescriptor emissionDescriptor(GpuTextureView mainDepth) {
        return RenderPassOps.builder(() -> "flywheel:oit/emission")
                            .withColorAttachment(emissionView,
                                    Optional.of(new Vector4f(0.0f, 0.0f, 0.0f, 0.0f)))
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

    private void maybeResize(int width, int height) {
        if (lastWidth == width && lastHeight == height) {
            return;
        }
        lastWidth = width;
        lastHeight = height;
        deleteTargets();
    }

    private void ensureChainTargets() {
        if (depthBounds != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        GpuFormat boundsFormat = depthBoundsFormat();
        depthBounds = device.createTexture(() -> "flywheel:oit/depth_bounds", USAGE, boundsFormat, lastWidth,
                lastHeight, 1, 1);
        depthBoundsView = device.createTextureView(depthBounds);
        long splitBytes = 0;
        if (SPLIT_INSTANCE_BOUNDS) {
            instanceBounds = device.createTexture(() -> "flywheel:oit/instance_bounds", USAGE, INSTANCE_BOUNDS_FORMAT,
                    lastWidth, lastHeight, 1, 1);
            instanceBoundsView = device.createTextureView(instanceBounds);
            splitBytes = INSTANCE_BOUNDS_FORMAT.blockSize();
        }
        if (!VkContext.isVulkanHost() && OitConfig.coefficientArray()) {
            glCoefficientsArrayId = createGlCoefficientsArray(lastWidth, lastHeight);
            for (int i = 0; i < 4; i++) {
                int viewId = GlStateOps._genTexture();
                GL43C.glTextureView(viewId, GL11C.GL_TEXTURE_2D, glCoefficientsArrayId, GL30C.GL_RGBA16F, 0, 1, i, 1);
                coefficients[i] = GlLayerTexture.wrap(viewId, "flywheel:oit/coefficients" + i, COEFFICIENTS_FORMAT,
                        lastWidth, lastHeight);
                coefficientsView[i] = device.createTextureView(coefficients[i]);
            }
        } else {
            for (int i = 0; i < 4; i++) {
                int layer = i;
                coefficients[i] = device.createTexture(() -> "flywheel:oit/coefficients" + layer, USAGE,
                        COEFFICIENTS_FORMAT, lastWidth, lastHeight, 1, 1);
                coefficientsView[i] = device.createTextureView(coefficients[i]);
            }
        }
        accumulate = device.createTexture(() -> "flywheel:oit/accumulate", USAGE, ACCUMULATE_FORMAT, lastWidth,
                lastHeight, 1, 1);
        accumulateView = device.createTextureView(accumulate);

        trackedBytes = (long) lastWidth * lastHeight * (BYTES_PER_PIXEL + boundsFormat.blockSize() + splitBytes);
        FlwMemoryTracker._allocGpuMemory(trackedBytes);
    }

    private void deleteChainTargets() {
        nativeDepthBoundsView = null;
        if (depthBoundsView != null) {
            depthBoundsView.close();
            depthBoundsView = null;
        }
        if (depthBounds != null) {
            depthBounds.close();
            depthBounds = null;
        }
        if (instanceBoundsView != null) {
            instanceBoundsView.close();
            instanceBoundsView = null;
        }
        if (instanceBounds != null) {
            instanceBounds.close();
            instanceBounds = null;
        }
        for (int i = 0; i < 4; i++) {
            if (coefficientsView[i] != null) {
                coefficientsView[i].close();
                coefficientsView[i] = null;
            }
            if (coefficients[i] != null) {
                coefficients[i].close();
                coefficients[i] = null;
            }
        }
        if (glCoefficientsArrayId != 0) {
            GlStateOps._deleteTexture(glCoefficientsArrayId);
            glCoefficientsArrayId = 0;
        }
        if (accumulateView != null) {
            accumulateView.close();
            accumulateView = null;
        }
        if (accumulate != null) {
            accumulate.close();
            accumulate = null;
        }
        FlwMemoryTracker._freeGpuMemory(trackedBytes);
        trackedBytes = 0;
    }

    private void deleteTargets() {
        deleteChainTargets();
        if (emissionView != null) {
            emissionView.close();
            emissionView = null;
        }
        if (emission != null) {
            emission.close();
            emission = null;
        }
        FlwMemoryTracker._freeGpuMemory(emissionBytes);
        emissionBytes = 0;
        if (nearestDepthView != null) {
            nearestDepthView.close();
            nearestDepthView = null;
        }
        if (nearestDepth != null) {
            nearestDepth.close();
            nearestDepth = null;
        }
        FlwMemoryTracker._freeGpuMemory(nearestDepthBytes);
        nearestDepthBytes = 0;
        #if MC < 26.3
        if (cloudsColorView != null) {
            cloudsColorView.close();
            cloudsColorView = null;
        }
        if (cloudsColor != null) {
            cloudsColor.close();
            cloudsColor = null;
        }
        if (cloudsDepthView != null) {
            cloudsDepthView.close();
            cloudsDepthView = null;
        }
        if (cloudsDepth != null) {
            cloudsDepth.close();
            cloudsDepth = null;
        }
        FlwMemoryTracker._freeGpuMemory(cloudsBytes);
        cloudsBytes = 0;

        if (weatherColorView != null) {
            weatherColorView.close();
            weatherColorView = null;
        }
        if (weatherColor != null) {
            weatherColor.close();
            weatherColor = null;
        }
        if (weatherDepthView != null) {
            weatherDepthView.close();
            weatherDepthView = null;
        }
        if (weatherDepth != null) {
            weatherDepth.close();
            weatherDepth = null;
        }
        FlwMemoryTracker._freeGpuMemory(weatherBytes);
        weatherBytes = 0;
        #endif
    }
}
