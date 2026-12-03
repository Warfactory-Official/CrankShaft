package dev.engine_room.flywheel.api.material;

import net.minecraft.resources.Identifier;

/**
 * A vertex and fragment shader pair that can be attached to a material.
 */
public interface MaterialShaders {
    /**
     * @apiNote {@code flywheel/} is implicitly prepended to the {@link Identifier}'s path.
     */
    Identifier vertexSource();

    /**
     * @apiNote {@code flywheel/} is implicitly prepended to the {@link Identifier}'s path.
     */
    Identifier fragmentSource();

    /**
     * Whether the material vertex shader leaves the instance's vertex positions unchanged.
     */
    default boolean preservesPosition() {
        return false;
    }

    /**
     * Whether the material vertex shader moves vertex positions over time ({@code flw_gameMillis},
     * {@code flw_partialTick}, {@code flw_renderTicks}, {@code flw_renderSeconds} or {@code flw_systemSeconds}):
     * shaderpack motion vectors then evaluate every instance drawn with it again at the previous frame's time inputs,
     * written since or not.
     */
    default boolean timeAnimated() {
        return false;
    }
}
