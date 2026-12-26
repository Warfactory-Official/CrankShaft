package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.api.material.Material;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Backend-neutral bindless texture slot registry: permanent slots per (texture, blur, mipmap), written into the
 * draw command's {@code packedTexIndices} and realized by whichever table is active this session --
 * {@code VkBindlessTable} (descriptor array, set 1) or {@code GlBindlessTable} (ARB_bindless_texture handle SSBO).
 * Slots 1..15 are reserved for engine frame resources (used by the VK table); material slots start at 16 and are
 * never recycled. Render-thread only.
 */
public final class BindlessSlots {
    /**
     * Sanity ceiling on the registry; the VK table additionally clamps to the driver's UAB limits.
     */
    public static final int MAX_SLOTS = 65536;
    public static final int FIRST_MATERIAL_SLOT = 16;
    // A slot is 16 bits in the draw command. Keep the four blur/mipmap combinations together,
    // with a separate word for textures that supply their own sampler. Zero means unassigned.
    private static final Object2LongOpenHashMap<Identifier> materialSamplers = new Object2LongOpenHashMap<>();
    private static final Object2LongOpenHashMap<Identifier> textureSamplers = new Object2LongOpenHashMap<>();
    private static final List<Key> keys = new ArrayList<>();

    private BindlessSlots() {
    }

    /**
     * The permanent slot for {@code material}'s texture + filter pair; allocates on first sight.
     */
    public static int slot(Material material) {
        var texture = material.texture();
        boolean blur = material.blur();
        boolean mipmap = material.mipmap();
        boolean useTextureSampler = material.useTextureSampler();
        var slots = useTextureSampler ? textureSamplers : materialSamplers;
        int shift = (blur ? 16 : 0) | (mipmap ? 32 : 0);
        long word = slots.getLong(texture);
        int slot = (int) (word >>> shift) & 0xFFFF;
        if (slot != 0) return slot;

        slot = keys.size() + FIRST_MATERIAL_SLOT;
        if (slot >= MAX_SLOTS) {
            throw new IllegalStateException("Bindless texture slot registry exhausted (" + MAX_SLOTS + " slots)");
        }
        slots.put(texture, word | (long) slot << shift);
        keys.add(new Key(texture, blur, mipmap, useTextureSampler));
        return slot;
    }

    public static int count() {
        return keys.size();
    }

    public static Key key(int i) {
        return keys.get(i);
    }

    public record Key(Identifier texture, boolean blur, boolean mipmap, boolean useTextureSampler) {
    }
}
