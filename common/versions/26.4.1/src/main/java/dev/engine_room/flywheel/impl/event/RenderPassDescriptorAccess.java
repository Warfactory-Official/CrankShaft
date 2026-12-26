package dev.engine_room.flywheel.impl.event;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import java.util.HashMap;
import java.util.List;

/**
 * Creation-time attachments, in its layout's order, and current uniform bindings retained by
 * {@code FrontendRenderPass}; level rendering continues them after yielding the main pass to the engine. Render thread
 * only.
 */
public interface RenderPassDescriptorAccess {
    List<GpuTextureView> flywheel$attachments();

    RenderPass.RenderArea flywheel$renderArea();

    /** Uniform name to bound value; {@code FrontendRenderPass.setPipeline} applies them. */
    HashMap<String, Object> flywheel$uniforms();
}
