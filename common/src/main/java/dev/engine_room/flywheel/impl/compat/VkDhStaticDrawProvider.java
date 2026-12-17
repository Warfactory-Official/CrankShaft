package dev.engine_room.flywheel.impl.compat;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.far.FarStaticMeshes;
import dev.engine_room.flywheel.backend.engine.far.VkFarStaticDraw;
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.CardinalLighting;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * {@link DhStaticDrawProvider} on Vulkan: native shading of captured static meshes in DH's selected sections.
 */
public final class VkDhStaticDrawProvider implements DhStaticVisuals.DrawProvider {
    private @Nullable VkFarStaticDraw draw;
    private VkFarStaticDraw.@Nullable TerrainDepth mainDepth;
    private @Nullable GpuTexture opaqueDepth;
    private @Nullable GpuTextureView opaqueDepthView;

    @Override
    public boolean available() {
        return VkPrograms.get() != null;
    }

    @Override
    public void prepareMain(FarHost host, RenderContext context) {
        var source = host.depth().texture();
        if (opaqueDepth == null || opaqueDepth.getWidth(0) != host.width() || opaqueDepth.getHeight(0) != host.height()
                || opaqueDepth.getFormat() != source.getFormat()) {
            closeDepth();
            var device = RenderSystem.getDevice();
            opaqueDepth = device.createTexture("flywheel:far_static_opaque_depth",
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, source.getFormat(), host.width(),
                    host.height(), 1, 1);
            opaqueDepthView = device.createTextureView(opaqueDepth);
        }
        RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(source, opaqueDepth, 0, 0, 0, 0, 0,
                host.width(), host.height());
        mainDepth = new VkFarStaticDraw.TerrainDepth(opaqueDepthView,
                new Matrix4f(host.viewToHostClip()).mul(context.modelView()), host.zeroToOne(), host.reverseZ());
    }

    @Override
    public void draw(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches, DhApiRenderParam params) {
        if (draw == null) draw = new VkFarStaticDraw();
        var mc = Minecraft.getInstance();
        var context = VisualizationManagerImpl.getOrThrow(mc.level).currentFrameContext();
        var host = DistantHorizonsCompat.farHost(params);
        if (!draw.begin(host.color(), host.depth(), new Matrix4f(host.viewToHostClip()).mul(context.modelView()),
                context.camera().position(), host.zeroToOne(), host.reverseZ(), nether(), 0, null)) return;
        batches(meshes, batches);
    }

    @Override
    public void drawMain(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches, RenderContext context) {
        if (draw == null) draw = new VkFarStaticDraw();
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        if (!draw.begin(target.getColorTextureView(), target.getDepthTextureView(),
                new Matrix4f(context.projection()).mul(context.modelView()), context.camera().position(), true, true,
                nether(), LodCompat.vanillaRadius(), mainDepth)) return;
        batches(meshes, batches);
    }

    private void batches(FarStaticMeshes meshes, List<DhStaticVisuals.Batch> batches) {
        for (var batch : batches) draw.batch(meshes, batch.mappingBuffer(), batch.clipBuffer(), batch.commands());
        draw.end();
    }

    private static boolean nether() {
        return Minecraft.getInstance().level.dimensionType().cardinalLightType() == CardinalLighting.Type.NETHER;
    }

    @Override
    public void close() {
        if (draw != null) draw.close();
        draw = null;
        closeDepth();
        mainDepth = null;
    }

    private void closeDepth() {
        if (opaqueDepth != null) {
            opaqueDepthView.close();
            opaqueDepth.close();
            opaqueDepthView = null;
            opaqueDepth = null;
        }
    }
}
