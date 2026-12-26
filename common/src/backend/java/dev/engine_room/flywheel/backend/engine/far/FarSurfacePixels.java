package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;

/**
 * Compacts the covered pixels of a retained surface (depth not 0) into a pixel list and one indexed indirect draw
 * of a quad instance per pixel, which pack hosts shade one pixel quad at a time. GL implementation of the
 * compaction service; render thread.
 */
public final class FarSurfacePixels implements AutoCloseable {
    /**
     * The draw: {@code count, instanceCount, firstIndex, baseVertex, baseInstance} for six indices per pixel.
     */
    public static final int COMMAND_BYTES = 20;
    private static final int[] EMPTY_COMMAND = {6, 0, 0, 0, 0};
    private static final int DEPTH_UNIT = 13;
    private static final String COMPACT = """
            layout(local_size_x = 256) in;
            layout(binding = 13) uniform sampler2D _flw_farDepth;
            layout(std430, binding = 0) buffer FarCommand {
                uint count; uint instanceCount; uint firstIndex; int baseVertex; uint baseInstance;
            };
            layout(std430, binding = 1) writeonly buffer FarPixels { uint pixels[]; };
            shared uint groupCount;
            shared uint groupBase;
            void main() {
                if (gl_LocalInvocationID.x == 0u) groupCount = 0u;
                barrier();
                ivec2 size = textureSize(_flw_farDepth, 0);
                uint pixel = gl_GlobalInvocationID.x;
                bool kept = false;
                if (pixel < uint(size.x * size.y)) {
                    ivec2 at = ivec2(int(pixel) % size.x, int(pixel) / size.x);
                    kept = texelFetch(_flw_farDepth, at, 0).r != 0.0;
                }
                uint localIndex = 0u;
                if (kept) localIndex = atomicAdd(groupCount, 1u);
                barrier();
                if (gl_LocalInvocationID.x == 0u && groupCount != 0u) {
                    groupBase = atomicAdd(instanceCount, groupCount);
                }
                barrier();
                if (kept) pixels[groupBase + localIndex] = pixel;
            }
            """;

    private final AsyncGlProgram compact;
    private final FarBuffer pixels = new FarBuffer();
    private final FarBuffer command = new FarBuffer();
    private final int sampler;

    public FarSurfacePixels() {
        Compilation source = new Compilation();
        source.version(GlslVersion.V430);
        source.appendComponent(new RawSource("far_dh_compact", COMPACT));
        compact = AsyncGlProgram.compute("iris/far_dh_compact", source, _ -> {
        });
        command.ensure(COMMAND_BYTES);
        sampler = GL45C.glCreateSamplers();
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
    }

    public boolean ready() {
        return compact.get() != null;
    }

    /**
     * After readiness, lists the covered pixels of {@code depth}, {@code width} by {@code height} texels.
     */
    public void prepare(GpuTextureView depth, int width, int height) {
        pixels.ensure((long) width * height * Integer.BYTES);
        command.writeInts(0, EMPTY_COMMAND);
        command.bindStorage(0);
        pixels.bindStorage(1);
        GL45C.glBindTextureUnit(DEPTH_UNIT, ((GlTextureView) depth).glId());
        GL33C.glBindSampler(DEPTH_UNIT, sampler);
        compact.get().bind();
        GL43C.glDispatchCompute((width * height + 255) / 256, 1, 1);
        GL43C.glMemoryBarrier(GL43C.GL_COMMAND_BARRIER_BIT | GL43C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    /**
     * Pixel indices {@code x + y * width} of the prepared surface, one uint each.
     */
    public GpuBuffer pixels() {
        return pixels.gpuBuffer();
    }

    public GpuBuffer command() {
        return command.gpuBuffer();
    }

    @Override
    public void close() {
        compact.close();
        pixels.delete();
        command.delete();
        GL33C.glDeleteSamplers(sampler);
    }
}
