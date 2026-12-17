package dev.engine_room.flywheel.backend.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;

/**
 * The GL device's state cache. Initialised at first use, on a GL host after device creation; the device lives for the
 * process.
 */
public final class GlStates {
    public static final GlStateManager STATE = ((GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend)
            .stateManager();

    private GlStates() {
    }
}
