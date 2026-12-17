package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.4
import net.minecraft.client.renderer.texture.TextureHandle;
#else
import net.minecraft.client.renderer.texture.AbstractTexture;
#endif

#if MC >= 26.4
public typealias GameTexture = TextureHandle;
#else
public typealias GameTexture = AbstractTexture;
#endif
