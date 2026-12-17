package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.4
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.TextureHandle;
#endif

/** Expands the 26.3 texture accessors for 26.4's {@code TextureHandle}. */
public macro class TextureOps {
    #if MC >= 26.4
    GpuTextureView TextureHandle.getTextureView() {
        return this.textureView();
    }

    GpuSampler TextureHandle.getSampler() {
        return this.sampler();
    }

    GpuTexture TextureHandle.texture() {
        return this.textureView().texture();
    }
    #endif
}
