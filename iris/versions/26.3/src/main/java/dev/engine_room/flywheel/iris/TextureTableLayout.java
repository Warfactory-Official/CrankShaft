package dev.engine_room.flywheel.iris;

import dev.engine_room.flywheel.iris.compile.GuestBindless;
import net.irisshaders.iris.vulkan.VulkanShaderBindings;

import java.util.List;

/**
 * Immutable sampler-heap decision shared by guest shader selection and pipeline-layout creation, and the guest sets
 * that pipeline-layout creation appends after Iris's.
 */
public interface TextureTableLayout {
    boolean flywheel$supportsTextureTable();

    GuestBindless.Limits flywheel$textureTableLimits();

    /**
     * Render thread: a guest program's own copy of its draw-set layout, which marks its pipeline layouts for its guest
     * sets: {@code table}, the texture table at {@link GuestBindless#SET}; {@code storage}, the bindings of its pushed
     * {@link GuestBindless#STORAGE_SET} (empty: none). Iris shares draw layouts between programs with equal draw
     * bindings.
     */
    long flywheel$guestDrawLayout(long drawLayout, boolean table, List<VulkanShaderBindings.LayoutBinding> storage);

    /**
     * A guest program's draw-set copy: {@code key}, by which Iris keys its pipeline libraries, Iris's draw bindings
     * followed by those of the guest sets at binding {@code -1 - (set << 16 | binding)}; its table and storage set
     * layout ({@code 0}: none).
     */
    record GuestDrawLayout(List<VulkanShaderBindings.LayoutBinding> key, boolean table, long storage) {
    }
}
