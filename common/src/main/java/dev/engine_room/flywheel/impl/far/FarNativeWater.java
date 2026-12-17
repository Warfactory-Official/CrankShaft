package dev.engine_room.flywheel.impl.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders.Output;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramVersions;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.engine.far.FarGlState;
import dev.engine_room.flywheel.backend.engine.far.NativeWaterLayer;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitShaders;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitTarget;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.impl.compat.NativeLodWater;
import dev.engine_room.flywheel.impl.compat.NativeWaterReplay;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL45C;

import java.util.HashMap;
import java.util.Map;

/**
 * A LoD host's water on GL: its translucent draw into the {@link NativeWaterLayer} once per frame with its own
 * program and state, then the layer into each occluding transparency window as one producer. Render thread.
 */
final class FarNativeWater implements AutoCloseable {
    // VkShaderTransform's far sampler units of the layer.
    private static final int COLOR_UNIT = 30;
    private static final int DEPTH_UNIT = 31;
    private final Map<Output, AsyncGlProgram[]> producers = new HashMap<>();
    private @Nullable ShaderSources sources;
    private int framebuffer;
    private int vertexArray;

    boolean ready(@Nullable OitInsertMode mode) {
        if (sources != FlwPrograms.SOURCES) {
            closePrograms();
            sources = FlwPrograms.SOURCES;
        }
        var programs = producers.computeIfAbsent(new Output(mode, false), FarNativeWater::programs);
        return AsyncGlProgram.GROUP.state(programs) == ProgramVersions.State.PUBLISHED;
    }

    /**
     * Starts {@code layer} over {@code target} and draws {@code water}, the host's translucent draw, into it.
     */
    void drawLayer(NativeWaterLayer layer, RawOitTarget target, NativeWaterReplay.Layer water) {
        if (framebuffer == 0) {
            framebuffer = GL45C.glCreateFramebuffers();
            vertexArray = GL45C.glCreateVertexArrays();
        }
        // The capture adopts the host's raw bindings into the caches the layer's own commands use.
        try (var _ = FarGlState.capture()) {
            layer.begin(target);
            var depth = layer.depth();
            GL45C.glNamedFramebufferTexture(framebuffer, GL30C.GL_COLOR_ATTACHMENT0, id(layer.color()), 0);
            GL45C.glNamedFramebufferTexture(framebuffer, depth.texture().getFormat().hasStencilAspect()
                    ? GL30C.GL_DEPTH_STENCIL_ATTACHMENT : GL30C.GL_DEPTH_ATTACHMENT, id(depth), 0);
            NativeLodWater.drawLayer(() -> {
                GlStateOps.writeFbo(-1);
                GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, framebuffer);
            }, water::draw);
        }
    }

    /**
     * Draws {@code layer} into {@code pass}, an occluding window.
     */
    void draw(NativeWaterLayer layer, RawOitPass pass) {
        var output = new Output(pass.insert(), false);
        GlProgram program = producers.get(output)[output.stage(pass.wavelet())].get();
        pass.bind();
        // The layer lies over the host's opaque depth.
        GlStateOps._disableDepthTest();
        program.bind();
        RawOitShaders.bind(program, pass.target());
        program.setSamplerBinding("_flw_farWaterColor", COLOR_UNIT);
        program.setSamplerBinding("_flw_farWaterDepth", DEPTH_UNIT);
        texture(COLOR_UNIT, layer.color());
        texture(DEPTH_UNIT, layer.depth());
        GlStateManager._glBindVertexArray(vertexArray);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
    }

    private static AsyncGlProgram[] programs(Output output) {
        var programs = new AsyncGlProgram[output.stages()];
        for (int i = 0; i < programs.length; i++) {
            programs[i] = AsyncGlProgram.graphics("far/native_water/" + output + "/" + i,
                    FarLayerProducerShaders.waterVertex(ShaderAssembly.NO_EXTRA),
                    FarLayerProducerShaders.waterFragment(output, i, ShaderAssembly.NO_EXTRA), _ -> {
                    });
        }
        return programs;
    }

    private static void texture(int unit, GpuTextureView view) {
        GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id(view));
        GL33C.glBindSampler(unit, ((GlSampler) RenderSystem.getSamplerCache()
                                                           .getClampToEdge(FilterMode.NEAREST)).getId());
    }

    private static int id(GpuTextureView view) {
        return ((GlTextureView) view).glId();
    }

    private void closePrograms() {
        producers.values().forEach(AsyncGlProgram.GROUP::release);
        producers.clear();
        sources = null;
    }

    @Override
    public void close() {
        closePrograms();
        if (framebuffer != 0) {
            GL30C.glDeleteFramebuffers(framebuffer);
            GL30C.glDeleteVertexArrays(vertexArray);
            framebuffer = vertexArray = 0;
        }
    }
}
