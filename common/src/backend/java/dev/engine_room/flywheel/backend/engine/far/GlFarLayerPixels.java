package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;

/**
 * GL implementation of the grouping service. Render thread.
 */
public final class GlFarLayerPixels extends FarLayerPixels {
    private final AsyncGlProgram count = compute("count", COUNT);
    private final AsyncGlProgram prefix = compute("prefix", PREFIX);
    private final AsyncGlProgram scatter = compute("scatter", SCATTER);
    private final FarBuffer commands = new FarBuffer();
    private final FarBuffer mapping = new FarBuffer();
    private final FarBuffer cursors = new FarBuffer();
    private int materials;

    public GlFarLayerPixels() {
    }

    @Override
    public boolean ready() {
        return count.get() != null && prefix.get() != null && scatter.get() != null;
    }

    @Override
    public void prepare(GpuBuffer hits, int maximumHits) {
        materials = BindlessSlots.count();
        // Exact ranges of at least one slot: the prefix pass walks every command the binding holds.
        long commandBytes = Math.max(materials, 1) * (long) COMMAND_BYTES;
        long cursorBytes = Math.max(materials, 1) * (long) Integer.BYTES;
        mapping.ensure((long) maximumHits * Integer.BYTES);
        commands.ensure(commandBytes);
        cursors.ensure(cursorBytes);
        commands.clear(0);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, HIT_BINDING, ((GlBuffer) hits).handle());
        GL30C.glBindBufferRange(GL43C.GL_SHADER_STORAGE_BUFFER, 0, commands.handle(), 0, commandBytes);
        mapping.bindStorage(MAPPING_BINDING);
        GL30C.glBindBufferRange(GL43C.GL_SHADER_STORAGE_BUFFER, 2, cursors.handle(), 0, cursorBytes);
        count.get().bind();
        GL43C.glDispatchCompute((maximumHits + 255) / 256, 1, 1);
        GL43C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        prefix.get().bind();
        GL43C.glDispatchCompute(1, 1, 1);
        GL43C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        scatter.get().bind();
        GL43C.glDispatchCompute((maximumHits + 255) / 256, 1, 1);
        GL43C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT | GL43C.GL_COMMAND_BARRIER_BIT);
    }

    @Override
    public GpuBuffer commands() {
        return commands.gpuBuffer();
    }

    @Override
    public GpuBuffer mapping() {
        return mapping.gpuBuffer();
    }

    @Override
    public int materials() {
        return materials;
    }

    /**
     * Draws every prepared window from a GL host's bound program.
     */
    public void draw() {
        mapping.bindStorage(MAPPING_BINDING);
        GlStateManager._glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, commands.handle());
        GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, materials, COMMAND_BYTES);
    }

    private static AsyncGlProgram compute(String name, String kernel) {
        var source = new Compilation();
        source.version(GlslVersion.V430);
        source.appendComponent(new RawSource("far_layer_" + name, kernel));
        return AsyncGlProgram.compute("iris/far_layer_" + name, source, _ -> {
        });
    }

    @Override
    public void close() {
        count.close();
        prefix.close();
        scatter.close();
        commands.delete();
        mapping.delete();
        cursors.delete();
    }
}
