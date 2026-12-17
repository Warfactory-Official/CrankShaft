package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;

import java.util.List;

import org.joml.Matrix4f;

/**
 * GL implementation of the capture service. Render thread.
 */
final class GlFarLayerCapture extends FarLayerCapture {
    private final AsyncGlProgram program;
    private final int framebuffer = GL45C.glCreateFramebuffers();
    private final FarBuffer hits = new FarBuffer();

    GlFarLayerCapture() {
        var vertex = new Compilation();
        vertex.version(GlslVersion.V430);
        vertex.define("_FLW_FAR_NO_ROWS");
        ShaderAssembly.appendComponents(vertex,
                List.of(FlwPrograms.SOURCES.get(ResourceUtil.rl("internal/far/layer_box.vert"))));
        var fragment = new Compilation();
        fragment.version(GlslVersion.V430);
        fragment.define("_FLW_FAR_NO_ROWS");
        ShaderAssembly.appendComponents(fragment,
                List.of(FlwPrograms.SOURCES.get(ResourceUtil.rl("internal/far/layer_sample.glsl"))));
        fragment.appendComponent(new RawSource("far Iris record writer", WRITER));
        program = AsyncGlProgram.graphics("iris/far_layer_capture", vertex, fragment, _ -> {
        });
        GL45C.glNamedFramebufferDrawBuffer(framebuffer, GL11C.GL_NONE);
        GL45C.glNamedFramebufferReadBuffer(framebuffer, GL11C.GL_NONE);
    }

    @Override
    public boolean ready() {
        return program.get() != null;
    }

    @Override
    GpuBuffer capture(FarStore store, FarLayerView view, int partSlot, int x, int y, int width, int height,
                             int firstSurface, int surfaceCount, int maximumHits, int classes) {
        begin(view, x, y, width, height, maximumHits);
        var shader = program.get();
        shader.bind();
        shader.setUInt("_flw_farIrisClasses", classes);
        shader.setUInt("_flw_farIrisFirstSurface", firstSurface);
        shader.setUInt("_flw_farIrisSurfaceCount", surfaceCount);
        shader.setUInt("_flw_farIrisWidth", view.width());
        shader.setVec2("_flw_farIrisSize", view.width(), view.height());
        shader.setBool("_flw_farIrisReverseZ", view.reverseZ());
        shader.setMat4("_flw_farIrisInverseViewProjection", new Matrix4f(view.viewProjection()).invert());
        FarGlSources.drawLayeredBox(store, shader, view, partSlot);
        return finish();
    }

    void begin(FarLayerView view, int x, int y, int width, int height, int maximumHits) {
        hits.ensure(FarLayerPixels.HEADER_BYTES + (long) maximumHits * FarLayerPixels.HIT_BYTES);
        hits.writeInts(0, 0, 0, 0, 0);
        GL45C.glNamedFramebufferParameteri(framebuffer, GL43C.GL_FRAMEBUFFER_DEFAULT_WIDTH, view.width());
        GL45C.glNamedFramebufferParameteri(framebuffer, GL43C.GL_FRAMEBUFFER_DEFAULT_HEIGHT, view.height());
        GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, framebuffer);
        GlStateManager._viewport(0, 0, view.width(), view.height());
        GlStateOps._enableScissorTest();
        GlStateManager._scissorBox(x, y, width, height);
        GlStateOps._disableDepthTest();
        GlStateOps._depthMask(false);
        GlStateOps._enableCull();
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        hits.bindStorage(13);
    }

    GpuBuffer finish() {
        GL43C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        return hits.gpuBuffer();
    }

    @Override
    FarGpu.Scope scope(FarStore store) {
        return FarGlState.capture()::close;
    }

    @Override
    public void close() {
        program.close();
        GL30C.glDeleteFramebuffers(framebuffer);
        hits.delete();
    }
}
