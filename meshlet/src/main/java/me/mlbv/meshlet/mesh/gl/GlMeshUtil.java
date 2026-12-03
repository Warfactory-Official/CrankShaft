// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock
package me.mlbv.meshlet.mesh.gl;

import com.mojang.renderpearl.api.buffers.GpuBuffer;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainReceiverBuffers;
import dev.engine_room.flywheel.backend.gl.buffer.GlDeviceAddressRetirement;
import dev.engine_room.flywheel.backend.gl.GlTextureLevelState;
import org.lwjgl.opengl.*;

import java.nio.ByteBuffer;


final class GlMeshUtil {
    private GlMeshUtil() {
    }

    static int gpuBufferHandle(GpuBuffer buffer) {
        if (buffer == null || buffer.isClosed()) {
            return -1;
        }
        if (!(buffer instanceof GlBuffer glBuffer)) {
            return -1;
        }
        return glBuffer.handle();
    }

    static void bindTexture(int unit, GpuTextureView view, int samplerObj) {
        if (view == null || !(view.texture() instanceof GlTexture glTexture)) {
            return;
        }
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(glTexture.glId());
        GL33C.glBindSampler(unit, samplerObj);
        GlTextureLevelState.applyMipLevels(glTexture, view.baseMipLevel(), view.baseMipLevel() + view.mipLevels() - 1);
    }

    static long fetchResidentAddress(int handle) {
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, handle);
        if (!NVShaderBufferLoad.glIsBufferResidentNV(GL31C.GL_COPY_READ_BUFFER)) {
            NVShaderBufferLoad.glMakeBufferResidentNV(GL31C.GL_COPY_READ_BUFFER, GL15C.GL_READ_ONLY);
            GlDeviceAddressRetirement.foreign(handle);
        }
        return NVShaderBufferLoad.glGetBufferParameterui64NV(GL31C.GL_COPY_READ_BUFFER,
                NVShaderBufferLoad.GL_BUFFER_GPU_ADDRESS_NV);
    }

    static void uploadReceiverPointers(GpuBuffer[] geometryBuffers, int regionCount, GlGeometryPtrBuffer ptrs,
                                       GlResidentAddressCache residentAddresses) {
        var scratch = ptrs.ensureCapacity(regionCount);
        for (int slot = 0; slot < regionCount; slot++) {
            scratch.putLong(slot * Long.BYTES, residentAddresses.address(
                    TerrainReceiverBuffers.find(geometryBuffers[slot])));
        }
        residentAddresses.finishFill();
        ptrs.flush(regionCount);
    }

    static void uploadGeometryPointers(GpuBuffer[] geometryBuffers, int regionCount, GlGeometryPtrBuffer ptrs,
                                       GlResidentAddressCache residentAddresses) {
        ByteBuffer scratch = ptrs.ensureCapacity(regionCount);
        for (int slot = 0; slot < regionCount; slot++) {
            scratch.putLong(slot * Long.BYTES, residentAddresses.address(geometryBuffers[slot]));
        }
        residentAddresses.finishFill();
        ptrs.flush(regionCount);
    }
}
