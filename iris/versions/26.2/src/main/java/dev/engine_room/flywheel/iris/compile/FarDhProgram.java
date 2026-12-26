package dev.engine_room.flywheel.iris.compile;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.seibel.distanthorizons.api.DhApi;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.engine.far.FarSurfacePixels;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.impl.far.FarSurface;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisLodRenderProgram;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.program.ProgramUniforms;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;

/**
 * The opaque pack DH program used to shade retained surface pixels, one quad per compacted pixel.
 */
public final class FarDhProgram {
    public static final String SUFFIX = "/flywheel_far";
    private static final int[] UNITS = {10, 11, 12, 13, 14, 15};
    private static final String[] UNIFORMS = {"_flw_farColor", "_flw_farNormal", "_flw_farLight", "_flw_farDepth",
            "_flw_farPixels", "_flw_farMaterial"};
    private static final int[] QUAD_INDICES = {0, 1, 2, 0, 2, 3};
    private static final int[] SAVED_UNITS = {0, 10, 11, 12, 13, 14, 15};
    private static final int[] SAVED_BUFFER_UNITS = {14};
    private static final int[] SAVED_STORAGE = {0, 1};

    private final IrisLodRenderProgram shader;
    private final IrisRenderingPipeline pipeline;
    private final int id;
    private final int targets;
    private final FarIrisState savedState;
    private final FarSurfacePixels pixels = new FarSurfacePixels();
    private final int pixelTexture;
    private int pixelBuffer;
    private final int vao;
    private final int indexBuffer;
    private final int sampler;
    private final int inverseProjection;
    private final int viewToWorld;
    private final int mainRadius;
    private final int dhProjection;
    private final int dhProjectionInverse;
    /**
     * Owned and destroyed by the pipeline's render targets.
     */
    private final GlFramebuffer mainFramebuffer;
    private FarSurface prepared;
    private final Matrix4f lodProjection = new Matrix4f();
    private final Matrix4f lodModelView = new Matrix4f();
    private int lodWorldYOffset;
    private float lodPartialTick;

    public FarDhProgram(IrisLodRenderProgram shader, int id, int[] drawBuffers, IrisRenderingPipeline pipeline) {
        this.shader = shader;
        this.pipeline = pipeline;
        this.id = id;
        targets = drawBuffers.length;
        savedState = new FarIrisState(SAVED_UNITS, SAVED_BUFFER_UNITS, targets, SAVED_STORAGE);
        mainFramebuffer = ((IrisRenderingPipelineAccessor) pipeline).flywheel$renderTargets()
                                                                    .createGbufferFramebuffer(
                                                                            pipeline.getFlippedAfterPrepare(),
                                                                            drawBuffers);
        pixelTexture = GL45C.glCreateTextures(GL31C.GL_TEXTURE_BUFFER);
        vao = GL45C.glCreateVertexArrays();
        indexBuffer = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(indexBuffer, QUAD_INDICES, GL15C.GL_STATIC_DRAW);
        GL45C.glVertexArrayElementBuffer(vao, indexBuffer);
        sampler = GL45C.glCreateSamplers();
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        for (int i = 0; i < UNIFORMS.length; i++) {
            GL41C.glProgramUniform1i(id, GL20C.glGetUniformLocation(id, UNIFORMS[i]), UNITS[i]);
        }
        inverseProjection = GL20C.glGetUniformLocation(id, "_flw_farInverseProjection");
        viewToWorld = GL20C.glGetUniformLocation(id, "_flw_farViewToWorld");
        mainRadius = GL20C.glGetUniformLocation(id, "_flw_farMainRadius");
        dhProjection = GL20C.glGetUniformLocation(id, "dhProjection");
        dhProjectionInverse = GL20C.glGetUniformLocation(id, "dhProjectionInverse");
    }

    /**
     * Native DH uniform setup precedes terrain; retain its view until the opaque-depth cull completes.
     */
    public void prepareLod(Matrix4fc projection, Matrix4fc modelView, int worldYOffset, float partialTicks) {
        lodProjection.set(projection);
        lodModelView.set(modelView);
        lodWorldYOffset = worldYOffset;
        lodPartialTick = partialTicks;
    }

    /**
     * Called after common culling has rendered this frame's retained surfaces against opaque terrain.
     */
    public static void afterOpaque() {
        if (Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline
                && pipeline.getDHCompat().getInstance() instanceof DHCompatInternal dh && dh.shouldOverride) {
            var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
            var far = manager == null ? null : manager.farVisuals();
            var surface = far == null ? null : far.surface();
            if (surface != null) {
                FarDhOwner owner = dh.getSolidShader();
                var program = owner.flywheel$far();
                program.draw(surface, program.lodProjection, program.lodModelView, program.lodWorldYOffset,
                        program.lodPartialTick, false);
            }
        }
    }

    /**
     * After opaque visualization: retained geometry within vanilla's radius also writes main scene depth.
     */
    public void drawMain(FarSurface surface, RenderContext context) {
        draw(surface, NativeDepth.active() ? context.projection()
                        : MatrixUtils.undoRevZ(new Matrix4f(context.projection())), context.modelView(), 0,
                context.partialTick(), true);
    }

    private void prepare(FarSurface surface) {
        if (prepared != surface) {
            pixels.prepare(surface.depth(), surface.width(), surface.height());
            int buffer = ((GlBuffer) pixels.pixels()).handle();
            if (pixelBuffer != buffer) {
                GL45C.glTextureBuffer(pixelTexture, GL30C.GL_R32UI, buffer);
                pixelBuffer = buffer;
            }
            prepared = surface;
        }
    }

    private void draw(FarSurface surface, Matrix4fc projection, Matrix4fc modelView, int worldYOffset,
                      float partialTicks, boolean main) {
        if (!pixels.ready()) return;
        GlCompat.pushDebugGroup(main ? "far/dh/main" : "far/dh/lod");
        try (var saved = savedState.capture();
             var stack = MemoryStack.stackPush()) {
            prepare(surface);
            GuestSsbos.restore(pipeline);
            if (main) {
                mainFramebuffer.bindAsDrawBuffer();
            } else {
                ((DHCompatInternal) pipeline.getDHCompat().getInstance()).getSolidFB().bindAsDrawBuffer();
            }
            GL11C.glViewport(0, 0, surface.width(), surface.height());
            GlStateManager._glUseProgram(id);
            shader.bind();
            shader.fillUniformData(projection, modelView, worldYOffset, partialTicks);
            if (main) {
                GL20C.glUniformMatrix4fv(dhProjection, false, projection.get(stack.mallocFloat(16)));
                GL20C.glUniformMatrix4fv(dhProjectionInverse, false,
                        new Matrix4f(projection).invert().get(stack.mallocFloat(16)));
            }
            GL20C.glUniform3f(shader.modelOffsetUniform, 0, 0, 0);
            GL20C.glUniform1f(shader.clipDistanceUniform, 0);
            GL20C.glUniform1f(mainRadius, main ? LodCompat.vanillaRadius() : 0);
            bindTexture(UNITS[0], glId(surface.color()), sampler);
            bindTexture(UNITS[1], glId(surface.normal()), sampler);
            bindTexture(UNITS[2], glId(surface.light()), sampler);
            bindTexture(UNITS[3], glId(surface.depth()), sampler);
            bindTexture(UNITS[4], pixelTexture, 0);
            bindTexture(UNITS[5], glId(surface.material()), sampler);
            GL20C.glUniformMatrix4fv(inverseProjection, false, surface.inverseProjection().get(stack.mallocFloat(16)));
            GL20C.glUniformMatrix4fv(viewToWorld, false, surface.viewToWorld().get(stack.mallocFloat(16)));
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._enableDepthTest();
            GlStateManager._depthFunc(main || DhApi.Delayed.renderProxy.getDepthDirection().farDepth < 0.5f
                    ? GL11C.GL_GEQUAL : GL11C.GL_LEQUAL);
            GlStateManager._depthMask(true);
            for (int target = 0; target < targets; target++) GlStateManager._colorMask(target, 15);
            GlStateManager._disableCull();
            GlStateManager._disableScissorTest();
            GlStateManager._glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, ((GlBuffer) pixels.command()).handle());
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, 0L);
            ProgramUniforms.clearActiveUniforms();
            ProgramSamplers.clearActiveSamplers();
        } finally {
            GlCompat.popDebugGroup();
        }
    }

    private static void bindTexture(int unit, int texture, int sampler) {
        if (unit < 12) {
            GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + unit);
            GlStateManager._bindTexture(texture);
        } else {
            GL45C.glBindTextureUnit(unit, texture);
        }
        GL33C.glBindSampler(unit, sampler);
    }

    private static int glId(GpuTextureView view) {
        return ((GlTexture) view.texture()).glId();
    }

    public void delete() {
        shader.free();
        pixels.close();
        GL15C.glDeleteBuffers(indexBuffer);
        GL11C.glDeleteTextures(pixelTexture);
        GL30C.glDeleteVertexArrays(vao);
        GL33C.glDeleteSamplers(sampler);
    }
}
