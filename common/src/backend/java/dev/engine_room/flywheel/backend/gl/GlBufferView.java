package dev.engine_room.flywheel.backend.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
#if MC >= 26.4
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
#endif

/**
 * A Mojang buffer naming a GL buffer that its creator allocates, grows and deletes. Consumers bind it; they never
 * close or map it. Valid until the creator {@link #release releases} it. Render thread.
 */
public final class GlBufferView extends GlBuffer {
    private static final int USAGE = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_VERTEX
            | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
    private boolean released;

    public GlBufferView(int handle, long size) {
        #if MC >= 26.4
        // GpuDevice.backend is access-widened (NeoForge accesstransformer.cfg / Fabric accesswidener).
        super((GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend, USAGE, size, handle, false);
        #else
        super(USAGE, size, handle, false);
        #endif
    }

    /**
     * The creator replaced or deleted the named buffer.
     */
    public void release() {
        released = true;
    }

    @Override
    public boolean isClosed() {
        return released;
    }

    @Override
    public void close() {
        throw new UnsupportedOperationException("A GL buffer view is released by its creator");
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        throw new UnsupportedOperationException("A GL buffer view is never mapped");
    }
}
