package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.engine.far.FarLayerCapture;
import dev.engine_room.flywheel.backend.engine.far.FarLayerMeshCapture;
import dev.engine_room.flywheel.backend.engine.far.FarLayerView;
import dev.engine_room.flywheel.backend.engine.far.FarStore;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * The far store's layered records and DH's transparent pass under an Iris 1.12 pack: the producers registered for
 * {@link GuestOit.Slot#DH} draw them into that wavelet, which resolves into DH's translucent targets; a deferred
 * profile's {@link FarHostOit} captures them into its pool.
 */
public final class FarLayerIrisBridge implements FarVisuals.TranslucentBridge {
    public static final FarLayerIrisBridge INSTANCE = new FarLayerIrisBridge();
    private @Nullable IrisRenderingPipeline pipeline;
    private @Nullable ShaderSources sources;
    private @Nullable FarLayerCapture capture;
    private @Nullable FarLayerMeshCapture meshes;
    private @Nullable FarStore store;
    private @Nullable RenderContext frame;
    private @Nullable FarHost host;
    private boolean absent;

    private FarLayerIrisBridge() {
    }

    @Override
    public boolean ready(FarStore store) {
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline current)) return false;
        if (pipeline != current || sources != FlwPrograms.SOURCES) {
            release();
            pipeline = current;
            sources = FlwPrograms.SOURCES;
            absent = hostless(current);
            if (!absent) {
                capture = FarLayerCapture.create();
                meshes = FarLayerMeshCapture.create();
            }
        }
        if (absent) return true;
        boolean ready = capture.ready();
        ready &= meshes.ready(store);
        var graph = FarHostOit.current();
        var layers = FarLayerDhProgram.current();
        ready &= graph != null ? graph.ready() : layers != null && layers.ready();
        var compat = current.getDHCompat().getInstance();
        if (compat != null && compat.hasShadowShader()) {
            var shadow = FarLayerDhProgram.currentShadow();
            ready &= shadow != null && shadow.ready();
        }
        if (store.hasEmissiveLayers()) ready &= FarLayerMainGuest.ready();
        return ready && (graph != null || GuestOit.get(current, GuestOit.Slot.DH) != null);
    }

    /**
     * Whether {@code pipeline}'s DH programs belong to a deferred profile without a {@link FarHostOit}: its translucents
     * resolve from a capture pool no layered producer feeds, so the layered records are not drawn and bakes proceed.
     */
    public static boolean hostless(IrisRenderingPipeline pipeline) {
        var source = pipeline.getDHWaterShader().or(pipeline::getDHTerrainShader).orElse(null);
        var profile = source == null ? null : source.getParent().flywheel$deferredOit();
        return profile != null && !FarHostOit.hosts(profile);
    }

    @Override
    public void beginFrame(FarStore store, RenderContext frame, Vec3i origin) {
        this.store = store;
        this.frame = frame;
    }

    /**
     * DH's transparent pass under the pack, which {@code nativeWater} draws for {@code params}: the water producers
     * record its batch, and the DH slot's window draws every active producer, or a deferred profile's host its passes;
     * {@code false} leaves the pass to DH: in the shadow pass, without layered records to blend with, or for a pipeline
     * without producers. Render thread, in place of that pass.
     */
    public boolean replayWater(DhApiRenderParam params, Runnable nativeWater) {
        var far = currentFar();
        if (absent || GuestTerrainGate.renderingShadow() || far == null || store == null
                || far.layeredStore() != store
                || !(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline current))
            return false;
        var graph = FarHostOit.current();
        if (graph != null) {
            if (!capture.ready() || !graph.ready()) return false;
            host = DistantHorizonsCompat.farHost(params);
            graph.render(host, frame, nativeWater);
            return true;
        }
        var water = FarDhOit.current();
        var layers = FarLayerDhProgram.current();
        var oit = GuestOit.get(current, GuestOit.Slot.DH);
        if (water == null || layers == null || oit == null || !capture.ready() || !layers.ready()) return false;
        host = DistantHorizonsCompat.farHost(params);
        water.record(nativeWater);
        if (GuestOit.producersActive(GuestOit.Slot.DH)) oit.drawProducerWindow();
        return true;
    }

    /**
     * The casting records into DH's shadow pass, at Iris's shadow callbacks after its opaque DH and terrain shadows
     * ({@code modelView}, {@code projection}: the light view). Render thread.
     */
    public void drawShadow(Matrix4fc modelView, Matrix4fc projection) {
        var far = currentFar();
        var shadow = FarLayerDhProgram.currentShadow();
        if (far == null || store == null || far.layeredStore() != store || shadow == null || !shadow.ready()
                || capture == null || !capture.ready()) return;
        shadow.drawShadow(modelView, projection);
    }

    /**
     * Whether this frame has emissive records for {@link #drawEmissive}. Render thread.
     */
    boolean emissive() {
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        var far = manager == null ? null : manager.farVisuals();
        return far != null && store != null && far.layeredStore() == store && store.hasEmissiveLayers()
                && frame != null && frame == manager.currentFrameContext() && capture != null && capture.ready();
    }

    /**
     * This frame's main view, inside {@link #replayWater} or {@link #drawEmissive}.
     */
    RenderContext frame() {
        return frame;
    }

    /**
     * DH's view, inside {@link #replayWater}.
     */
    FarHost host() {
        return host;
    }

    /**
     * The layered records through {@code projection} and {@code modelView} into a {@code width} by {@code height}
     * target, inside {@link #replayWater}.
     */
    FarLayerView view(Matrix4fc projection, Matrix4fc modelView, int width, int height, boolean zeroToOne,
                      boolean reverseZ) {
        return currentFar().layeredView(projection, modelView, width, height, zeroToOne, reverseZ,
                RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());
    }

    /**
     * Captures every source-over record in {@code view}, one window at a time, for {@code shade}. Inside
     * {@link #replayWater}.
     */
    void draw(FarLayerView view, Consumer<FarLayerCapture.Window> shade) {
        draw(view, FarStore.LayerClass.SOURCE_OVER.bit(), shade);
    }

    /**
     * {@link #draw} for the emissive records, after {@link #emissive}.
     */
    void drawEmissive(FarLayerView view, Consumer<FarLayerCapture.Window> shade) {
        draw(view, FarStore.LayerClass.EMISSIVE.bit(), shade);
    }

    private void draw(FarLayerView view, int classes, Consumer<FarLayerCapture.Window> shade) {
        meshes.draw(store, view, capture, classes, shade);
        capture.draw(store, view, classes, shade);
    }

    private static @Nullable FarVisuals currentFar() {
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        return manager == null ? null : manager.farVisuals();
    }

    /**
     * Drops the capture services built for {@code destroyed}, at its destroy on the render thread.
     */
    public static void release(IrisRenderingPipeline destroyed) {
        if (INSTANCE.pipeline == destroyed) INSTANCE.release();
    }

    private void release() {
        if (capture != null) capture.close();
        if (meshes != null) meshes.close();
        capture = null;
        meshes = null;
        sources = null;
        pipeline = null;
        store = null;
        frame = null;
        host = null;
        absent = false;
        FarLayerMainGuest.reset();
    }
}
