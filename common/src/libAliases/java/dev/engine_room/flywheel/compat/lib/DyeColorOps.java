package dev.engine_room.flywheel.compat.lib;

#if MC >= 26.4
import net.minecraft.util.CommonColors;
import net.minecraft.world.item.DyeColor;
#endif

/** Expands the 26.3 dye tint accessor; 26.4 moved the tint table out of {@code DyeColor}. */
public macro class DyeColorOps {
    #if MC >= 26.4
    int DyeColor.getTextureDiffuseColor() {
        return CommonColors.TEXTURE_TINT_COLORS.pick(this);
    }
    #endif
}
