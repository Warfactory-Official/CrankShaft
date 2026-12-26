package dev.engine_room.flywheel.impl.event;

import dev.engine_room.flywheel.api.backend.RenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

public record RenderContextImpl(LevelRenderer renderer, ClientLevel level, RenderBuffers buffers, Matrix4fc modelView,
                                Matrix4fc projection, Matrix4fc viewProjection, Camera camera,
                                float partialTick) implements RenderContext {
    public static RenderContextImpl create(LevelRenderer renderer, ClientLevel level, RenderBuffers buffers,
                                           Matrix4fc modelView, Matrix4f projection, Camera camera, float partialTick) {
        Matrix4f viewProjection = new Matrix4f(projection);
        viewProjection.mul(modelView);

        return new RenderContextImpl(renderer, level, buffers, modelView, projection, viewProjection, camera,
                partialTick);
    }

    public static RenderContextImpl captureCurrent(LevelRenderer renderer, ClientLevel level,
                                                   Matrix4fc modelViewMatrix) {
        Minecraft minecraft = Minecraft.getInstance();
        Camera camera = minecraft.gameRenderer.mainCamera();
        Matrix4f modelView = new Matrix4f(modelViewMatrix);
        // 26.2 exposes no standalone projection matrix (stored as a GpuBufferSlice); reconstruct it from the
        // camera's combined view-rotation-projection and the (rotation-only) modelView.
        Matrix4f viewProjection = camera.getViewRotationProjectionMatrix(new Matrix4f());
        // The camera writes into our destination. Reuse the three snapshot matrices for the inverse and
        // the final product, keeping the same multiplication order as create().
        Matrix4f projection = modelView.invert(new Matrix4f());
        viewProjection.mul(projection, projection);
        projection.mul(modelView, viewProjection);
        // The frame's extraction tick, not the live timer: a re-render with its own DeltaTracker extracts with that.
        LevelRenderState levelState = minecraft.gameRenderer.gameRenderState().levelRenderState;
        #if MC >= 26.3
        float partialTick = levelState.worldPartialTicks;
        #else
        float partialTick = levelState.flywheel$worldPartialTicks();
        #endif
        return new RenderContextImpl(renderer, level, minecraft.gameRenderer.renderBuffers(), modelView, projection,
                viewProjection, camera, partialTick);
    }
}
