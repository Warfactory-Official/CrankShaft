package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.material.WriteMask;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.RenderPassUniforms;
import dev.engine_room.flywheel.backend.engine.far.FarLayerPixels;
import dev.engine_room.flywheel.backend.engine.far.GlFarLayerPixels;
import dev.engine_room.flywheel.backend.engine.far.FarStore;
import dev.engine_room.flywheel.lib.material.CutoutShaders;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.Vec3i;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Retained layers inside the vanilla radius as main content, shaded by the pack's main translucent program among the
 * guest translucents after all opaque geometry: in deferred capture, in each forward OIT producer pass, or in the plain
 * pass. A pack whose Voxy translucent targets are none of that program's targets hands them to main only where no main
 * opaque geometry was drawn ({@code depthtex1 == 1}: Sundial and SEUS GFME {@code deferred99}, Mellow
 * {@code deferred1}), which holds for its own LoD content beyond the radius but not for retained layers inside it.
 * The Voxy host pass keeps the records beyond the radius, so every record has one producer. Emissive records take the
 * pack's emissive program at every distance and every host, routed as additive guests are: no LoD translucent program
 * has an emissive contract. Render thread.
 */
public final class FarLayerMainGuest {
    /**
     * Captured albedo and light carry the retained material: no texture, cutout or live light volume.
     */
    static final Material MATERIAL = SimpleMaterial.builder()
                                                   .transparency(Transparency.TRANSLUCENT)
                                                   .cutout(CutoutShaders.OFF)
                                                   .backfaceCulling(false)
                                                   .build();
    /**
     * Emissive records carry their light weighted by alpha and coverage at alpha one, so one lightning blend adds
     * each class's light; colour only, as an additive guest.
     */
    static final Material EMISSIVE = SimpleMaterial.builder()
                                                   .transparency(Transparency.LIGHTNING)
                                                   .cutout(CutoutShaders.OFF)
                                                   .backfaceCulling(false)
                                                   .writeMask(WriteMask.COLOR)
                                                   .build();
    private static final int UBO_INSTANCE_DRAW = 11;
    private static final int ZERO_BYTES = 6 * 64;
    private static @Nullable GlFarLayerPixels pixels;
    private static @Nullable RenderPassUniforms uniforms;
    private static @Nullable GpuBuffer zero;
    private static @Nullable DynamicTexture white;
    private static @Nullable RenderContext uniformFrame;

    private FarLayerMainGuest() {
    }

    /**
     * The passes emissive records draw through, wherever the frame's additive guests draw.
     */
    public enum EmissivePass {
        /**
         * The colour pass: the translucent seam, or before the deferred passes where the pack writes emissive guests
         * into its G-buffer.
         */
        COLOR,
        /**
         * The depth-only redraw after it, where colour-only additive guests take one.
         */
        DEPTH_FILL,
        /**
         * The late light capture in place of the colour pass, where the pack's deferred transparency takes it.
         */
        LIGHT_CAPTURE
    }

    /**
     * Whether this frame's bridge has main-owned retained layers for the guest translucents.
     */
    public static boolean pending() {
        return FarLayerIrisBridge.mainGuestView() != null;
    }

    /**
     * Whether this frame has emissive records for {@link #drawEmissive}.
     */
    public static boolean emissivePending() {
        return FarLayerIrisBridge.emissiveView() != null;
    }

    /**
     * After the guest draws of the same pass: deferred capture or the plain pass ({@code oit} null), or forward OIT
     * producer {@code oit}. {@code modelView}, {@code origin} and {@code constantAmbientLight} are the frame's guest
     * render values.
     */
    public static void draw(String label, @Nullable OitPass oit, Matrix4fc modelView, Vec3i origin,
                            boolean constantAmbientLight) {
        var view = FarLayerIrisBridge.mainGuestView();
        if (view == null) return;
        RenderPipeline pipeline = GuestPipelines.farLayer(oit);
        if (pipeline == null) return;
        shade(label, view, pipeline, MATERIAL, FarStore.LayerClass.SOURCE_OVER.bit(), modelView, origin,
                constantAmbientLight, LodCompat.vanillaRadius());
    }

    /**
     * Emissive records as the frame's additive guests draw: after them in {@code pass}, with the same values as
     * {@link #draw}.
     */
    public static void drawEmissive(String label, EmissivePass pass, Matrix4fc modelView, Vec3i origin,
                                    boolean constantAmbientLight) {
        var view = FarLayerIrisBridge.emissiveView();
        if (view == null) return;
        RenderPipeline pipeline = GuestPipelines.farLayerEmissive(pass);
        // Depth only where the colour pass draws.
        if (pipeline == null || pass == EmissivePass.DEPTH_FILL
                && GuestPipelines.farLayerEmissive(EmissivePass.COLOR) == null) return;
        // Records past the main far plane test the main depth there at that plane; nothing else enables the clamp.
        // The depth fill stays within the vanilla radius: past it the pack hands LoD content over where main depth is
        // clear, which a written record would block.
        GL11C.glEnable(GL32C.GL_DEPTH_CLAMP);
        try {
            shade(label, view, pipeline, EMISSIVE, FarStore.LayerClass.EMISSIVE.bit(), modelView, origin,
                    constantAmbientLight, pass == EmissivePass.DEPTH_FILL ? LodCompat.vanillaRadius()
                            : Float.POSITIVE_INFINITY);
        } finally {
            GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
        }
    }

    private static void shade(String label, FarLayerIrisBridge.MainGuestView view, RenderPipeline pipeline,
                              Material material, int classes, Matrix4fc modelView, Vec3i origin,
                              boolean constantAmbientLight, float radius) {
        var iris = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        var program = GuestPipelines.program(pipeline);
        prepare();
        if (uniformFrame != view.frame()) {
            uniformFrame = view.frame();
            uniforms.beginFrame(origin, constantAmbientLight);
        }
        var properties = uniforms.material(MaterialEncoder.packProperties(material));
        var camera = view.camera();
        float originX = (float) (camera.x - origin.getX());
        float originY = (float) (camera.y - origin.getY());
        float originZ = (float) (camera.z - origin.getZ());
        var minecraft = Minecraft.getInstance();
        var target = minecraft.gameRenderer.mainRenderTarget();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GuestProgram.setModelView(modelView);
        FarLayerIrisBridge.drawMainGuest(view.layers(), classes, window -> {
            pixels.prepare(window.hits(), window.maximumHits());
            GuestSsbos.bindForGuest(iris);
            FarMaterialTextures.bind();
            var transforms = RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f(modelView));
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> label,
                    target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(),
                    OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", transforms);
                pass.setVertexBuffer(0, zero.slice());
                pass.setVertexBuffer(1, zero.slice());
                pass.setIndexBuffer(zero, IndexType.INT);
                pass.setUniform("Sampler0", white.getTextureView(), nearest);
                pass.setUniform("Sampler1", minecraft.gameRenderer.overlayTexture().getTextureView(), linear);
                pass.setUniform("Sampler2", minecraft.gameRenderer.lightmap(), linear);
                pass.setUniform("_FlwRenderOrigin", uniforms.renderOriginSlice());
                pass.setRenderPipeline(pipeline);
                pass.drawIndexed(0, 0, 0, 0, 0);
                bindUniform(properties);
                program.setupFarLayer(view.projection(), view.inverseProjection(), view.viewToWorld(),
                        view.worldToView(), originX, originY, originZ, view.width(), view.height(), radius);
                GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, FarLayerPixels.HIT_BINDING,
                        ((GlBuffer) window.hits()).handle());
                pixels.draw();
            }
        });
    }

    private static void prepare() {
        if (pixels == null) pixels = new GlFarLayerPixels();
        if (uniforms == null) uniforms = new RenderPassUniforms();
        if (zero == null) {
            var bytes = MemoryUtil.memCalloc(ZERO_BYTES);
            try {
                zero = RenderSystem.getDevice().createBuffer(() -> "flywheel far layer zero vertices",
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX, bytes);
            } finally {
                MemoryUtil.memFree(bytes);
            }
        }
        if (white == null) {
            var image = new NativeImage(1, 1, false);
            image.fillRect(0, 0, 1, 1, 0xffffffff);
            white = new DynamicTexture(() -> "flywheel far layer white", image);
        }
    }

    /**
     * Whether the compute grouping its records and every guest program {@code pipeline} draws them through are published.
     */
    static boolean ready(IrisRenderingPipeline pipeline) {
        prepare();
        return pixels.ready() && GuestPipelines.farLayerReady(pipeline);
    }

    /**
     * {@link #ready} for the emissive records' passes.
     */
    static boolean emissiveReady(IrisRenderingPipeline pipeline) {
        prepare();
        return pixels.ready() && GuestPipelines.farLayerEmissiveReady(pipeline);
    }

    private static void bindUniform(GpuBufferSlice slice) {
        GL30C.glBindBufferRange(GL31C.GL_UNIFORM_BUFFER, UBO_INSTANCE_DRAW, ((GlBuffer) slice.buffer()).handle(),
                slice.offset(), slice.length());
    }

    /**
     * Pipeline reload or device teardown.
     */
    static void reset() {
        if (pixels != null) pixels.close();
        if (zero != null) zero.close();
        if (white != null) white.close();
        pixels = null;
        zero = null;
        white = null;
    }
}
