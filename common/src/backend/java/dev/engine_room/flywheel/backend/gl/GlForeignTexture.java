package dev.engine_room.flywheel.backend.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.FrameBufferCache;
import com.mojang.renderpearl.backend.opengl.GlConst;
#if MC >= 26.4
import com.mojang.renderpearl.backend.opengl.GlDevice;
#endif
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
#if MC >= 26.4
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
#endif
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL45C;

/**
 * A Mojang view of a GL texture name that another renderer allocates and deletes (DH's OPEN_GL engine, Voxy), at the
 * level-0 size that renderer reports; neither the texture nor its name is deleted here. Render thread.
 */
public final class GlForeignTexture implements AutoCloseable {
    private static final GpuFormat[] FORMATS = GpuFormat.values();
    private final String label;
    private @Nullable GlTextureView view;

    public GlForeignTexture(String label) {
        this.label = label;
    }

    /**
     * {@code width} and {@code height}: the size the owner reports for {@code id}, read from its own state; GL is
     * queried only when the name or that size changes.
     */
    public GpuTextureView view(int id, int width, int height) {
        if (view == null || view.glId() != id || view.getWidth(0) != width || view.getHeight(0) != height) {
            close();
            int glWidth = GL45C.glGetTextureLevelParameteri(id, 0, GL11C.GL_TEXTURE_WIDTH);
            int glHeight = GL45C.glGetTextureLevelParameteri(id, 0, GL11C.GL_TEXTURE_HEIGHT);
            if (glWidth != width || glHeight != height) {
                throw new IllegalStateException(label + " " + id + " is " + glWidth + "x" + glHeight
                        + ", reported " + width + "x" + height);
            }
            view = wrap(id, format(GL45C.glGetTextureLevelParameteri(id, 0, GL11C.GL_TEXTURE_INTERNAL_FORMAT)),
                    width, height);
        }
        return view;
    }

    private GlTextureView wrap(int id, GpuFormat format, int width, int height) {
        #if MC >= 26.4
        var device = (GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend;
        var unused = new FrameBufferCache(device.stateManager());
        var texture = new GlTexture(device, GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                label, format, width, height, 1, 1, id, unused) {
        };
        return new GlTextureView(device, texture, 0, 1, unused) {
        };
        #else
        var unused = new FrameBufferCache();
        var texture = new GlTexture(GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT, label,
                format, width, height, 1, 1, id, unused) {
        };
        return new GlTextureView(texture, 0, 1, unused) {
        };
        #endif
    }

    private static GpuFormat format(int internal) {
        for (var format : FORMATS) {
            if (GlConst.toGlInternalId(format) == internal) return format;
        }
        throw new IllegalStateException("No Mojang format for GL internal format 0x" + Integer.toHexString(internal));
    }

    @Override
    public void close() {
        if (view != null) {
            view.close();
            view = null;
        }
    }
}
