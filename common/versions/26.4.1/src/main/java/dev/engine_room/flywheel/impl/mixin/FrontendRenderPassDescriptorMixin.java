package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import dev.engine_room.flywheel.impl.event.LevelRenderPassScope;
import dev.engine_room.flywheel.impl.event.RenderPassDescriptorAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.HashMap;
import java.util.List;

@Mixin(FrontendRenderPass.class)
abstract class FrontendRenderPassDescriptorMixin implements RenderPassDescriptorAccess {
    @Shadow @Final private List<GpuTextureView> attachmentTextureViews;
    @Shadow @Final private RenderPass.RenderArea renderArea;
    @Shadow @Final protected HashMap<String, Object> uniforms;

    @Override
    public List<GpuTextureView> flywheel$attachments() {
        return attachmentTextureViews;
    }

    @Override
    public RenderPass.RenderArea flywheel$renderArea() {
        return renderArea;
    }

    @Override
    public HashMap<String, Object> flywheel$uniforms() {
        return uniforms;
    }

    @Redirect(method = "<init>", at = @At(value = "NEW", target = "Ljava/util/HashMap;"))
    private HashMap<String, Object> flywheel$initializeUniforms() {
        return LevelRenderPassScope.createUniformMap();
    }
}
