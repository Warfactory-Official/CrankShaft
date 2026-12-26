package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.BerFamily;
import dev.engine_room.flywheel.backend.engine.BerTranslucentCapture;
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.oit.OitStage;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.List;

/**
 * The Vulkan depth-bin chain: engine producers record into the current subpass of vanilla's {@code executeOit} pass
 * ({@link NativeOitReplay#executeDepthBin}) or of the same pass over engine targets ({@link DepthBinOit#run}), with
 * pipelines built for that subpass and vanilla's targets as input attachments. Vanilla composites.
 */
final class VkDepthBinOitChain extends VkOitChain {
    VkDepthBinOitChain(VkIndirectDrawManager m, OitFramebuffer framebuffer) {
        super(m, framebuffer);
    }

    void render(VkOitRenderer.ChainInputs in, boolean hasAdditive) {
        DepthBinOit.StageDraw draw = (stage, pass, inputs) -> VkNativeOitPass.within(pass, inputs,
                () -> drawStage(stage, pass, in, hasAdditive));
        NativeOitReplay nativeReplay = in.nativeReplay();
        if (nativeReplay != null) {
            nativeReplay.executeDepthBin(framebuffer, draw);
        } else {
            framebuffer.prepare(in.width(), in.height());
            DepthBinOit.run(in.encoder(), framebuffer, in.colorView(), in.depthView(), draw);
        }
    }

    private void drawStage(OitStage stage, RenderPass pass, VkOitRenderer.ChainInputs in, boolean hasAdditive) {
        OitMode mode = DepthBinOit.mode(stage);
        VkOitRenderer.OitReplay replay = in.replay();
        if (replay.chunks() != null) {
            ChunkReplayData.replay(pass, replay.chunks(), stage);
        }
        VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
        VkContext.pushLabel(cmd, "flywheel:vk/oit/" + mode.name);
        if (in.hasInstanceOit()) {
            bindInstances(cmd, in.vertexVk(), in.indexVk());
            m.drawOitProducerGeometry(cmd, mode, in.frame(), true, false);
            if (hasAdditive && mode == OitMode.EVALUATE) {
                m.drawOitProducerGeometry(cmd, mode, in.frame(), true, true);
            }
        }
        in.producers().draw(cmd, mode, null, false, VkRawOitPass.Route.FOLDED,
                writer -> VkNativeOitPass.writeInputs(writer, mode), null);
        // Emission accumulates with the evaluated layers.
        if (mode == OitMode.EVALUATE) {
            in.producers().draw(cmd, mode, null, true, VkRawOitPass.Route.FOLDED,
                    writer -> VkNativeOitPass.writeInputs(writer, mode), null);
        }
        if (replay.ber() != null && !replay.ber().isEmpty()) {
            ber(cmd, mode, in.frame(), replay.ber());
        }
        VkContext.popLabel(cmd);
        if (replay.terrain() != null) {
            replay.terrain().replayStage(pass, stage, replay.lightmapView(), replay.loSampler());
        }
    }

    private void ber(VkCommandBuffer cmd, OitMode mode, VkOitRenderer.OitFrame frame, BerTranslucentCapture ber) {
        for (BerFamily family : BerFamily.VALUES) {
            List<BerTranslucentCapture.CapturedDraw> draws = ber.draws(family);
            if (draws.isEmpty()) {
                continue;
            }
            VkGraphicsPipeline pipeline = m.programs.oit().berFoldedPipeline(family, mode);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, VkNativeOitPass.enginePipeline(pipeline));
            for (BerTranslucentCapture.CapturedDraw draw : draws) {
                bindBerDraw(cmd, frame, family, draw);
                VkNativeOitPass.writeInputs(m.writer, mode);
                m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
                StagedVertexBuffer.ExecuteInfo info = draw.info();
                VK10.vkCmdDrawIndexed(cmd, info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
            }
        }
    }
}
