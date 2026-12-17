package dev.engine_room.flywheel.backend.engine.far;

import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/**
 * Current-frame opaque terrain in the retained renderer's reversed-Z projection, reduced to a HiZ pyramid that far
 * and live-instance cullers sample. Render thread.
 */
interface FarOcclusion {
    FarGpu.Scope NO_STATE = () -> {
    };

    static FarOcclusion create() {
        return VkContext.isVulkanHost() ? new VkFarOcclusion() : new FarGlOcclusion();
    }

    /**
     * The program set a pyramid compiles against; one made under another is rebuilt.
     */
    static @Nullable Object programs() {
        return VkContext.isVulkanHost() ? VkPrograms.get() : IndirectPrograms.get();
    }

    /**
     * Borrows the device state a capture outside any far device scope touches; close restores it.
     */
    static FarGpu.Scope borrowState() {
        return VkContext.isVulkanHost() ? NO_STATE : FarGlOcclusion.borrowState()::close;
    }

    /**
     * Merges {@code source} into the pyramid through the far {@code projection}; false until the merge compiles.
     */
    boolean capture(FarDepth source, Matrix4fc projection);

    int levels();

    /**
     * The pyramid's GL texture name, for diagnostics; 0 on Vulkan.
     */
    int texture();

    /**
     * Binds the pyramid where {@code gpu}'s cullers sample it.
     */
    void bind(FarGpu gpu);

    void delete();
}
