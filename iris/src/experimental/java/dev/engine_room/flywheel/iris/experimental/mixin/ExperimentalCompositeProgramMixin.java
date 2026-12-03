package dev.engine_room.flywheel.iris.experimental.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.iris.compile.ForwardOit;
import dev.engine_room.flywheel.iris.experimental.CompositeIndirectDraw;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.gl.framebuffer.ViewportData;
import net.irisshaders.iris.pipeline.programs.CompositeProgram;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector2i;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

@Mixin(CompositeProgram.class)
abstract class ExperimentalCompositeProgramMixin implements CompositeIndirectDraw {
    @Unique
    private final Vector2i flywheel$viewport = new Vector2i();
    @Shadow
    private String name;
    @Shadow
    private GraphicsPipeline pipeline;
    @Shadow
    private GpuBuffer vertices;
    @Shadow
    private GpuBuffer quadIndices;

    @Shadow
    public abstract void prepare(List<GpuTextureView> targets);

    @Shadow
    public abstract DrawUniforms getUniforms();

    @Override
    public void flywheel$drawIndirect(List<GpuTextureView> targets, ViewportData viewport, GpuBufferSlice command,
                                      ForwardOit.@Nullable SnapshotRect scissor, long tick, long frame) {
        prepare(targets);
        getUniforms().evaluateLocalValues(tick, frame);
        var backend = Iris.getRenderBackend();
        int width = targets.getFirst().getWidth(0), height = targets.getFirst().getHeight(0);
        try (var pass = backend.createRenderPass(name, pipeline.framebuffer(), targets, null,
                flywheel$viewport.set(width, height))) {
            pass.setViewport((int) (viewport.viewportX() * width), (int) (viewport.viewportY() * height),
                    (int) (width * viewport.scale()), (int) (height * viewport.scale()));
            if (scissor != null) pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
            pass.setVertexBuffer(0, vertices.slice());
            pass.setIndexBuffer(quadIndices, IndexType.SHORT);
            pass.bindPipeline(pipeline);
            pass.drawIndexedIndirect(command, 1);
        }
    }
}
