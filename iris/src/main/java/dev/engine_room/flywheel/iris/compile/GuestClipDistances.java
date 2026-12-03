package dev.engine_room.flywheel.iris.compile;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;

/**
 * {@code GL_CLIP_DISTANCEi} for guest programs whose vertex stage writes {@code gl_ClipDistance}
 * ({@link GuestShaders.Stages#clipDistances}). Blaze3D does not track them: they are on only from such a program's
 * setup to the next program's setup or the end of its render pass. Render thread, OpenGL hosts.
 */
public final class GuestClipDistances {
    private static int enabled;

    private GuestClipDistances() {
    }

    public static void enable(int count) {
        for (int i = enabled; i < count; i++) GL11C.glEnable(GL30C.GL_CLIP_DISTANCE0 + i);
        for (int i = count; i < enabled; i++) GL11C.glDisable(GL30C.GL_CLIP_DISTANCE0 + i);
        enabled = count;
    }
}
