package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.gl.GlTextureUnit;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;

/**
 * Bindings borrowed by the far renderer's compute-only host callbacks. Capture on the render thread immediately
 * before the named operation and close before its host resumes; raster state remains owned by the host.
 */
public final class FarComputeState implements FarGpu.Scope {
    private static final int[] NO_STORAGE_BINDINGS = {};
    private static final int[] PUBLICATION_STORAGE_BINDINGS = {0, 3, 7, 9, 11, 13, 14};
    private static final FarComputeState OCCLUSION =
            new FarComputeState(NO_STORAGE_BINDINGS, 11, 2, GL11C.GL_TEXTURE_2D, 7);
    private static final FarComputeState PUBLICATION =
            new FarComputeState(PUBLICATION_STORAGE_BINDINGS, 10, 6, GL30C.GL_TEXTURE_2D_ARRAY, 6);

    private boolean active;
    private FarComputeState nested;
    private int program;
    private int activeTexture;
    private int storage;
    private final int[] storageBindings;
    private final int[] storageBuffers;
    private final long[] storageStarts;
    private final long[] storageSizes;
    private final int firstTexture;
    private final int textureTarget;
    private final int[] textures;
    private final int[] samplers;
    private final int[] images;

    private FarComputeState(int[] storageBindings, int firstTexture, int textureCount, int textureTarget,
                            int imageCount) {
        this.storageBindings = storageBindings;
        storageBuffers = new int[storageBindings.length];
        storageStarts = new long[storageBindings.length];
        storageSizes = new long[storageBindings.length];
        this.firstTexture = firstTexture;
        this.textureTarget = textureTarget;
        textures = new int[textureCount];
        samplers = new int[textureCount];
        images = new int[imageCount * FarGlState.IMAGE_FIELDS];
    }

    private FarComputeState borrow() {
        if (active) {
            if (nested == null) {
                nested = new FarComputeState(storageBindings, firstTexture, textures.length, textureTarget,
                        images.length / FarGlState.IMAGE_FIELDS);
            }
            return nested.borrow();
        }
        active = true;
        program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        activeTexture = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        if (storageBindings.length != 0) {
            storage = GL11C.glGetInteger(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING);
            FarGlState.captureBuffers(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, GL43C.GL_SHADER_STORAGE_BUFFER_START,
                    GL43C.GL_SHADER_STORAGE_BUFFER_SIZE, storageBindings, storageBuffers, storageStarts, storageSizes);
        }
        GlStateOps.activeTexture(activeTexture - GL13C.GL_TEXTURE0);
        int textureBinding = textureTarget == GL11C.GL_TEXTURE_2D ? GL11C.GL_TEXTURE_BINDING_2D
                : GL30C.GL_TEXTURE_BINDING_2D_ARRAY;
        for (int i = 0; i < textures.length; i++) {
            int unit = firstTexture + i;
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            textures[i] = GL11C.glGetInteger(textureBinding);
            if (textureTarget == GL11C.GL_TEXTURE_2D && GlTextureUnit.tracked(unit)) {
                GlStateOps.textures()[unit].binding = textures[i];
            }
            samplers[i] = GL30C.glGetIntegeri(GL33C.GL_SAMPLER_BINDING, unit);
        }
        GlStateOps._activeTexture(activeTexture);
        FarGlState.captureImages(images);
        // Raw host programs bypass the managed bind hooks. The first compute bind needs the actual program.
        GlStateTracker._setProgram(program);
        return this;
    }

    /**
     * Borrows only the 2D inputs and images used by {@link SceneOcclusion#capture(FarDepth)}.
     */
    public static FarComputeState captureOcclusion() {
        return OCCLUSION.borrow();
    }

    /**
     * Borrows the atlas comparison inputs, storage ranges and output images used to publish layered bakes.
     */
    public static FarComputeState captureLayerPublication() {
        return PUBLICATION.borrow();
    }

    @Override
    public void close() {
        if (storageBindings.length != 0) {
            FarGlState.restoreBuffers(GL43C.GL_SHADER_STORAGE_BUFFER, storageBindings, storageBuffers, storageStarts,
                    storageSizes);
            GlStateManager._glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, storage);
        }
        for (int i = 0; i < textures.length; i++) {
            int unit = firstTexture + i;
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            if (textureTarget == GL11C.GL_TEXTURE_2D && GlTextureUnit.tracked(unit)) {
                GlStateOps.textures()[unit].binding = -1;
                GlStateOps._bindTexture(textures[i]);
            } else {
                GL11C.glBindTexture(textureTarget, textures[i]);
            }
            GL33C.glBindSampler(unit, samplers[i]);
        }
        GlStateOps._activeTexture(activeTexture);
        FarGlState.restoreImages(images);
        GlStateManager._glUseProgram(program);
        GlStateTracker.invalidateEncoderProgramCache();
        active = false;
    }
}
