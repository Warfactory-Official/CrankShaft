package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.material.WriteMask;
import dev.engine_room.flywheel.backend.engine.far.FarLayerCapture;
import dev.engine_room.flywheel.backend.engine.far.FarLayerPixels;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.lib.material.CutoutShaders;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
#if MC >= 26.4
import net.minecraft.client.renderer.texture.TextureResources;
#else
import net.minecraft.client.renderer.texture.DynamicTexture;
#endif
import net.minecraft.core.Vec3i;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.system.MemoryUtil;

import java.util.List;
import java.util.Map;

/**
 * Emissive retained layers of every distance and host, shaded by the pack's emissive program in the main view and
 * routed as additive guests are: no LoD translucent program has an emissive contract. Render thread.
 */
public final class FarLayerMainGuest {
    /**
     * Emissive records carry their light weighted by alpha and coverage at alpha one, so one lightning blend adds
     * each class's light; colour only, as an additive guest.
     */
    public static final Material EMISSIVE = SimpleMaterial.builder()
                                                          .transparency(Transparency.LIGHTNING)
                                                          .cutout(CutoutShaders.OFF)
                                                          .backfaceCulling(false)
                                                          .writeMask(WriteMask.COLOR)
                                                          .build();
    private static final int ZERO_BYTES = 6 * 64;
    private static final Matrix4f PROJECTION = new Matrix4f();
    private static final Matrix4f INVERSE_PROJECTION = new Matrix4f();
    private static final Matrix4f VIEW_TO_WORLD = new Matrix4f();
    private static final Matrix4f WORLD_TO_VIEW = new Matrix4f();
    private static final Vector3f ORIGIN = new Vector3f();
    private static final Vector2f HIT_SIZE = new Vector2f();
    private static float radius;
    private static @Nullable FarLayerPixels pixels;
    private static @Nullable GpuBuffer zero;
    #if MC >= 26.4
    private static @Nullable TextureResources white;
    #else
    private static @Nullable DynamicTexture white;
    #endif

    private FarLayerMainGuest() {
    }

    /**
     * Whether this frame has emissive records for {@link #drawEmissive}.
     */
    public static boolean emissivePending() {
        return FarLayerIrisBridge.INSTANCE.emissive();
    }

    /**
     * Emissive records after the frame's additive guests of the same pass, through {@code program}: the colour pass,
     * or the depth-only redraw ({@code depthFill}). {@code buffers}: the guests' blocks of that pass;
     * {@code origin}: their render origin.
     */
    public static void drawEmissive(GuestPipelines.Program program, Map<String, List<GpuBufferSlice>> buffers,
                                    Vec3i origin, boolean depthFill) {
        prepare();
        var bridge = FarLayerIrisBridge.INSTANCE;
        var frame = bridge.frame();
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        PROJECTION.set(frame.projection());
        PROJECTION.invert(INVERSE_PROJECTION);
        WORLD_TO_VIEW.set(frame.modelView());
        WORLD_TO_VIEW.invert(VIEW_TO_WORLD);
        var camera = frame.camera().position();
        ORIGIN.set((float) (camera.x - origin.getX()), (float) (camera.y - origin.getY()),
                (float) (camera.z - origin.getZ()));
        HIT_SIZE.set(target.width, target.height);
        // The depth fill stays within the vanilla radius: past it the pack hands LoD content over where main depth is
        // clear, which a written record would block.
        radius = depthFill ? LodCompat.vanillaRadius() : Float.POSITIVE_INFINITY;
        if (program.materialMaps()) {
            FarMaterialTextures.refresh((IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable());
            FarMaterialTextures.buffers(buffers);
        }
        var view = bridge.view(frame.projection(), frame.modelView(), target.width, target.height, true, true);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        // Records past the main far plane test the main depth there at that plane; nothing else enables the clamp.
        // Vulkan bakes it into the program's pipelines (DepthClamps).
        boolean gl = !VkContext.isVulkanHost();
        if (gl) GL11C.glEnable(GL32C.GL_DEPTH_CLAMP);
        try {
            bridge.drawEmissive(view, window -> shade(program, buffers, window, nearest));
        } finally {
            if (gl) GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
        }
    }

    private static void shade(GuestPipelines.Program program, Map<String, List<GpuBufferSlice>> buffers,
                              FarLayerCapture.Window window, GpuSampler sampler) {
        pixels.prepare(window.hits(), window.maximumHits());
        int materials = pixels.materials();
        if (materials == 0) return;
        buffers.put("_FlwFarHits", List.of(window.hits().slice()));
        buffers.put("_FlwFarHitMapping", List.of(pixels.mapping().slice()));
        buffers.put(UNIFORMS.block(), List.of(UNIFORMS.write()));
        try (var pass = program.open()) {
            pass.setVertexBuffer(0, zero.slice());
            pass.setVertexBuffer(1, zero.slice());
            program.bind(pass, buffers, Map.of(), white.#if MC >= 26.4 textureView() #else getTextureView() #endif,
                    sampler);
            pass.drawIndirect(pixels.commands().slice(0, (long) materials * FarLayerPixels.COMMAND_BYTES),
                    materials);
        }
    }

    /**
     * The far-layer inputs of guest programs fed records: hoisted while one builds, written per draw.
     */
    static final HostUniforms UNIFORMS = new HostUniforms("_FlwFarLayerMain")
            .uniformMatrix("_flw_farLayerProjection", () -> PROJECTION)
            .uniformMatrix("_flw_farLayerInverseProjection", () -> INVERSE_PROJECTION)
            .uniformMatrix("_flw_farLayerViewToWorld", () -> VIEW_TO_WORLD)
            .uniformMatrix("_flw_farLayerWorldToView", () -> WORLD_TO_VIEW)
            .uniform3f("_flw_farLayerOrigin", () -> ORIGIN)
            .uniform2f("_flw_farHitSize", () -> HIT_SIZE)
            .uniform1f("_flw_farLayerRadius", () -> radius);

    private static void prepare() {
        if (pixels == null) pixels = FarLayerPixels.create();
        if (zero == null) {
            var bytes = MemoryUtil.memCalloc(ZERO_BYTES);
            try {
                zero = RenderSystem.getDevice().createBuffer(() -> "flywheel far layer zero vertices",
                        GpuBuffer.USAGE_VERTEX, bytes);
            } finally {
                MemoryUtil.memFree(bytes);
            }
        }
        if (white == null) {
            #if MC >= 26.4
            try (var image = new NativeImage(1, 1, false)) {
                image.fillRect(0, 0, 1, 1, 0xffffffff);
                white = TextureResources.from2dImage(() -> "flywheel far layer white", image);
            }
            #else
            var image = new NativeImage(1, 1, false);
            image.fillRect(0, 0, 1, 1, 0xffffffff);
            white = new DynamicTexture(() -> "flywheel far layer white", image);
            #endif
        }
    }

    /**
     * Whether the compute grouping its records is published.
     */
    static boolean ready() {
        prepare();
        // Fails closed on a Vulkan device without depth clamping.
        return pixels.ready() && (!VkContext.isVulkanHost() || VkCaps.DEPTH_CLAMP_NEGOTIATED);
    }

    /**
     * With the capture services, at pipeline release.
     */
    static void reset() {
        if (pixels != null) pixels.close();
        if (zero != null) zero.close();
        if (white != null) white.close();
        UNIFORMS.close();
        pixels = null;
        zero = null;
        white = null;
    }
}
