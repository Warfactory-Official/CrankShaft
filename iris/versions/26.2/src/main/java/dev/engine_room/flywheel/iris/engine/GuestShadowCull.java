package dev.engine_room.flywheel.iris.engine;

import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.gl.buffer.GlBuffer;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferUsage;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;

/**
 * GPU replica of Iris's shadow frustum ({@link ShadowRenderer#FRUSTUM}) for the indirect guest's pass-2 cull.
 */
public final class GuestShadowCull {
    private final GlBuffer uniform = new GlBuffer(GlBufferUsage.DYNAMIC_DRAW);
    private final MemoryBlock block = MemoryBlock.calloc(ShadowFrustumBlock.SIZE, 1);

    /**
     * Binds this frame's Iris light frustum for a GPU caster cull; false when Iris culls everything. Render thread.
     */
    public boolean bindFrustum(Vec3i renderOrigin, Vec3 camera) {
        return bindFrustum(renderOrigin, camera, 0);
    }

    /**
     * Retained casters supply the distance box Iris may omit when vanilla's loaded range already bounds it.
     */
    public boolean bindFrustum(Vec3i renderOrigin, Vec3 camera, double retainedDistance) {
        if (!ShadowFrustumBlock.write(block.ptr(), renderOrigin, camera, retainedDistance)) {
            return false;
        }
        uniform.upload(block);
        GL30C.glBindBufferBase(GL31C.GL_UNIFORM_BUFFER, IndirectPrograms.SHADOW_CULL_BINDING, uniform.handle());

        return true;
    }

    public void delete() {
        uniform.delete();
        block.free();
    }
}
