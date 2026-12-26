package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.layout.Layout;
import net.minecraft.resources.Identifier;

/**
 * A struct stored in {@link GpuMemory}. Shaders that list it get the GLSL struct {@code <namespace>_<path>}, every
 * character of the id other than a letter or digit replaced by an underscore, and for {@code hbm:clip_key}:
 * <pre>{@code
 * const uint hbm_clip_key_STRIDE;                                       // in uints
 * hbm_clip_key hbm_clip_key_load(uint address, uint index);
 * void hbm_clip_key_store(uint address, uint index, hbm_clip_key value); // compute only
 * }</pre>
 * {@code address} is a {@link GpuMemory#address()}. Every such shader can also read {@code uint flw_heap[]}, which an
 * address indexes directly; compute shaders can write it and use it with atomics.
 *
 * <p>No element may be named {@code length}: GLSL reads {@code value.length} as the array method.</p>
 */
public record StructType(Identifier id, Layout layout) {
    public StructType {
        if (layout.asMap().containsKey("length")) {
            throw new IllegalArgumentException("Struct " + id + " has an element named length, which GLSL reserves");
        }
    }
}
