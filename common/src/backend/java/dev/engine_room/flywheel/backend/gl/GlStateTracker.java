package dev.engine_room.flywheel.backend.gl;

import com.mojang.renderpearl.backend.opengl.GlCommandEncoder;
import com.mojang.renderpearl.backend.opengl.GlDevice;
#if MC < 26.4
import com.mojang.renderpearl.backend.opengl.GlStateManager;
#endif
import com.mojang.blaze3d.systems.RenderSystem;

import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import org.lwjgl.opengl.*;
#if MC >= 26.3
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
#endif

public class GlStateTracker {
    /**
     * {@code GlBufferType.values()} clones on every call; cache once and reuse. Never mutate.
     */
    private static final GlBufferType[] BUFFER_TYPES = GlBufferType.values();
    // 26.4: Minecraft binds programs, vertex arrays and buffers untracked, so a tracked binding may be stale.
    private static final boolean TRACKED = #if MC >= 26.4 false #else true #endif;
    private static final int[] BUFFERS = new int[BUFFER_TYPES.length];
    private static int vao;
    private static int program;

    public static int getBuffer(GlBufferType type) {
        return BUFFERS[type.ordinal()];
    }

    public static int getVertexArray() {
        return vao;
    }

    public static int getProgram() {
        return program;
    }

    public static void _setBuffer(int target, int id) {
        int slot = GlBufferType.trackedIdFromTarget(target);
        if (slot >= 0) {
            BUFFERS[slot] = id;
        }
    }

    public static void _setBuffer(GlBufferType type, int id) {
        BUFFERS[type.ordinal()] = id;
    }

    public static void _setVertexArray(int id) {
        vao = id;
    }

    public static void _setProgram(int id) {
        program = id;
    }

    public static void _onBufferDeleted(int buffer) {
        if (buffer == 0) {
            return;
        }
        for (int i = 0; i < BUFFERS.length; i++) {
            if (BUFFERS[i] == buffer) {
                BUFFERS[i] = 0;
            }
        }
    }

    public static State getRestoreState() {
        return new State(BUFFERS.clone(), vao, program, GL13.glGetInteger(GL13.GL_ACTIVE_TEXTURE));
    }

    public static void useProgram(int handle) {
        #if MC >= 26.4
        GL20.glUseProgram(handle);
        program = handle;
        invalidateEncoderProgramCache();
        #else
        // Vanilla's own entry point, so the GlStateManagerMixin hook reconciles the tracked program.
        if (handle != program) {
            GlStateManager._glUseProgram(handle);
        }
        #endif
    }

    /**
     * Drop vanilla's cross-pass program cache: {@link GlCommandEncoder} skips glUseProgram when it
     * believes the program unchanged, so a bind made outside its trySetup would leave stale uniforms.
     */
    public static void invalidateEncoderProgramCache() {
        #if MC >= 26.3
        if (((FrontendGpuDevice) RenderSystem.getDevice()).backend instanceof GlDevice glDevice
                && glDevice.createCommandEncoder() instanceof GlCommandEncoder encoder) {
            encoder.lastPipeline = null;
        }
        #else
        if (RenderSystem.getDevice().backend instanceof GlDevice glDevice
                && glDevice.createCommandEncoder() instanceof GlCommandEncoder encoder) {
            encoder.lastProgram = null;
        }
        #endif
    }

    public static void bindVao(int vao) {
        if (!TRACKED || vao != GlStateTracker.vao) {
            GL30.glBindVertexArray(vao);
            GlStateTracker.vao = vao;
        }
    }

    public static void bindBuffer(GlBufferType type, int buffer) {
        // ELEMENT_ARRAY_BUFFER is VAO state; the mesh tier binds DRAW_INDIRECT_BUFFER raw, other mods and the far
        // engine DISPATCH_INDIRECT_BUFFER: all change behind the cache.
        if (!TRACKED || BUFFERS[type.ordinal()] != buffer
                || type == GlBufferType.ELEMENT_ARRAY_BUFFER
                || type == GlBufferType.DRAW_INDIRECT_BUFFER
                || type == GlBufferType.DISPATCH_INDIRECT_BUFFER) {
            GL15.glBindBuffer(type.glEnum, buffer);
            BUFFERS[type.ordinal()] = buffer;
        }
    }

    // ArbCallSiteTransformer redirects ARB GL calls through here so the tracker stays in sync.
    @SuppressWarnings("unused")
    public static void arbUseProgram(int program) {
        ARBShaderObjects.glUseProgramObjectARB(program);
        GlStateTracker.program = program;
        invalidateEncoderProgramCache();
    }

    @SuppressWarnings("unused")
    public static void arbBindBuffer(int target, int buffer) {
        ARBVertexBufferObject.glBindBufferARB(target, buffer);
        BUFFERS[GlBufferType.idFromTarget(target)] = buffer;
    }

    public record State(int[] buffers, int vao, int program, int activeTexture) implements AutoCloseable {
        public void restore() {
            if (!TRACKED || vao != GlStateTracker.vao) {
                GL30.glBindVertexArray(vao);
                GlStateTracker.vao = vao;
            }

            for (int i = 0; i < BUFFER_TYPES.length; i++) {
                if ((!TRACKED || buffers[i] != BUFFERS[i]) && BUFFER_TYPES[i] != GlBufferType.ELEMENT_ARRAY_BUFFER) {
                    GL15.glBindBuffer(BUFFER_TYPES[i].glEnum, buffers[i]);
                    BUFFERS[i] = buffers[i];
                }
            }

            useProgram(program);

            GL13.glActiveTexture(activeTexture);
        }

        @Override
        public void close() {
            restore();
        }
    }
}
