package dev.engine_room.flywheel.impl.mixin;

import dev.engine_room.flywheel.lib.visual.component.GlyphAtlases;
import net.minecraft.client.gui.font.FontTexture;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Records each newly-registered font atlas's {@code GpuTextureView -> Identifier} mapping into {@link GlyphAtlases}.
 */
@Mixin(FontTexture.class)
abstract class FontTextureMixin {
    @Shadow
    @Final
    private TextureResources texture;
    @Shadow
    @Final
    private Identifier textureId;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$recordAtlas(CallbackInfo _) {
        GlyphAtlases.register(texture.textureView(), textureId);
    }
}
