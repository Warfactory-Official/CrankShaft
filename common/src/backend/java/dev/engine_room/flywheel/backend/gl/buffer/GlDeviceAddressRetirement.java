package dev.engine_room.flywheel.backend.gl.buffer;

import dev.engine_room.flywheel.backend.gl.GlFence;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;

import java.util.ArrayDeque;

/**
 * Buffers read by device address ({@code NV_shader_buffer_load}). GL keeps a deleted buffer alive only for work that
 * bound it, so a released one is deleted once the work issued before its release has completed. Render thread.
 */
public final class GlDeviceAddressRetirement {
    private static final ArrayDeque<Retired> RETIRED = new ArrayDeque<>();
    // Minecraft buffers (Sodium's arenas) made resident here; Minecraft deletes them at close.
    private static final IntSet FOREIGN = new IntOpenHashSet();

    private GlDeviceAddressRetirement() {
    }

    /**
     * Runs {@code delete} once every command issued so far has completed.
     */
    public static void retire(Runnable delete) {
        RETIRED.addLast(new Retired(new GlFence(), delete));
    }

    /**
     * A Minecraft buffer made resident for device-address reads.
     */
    public static void foreign(int handle) {
        FOREIGN.add(handle);
    }

    /**
     * Minecraft's close of {@code handle}: whether it was made resident here, so its deletion retires.
     */
    public static boolean releaseForeign(int handle) {
        return FOREIGN.remove(handle);
    }

    /**
     * Deletes retired buffers whose readers have completed; each frame.
     */
    public static void reclaim() {
        while (!RETIRED.isEmpty() && RETIRED.peekFirst().fence().isSignaled()) {
            Retired retired = RETIRED.removeFirst();
            retired.fence().delete();
            retired.delete().run();
        }
    }

    private record Retired(GlFence fence, Runnable delete) {
    }
}
