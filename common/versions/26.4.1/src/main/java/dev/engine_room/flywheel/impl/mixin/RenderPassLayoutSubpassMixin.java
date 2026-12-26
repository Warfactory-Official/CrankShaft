package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * An engine pass has as many color attachments as the device allows, vanilla's at most five. Compat with Iris: it
 * replaces the same constant for its own passes.
 */
@Mixin(RenderPassLayout.Builder.Subpass.class)
abstract class RenderPassLayoutSubpassMixin {
    @Shadow @Final private String name;

    @ModifyExpressionValue(method = "withColorAttachment(Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Builder$Attachment;I)Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Builder$Subpass;",
            at = @At(value = "CONSTANT", args = "intValue=4"))
    private int flywheel$lastColorAttachment(int last) {
        if (!name.startsWith("flywheel:")) return last;
        return (VkContext.isVulkanHost() ? (int) VkCaps.MAX_COLOR_ATTACHMENTS : GlCompat.MAX_COLOR_ATTACHMENTS) - 1;
    }
}
