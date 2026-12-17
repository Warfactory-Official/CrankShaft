package dev.engine_room.flywheel.backend.engine.far;

/**
 * The far compute kernels as internal/far defines them. {@link #CULL}, {@link #BOUNDS} and {@link #BRICKS} cover
 * the instance types of the device's prepared snapshot; {@link #APPLY} is the indirect engine's count apply.
 */
public enum FarKernel {
    ENTRIES,
    CULL,
    APPLY,
    PARTS,
    BOUNDS,
    BRICKS,
    BAKE_FINISH,
    BAKE_MIP,
    BAKE_COMPARE,
    LAYER_SORT,
    LAYER_MIP,
    LAYER_COPY,
    LAYER_COMPARE
}
