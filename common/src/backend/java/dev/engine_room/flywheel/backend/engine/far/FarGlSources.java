package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.gl.GlBindlessTable;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;

/**
 * A GL store's published layered records and near-tier translucent meshes bound to GL producer programs: native far
 * layers and the capture services. Render thread, inside the producer's borrowed state scope.
 */
public final class FarGlSources {
    private static final int DRAW_BYTES = 48;

    private FarGlSources() {
    }

    /**
     * Binds layer_sample.glsl storage, arrays and explicit view uniforms to an already published producer.
     * No framebuffer, blend/depth state, opaque snapshot or radius policy is installed here.
     */
    public static void bindLayeredSource(FarStore store, GlProgram program, FarLayerView view) {
        var gpu = store.gpu();
        store.layers().bind();
        gpu.storage(15, store.partBuffer());
        gpu.storage(12, store.tileBuffer());
        gpu.storage(5, store.levelBuffer());
        gpu.uniform(9, store.farBuffer());
        bindLayerView(program, view);
    }

    private static void bindLayerView(GlProgram program, FarLayerView view) {
        program.bind();
        program.setMat4("_flw_farLayerViewProjection", view.viewProjection());
        GL20C.glUniform3i(program.getUniformLocation("_flw_farLayerRenderOrigin"),
                view.renderOrigin().getX(), view.renderOrigin().getY(), view.renderOrigin().getZ());
        program.setVec3("_flw_farLayerCamera", (float) (view.camera().x - view.renderOrigin().getX()),
                (float) (view.camera().y - view.renderOrigin().getY()),
                (float) (view.camera().z - view.renderOrigin().getZ()));
        program.setBool("_flw_farLayerZeroToOne", view.zeroToOne());
        boolean hardwareZeroToOne = view.hardwareZeroToOne();
        program.setVec2("_flw_farLayerDepthTransform", view.zeroToOne() == hardwareZeroToOne ? 1.0f
                        : hardwareZeroToOne ? 0.5f : 2.0f,
                view.zeroToOne() == hardwareZeroToOne ? 0.0f : hardwareZeroToOne ? 0.5f : -1.0f);
        var matrix = view.viewProjection();
        program.setFloat("_flw_farLayerPixelScale", (float) Math.sqrt(matrix.m01() * matrix.m01()
                + matrix.m11() * matrix.m11() + matrix.m21() * matrix.m21()) * view.height() * 0.5f);
    }

    /**
     * Draws one front box surface per ray; installs backface culling inside the caller's borrowed state scope.
     */
    public static void drawLayeredBoxes(FarStore store, GlProgram program, FarLayerView view) {
        bindLayeredSource(store, program, view);
        ((FarGlGpu) store.gpu()).bindEmptyVertexArray();
        GlStateOps._enableCull();
        GL11C.glFrontFace(GL11C.GL_CCW);
        store.gpu().storage(11, store.impostorBuffer());
        program.setBool("_flw_farLayerSingle", false);
        GlBufferType.DRAW_INDIRECT_BUFFER.bind(((FarBuffer) store.impostorCommandBuffer()).handle());
        GL40C.glDrawArraysIndirect(GL11C.GL_TRIANGLES, 0);
    }

    /**
     * One published brick for bounded pixel/source-window adapters; selection is still checked on the GPU.
     */
    public static void drawLayeredBox(FarStore store, GlProgram program, FarLayerView view, int partSlot) {
        bindLayeredSource(store, program, view);
        ((FarGlGpu) store.gpu()).bindEmptyVertexArray();
        GlStateOps._enableCull();
        GL11C.glFrontFace(GL11C.GL_CCW);
        program.setBool("_flw_farLayerSingle", true);
        program.setUInt("_flw_farLayerPart", partSlot);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 36);
    }

    /**
     * Binds a near-tier batch's original mesh/row/part inputs and fixed engine bindings. The published program must
     * bind _FlwRenderOrigin at UBO10, _FlwInstanceDraw at11 and _FlwEmbedDraw at12 during link setup
     * ({@link #setupTranslucentMeshProgram}). The caller owns target/OIT state and material samplers.
     */
    public static void bindTranslucentMesh(FarStore store, GlProgram program, FarStore.MeshBatch batch,
                                           FarLayerView view) {
        var gpu = (FarGlGpu) store.gpu();
        var input = gpu.rawPipeline(((FarGlGpu.GlPipeline) batch.inputPipeline()).info());
        input.vertices(gpu.vertexSlices(batch.vertexBuffer().slice()));
        input.indices(batch.indexBuffer());
        bindLayerView(program, view);
        if (batch.material().backfaceCulling()) GlStateOps._enableCull();
        else GlStateOps._disableCull();
        var frame = store.frameBlocks();
        for (int block = 0; block < frame.length; block++) bindUniform(block, frame[block]);
        bindStorage(1, batch.objectBuffer());
        bindStorage(2, batch.indexBufferTable());
        bindStorage(4, batch.drawBuffer());
        bindStorage(15, batch.partBuffer());
        gpu.storage(5, store.noLightBuffer());
        gpu.storage(6, store.noLightBuffer());
        gpu.uniform(9, store.farBuffer());
        var uniforms = store.renderPassUniforms();
        bindUniform(10, uniforms.renderOriginSlice());
        bindUniform(11, uniforms.material(MaterialEncoder.packProperties(batch.material())));
        bindUniform(12, uniforms.embedDraw((int) (batch.commandOffset() / DRAW_BYTES)));
        if (GlCompat.SUPPORTS_BINDLESS_TEXTURES) GlBindlessTable.bind();
        GlBufferType.DRAW_INDIRECT_BUFFER.bind(((GlBuffer) batch.commandBuffer()).handle());
    }

    /**
     * Link setup of the near-tier source blocks {@link #bindTranslucentMesh} binds.
     */
    public static void setupTranslucentMeshProgram(GlProgram program) {
        program.setUniformBlockBinding("Projection", 0);
        program.setUniformBlockBinding("DynamicTransforms", 1);
        program.setUniformBlockBinding("Fog", 2);
        program.setUniformBlockBinding("Lighting", 3);
        program.setUniformBlockBinding("_FlwRenderOrigin", 10);
        program.setUniformBlockBinding("_FlwInstanceDraw", 11);
        program.setUniformBlockBinding("_FlwEmbedDraw", 12);
    }

    private static void bindStorage(int binding, GpuBuffer buffer) {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, binding, ((GlBuffer) buffer).handle());
    }

    private static void bindUniform(int binding, GpuBufferSlice slice) {
        GL30C.glBindBufferRange(GL31C.GL_UNIFORM_BUFFER, binding, ((GlBuffer) slice.buffer()).handle(),
                slice.offset(), slice.length());
    }
}
