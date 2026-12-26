package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.gl.GlTextureUnit;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.ARBIndirectParameters;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryStack;

import java.util.stream.IntStream;

/**
 * GL state borrowed by retained-surface preparation and drawing inside a LoD host's pass. Capture immediately
 * before that work on the render thread; close before the host resumes. The borrowed vertex array is rebound
 * after our draws without changing its element buffer.
 */
public final class FarGlState implements FarGpu.Scope {
    private static final int CLIP_DISTANCES = 4;
    private static final int[] TEXTURE_UNITS = IntStream.concat(IntStream.of(0, 1, 2),
            IntStream.range(10, Math.min(24,
                    GL11C.glGetInteger(GL20C.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS)))).toArray();
    private static final int MAX_UNIFORM_BINDINGS = GL11C.glGetInteger(GL31C.GL_MAX_UNIFORM_BUFFER_BINDINGS);
    private static final int[] UNIFORM_BINDINGS = IntStream.concat(
                                                                   IntStream.range(0, 13), IntStream.of(26))
                                                           .filter(index -> index < MAX_UNIFORM_BINDINGS).toArray();
    private static final int[] STORAGE_BINDINGS = IntStream.concat(
                                                                   IntStream.range(0, 16), IntStream.of(24, 25, 27))
                                                           .filter(index -> index < GlCompat.MAX_SHADER_STORAGE_BUFFER_BINDINGS)
                                                           .toArray();
    private static final int TARGETS = 8;
    static final int IMAGE_FIELDS = 6;
    private static final int BLEND_FIELDS = 6;
    private static final boolean INDIRECT_PARAMETERS = GlCompat.CAPABILITIES.OpenGL46
            || GlCompat.CAPABILITIES.GL_ARB_indirect_parameters;
    private static final FarGlState DEFAULT = new FarGlState(TEXTURE_UNITS, TEXTURE_UNITS, new TextureBindings[0]);

    private boolean active;
    private FarGlState nested;

    private int program;
    private int vertexArray;
    private int drawFramebuffer;
    private int readFramebuffer;
    private int activeTexture;
    private int arrayBuffer;
    private int indirect;
    private int dispatchIndirect;
    private int parameterBuffer;
    private int uniform;
    private int storage;
    private final int[] viewport = new int[4];
    private final int[] scissorBox = new int[4];
    private final int[] polygonMode = new int[2];
    private final int[] uniformBuffers = new int[UNIFORM_BINDINGS.length];
    private final long[] uniformStarts = new long[UNIFORM_BINDINGS.length];
    private final long[] uniformSizes = new long[UNIFORM_BINDINGS.length];
    private final int[] storageBuffers = new int[STORAGE_BINDINGS.length];
    private final long[] storageStarts = new long[STORAGE_BINDINGS.length];
    private final long[] storageSizes = new long[STORAGE_BINDINGS.length];
    private final int[] textureUnits;
    private final int[] arrayTextureUnits;
    private final int[] samplerUnits;
    private final TextureBindings[] extraTextureBindings;
    private final int[][] extraTextures;
    private final int[] textures;
    private final int[] arrayTextures;
    private final int[] samplers;
    private final int[] images = new int[8 * IMAGE_FIELDS];
    private boolean depth;
    private boolean depthMask;
    private int depthFunc;
    private boolean stencil;
    private final StencilFace stencilFront = new StencilFace();
    private final StencilFace stencilBack = new StencilFace();
    private boolean depthClamp;
    private int clipDistances;
    private int frontFace;
    private boolean cull;
    private boolean scissor;
    private boolean polygonOffset;
    private float polygonFactor;
    private float polygonUnits;
    private int blendEnabled;
    private final int[] blendState = new int[TARGETS * BLEND_FIELDS];
    private int colorMasks;

    /**
     * Retains a host's fixed texture layout across draws. The supplied unit lists must stay unchanged.
     * Samplers cover the union of the 2D, array and additional texture units.
     */
    public FarGlState(int[] textureUnits, int[] arrayTextureUnits, TextureBindings[] extraTextureBindings) {
        this.textureUnits = textureUnits;
        this.arrayTextureUnits = arrayTextureUnits;
        this.extraTextureBindings = extraTextureBindings;
        extraTextures = new int[extraTextureBindings.length][];
        for (int i = 0; i < extraTextureBindings.length; i++) {
            extraTextures[i] = new int[extraTextureBindings[i].units().length];
        }
        if (textureUnits == arrayTextureUnits && extraTextureBindings.length == 0) {
            samplerUnits = textureUnits;
        } else {
            var units = IntStream.concat(IntStream.of(textureUnits), IntStream.of(arrayTextureUnits));
            for (var bindings : extraTextureBindings) units = IntStream.concat(units, IntStream.of(bindings.units()));
            samplerUnits = units.distinct().toArray();
        }
        textures = new int[textureUnits.length];
        arrayTextures = new int[arrayTextureUnits.length];
        samplers = new int[samplerUnits.length];
    }

    /** Borrows the default texture layout on the render thread, until the returned scope closes. */
    public static FarGlState capture() {
        return DEFAULT.borrow();
    }

    /**
     * Saves the current host state on the render thread. Nested passes need their own snapshot until they
     * return to the outer pass. Each layout keeps one snapshot per depth reached.
     */
    public FarGlState borrow() {
        if (active) {
            if (nested == null) nested = new FarGlState(textureUnits, arrayTextureUnits, extraTextureBindings);
            return nested.borrow();
        }
        active = true;
        program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        vertexArray = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        drawFramebuffer = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        readFramebuffer = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        activeTexture = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        arrayBuffer = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        indirect = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
        dispatchIndirect = GL11C.glGetInteger(GL43C.GL_DISPATCH_INDIRECT_BUFFER_BINDING);
        parameterBuffer = INDIRECT_PARAMETERS
                ? GL11C.glGetInteger(ARBIndirectParameters.GL_PARAMETER_BUFFER_BINDING_ARB) : 0;
        uniform = GL11C.glGetInteger(GL31C.GL_UNIFORM_BUFFER_BINDING);
        storage = GL11C.glGetInteger(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING);
        depth = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        depthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        depthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        stencil = GL11C.glIsEnabled(GL11C.GL_STENCIL_TEST);
        stencilFront.read(false);
        stencilBack.read(true);
        depthClamp = GL11C.glIsEnabled(GL32C.GL_DEPTH_CLAMP);
        frontFace = GL11C.glGetInteger(GL11C.GL_FRONT_FACE);
        cull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        scissor = GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST);
        polygonOffset = GL11C.glIsEnabled(GL11C.GL_POLYGON_OFFSET_FILL);
        polygonFactor = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_FACTOR);
        polygonUnits = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_UNITS);
        GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, viewport);
        // Iris skips a _viewport equal to its last one (MixinGlStateManager_FramebufferBinding), which a host's raw
        // glViewport leaves stale; passing the live viewport through it reconciles the cache before our own calls.
        GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        GL11C.glGetIntegerv(GL11C.GL_SCISSOR_BOX, scissorBox);
        GL11C.glGetIntegerv(GL11C.GL_POLYGON_MODE, polygonMode);
        captureBuffers(GL31C.GL_UNIFORM_BUFFER_BINDING, GL31C.GL_UNIFORM_BUFFER_START,
                GL31C.GL_UNIFORM_BUFFER_SIZE, UNIFORM_BINDINGS, uniformBuffers, uniformStarts, uniformSizes);
        captureBuffers(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, GL43C.GL_SHADER_STORAGE_BUFFER_START,
                GL43C.GL_SHADER_STORAGE_BUFFER_SIZE, STORAGE_BINDINGS, storageBuffers, storageStarts, storageSizes);

        // A host may use raw GL; adopt its actual state before invoking cached Blaze3D setters.
        GlStateOps.activeTexture(activeTexture - GL13C.GL_TEXTURE0);
        for (int i = 0; i < textureUnits.length; i++) {
            int unit = textureUnits[i];
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            textures[i] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            if (GlTextureUnit.tracked(unit)) GlStateOps.textures()[unit].binding = textures[i];
            if (textureUnits == arrayTextureUnits) {
                arrayTextures[i] = GL11C.glGetInteger(GL30C.GL_TEXTURE_BINDING_2D_ARRAY);
            }
        }
        if (textureUnits != arrayTextureUnits) {
            for (int i = 0; i < arrayTextureUnits.length; i++) {
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + arrayTextureUnits[i]);
                arrayTextures[i] = GL11C.glGetInteger(GL30C.GL_TEXTURE_BINDING_2D_ARRAY);
            }
        }
        for (int i = 0; i < extraTextureBindings.length; i++) {
            var bindings = extraTextureBindings[i];
            var saved = extraTextures[i];
            for (int j = 0; j < saved.length; j++) {
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + bindings.units()[j]);
                saved[j] = GL11C.glGetInteger(bindings.bindingQuery());
            }
        }
        for (int i = 0; i < samplerUnits.length; i++) {
            samplers[i] = GL30C.glGetIntegeri(GL33C.GL_SAMPLER_BINDING, samplerUnits[i]);
        }
        GlStateOps._activeTexture(activeTexture);
        clipDistances = 0;
        for (int i = 0; i < CLIP_DISTANCES; i++) {
            if (GL11C.glIsEnabled(GL30C.GL_CLIP_DISTANCE0 + i)) clipDistances |= 1 << i;
        }

        captureImages(images);
        blendEnabled = 0;
        colorMasks = 0;
        try (var stack = MemoryStack.stackPush()) {
            var mask = stack.malloc(4);
            for (int target = 0; target < TARGETS; target++) {
                int at = target * BLEND_FIELDS;
                boolean enabled = GL30C.glIsEnabledi(GL11C.GL_BLEND, target);
                if (enabled) blendEnabled |= 1 << target;
                #if MC >= 26.3
                GlStateManager.BLEND_ENABLE[target] = enabled;
                #endif
                blendState[at] = GL30C.glGetIntegeri(GL14C.GL_BLEND_SRC_RGB, target);
                blendState[at + 1] = GL30C.glGetIntegeri(GL14C.GL_BLEND_DST_RGB, target);
                blendState[at + 2] = GL30C.glGetIntegeri(GL14C.GL_BLEND_SRC_ALPHA, target);
                blendState[at + 3] = GL30C.glGetIntegeri(GL14C.GL_BLEND_DST_ALPHA, target);
                blendState[at + 4] = GL30C.glGetIntegeri(GL20C.GL_BLEND_EQUATION_RGB, target);
                blendState[at + 5] = GL30C.glGetIntegeri(GL20C.GL_BLEND_EQUATION_ALPHA, target);
                GL30C.glGetBooleani_v(GL11C.GL_COLOR_WRITEMASK, target, mask);
                int channels = mask.get(0) | mask.get(1) << 1 | mask.get(2) << 2 | mask.get(3) << 3;
                colorMasks |= channels << (target * 4);
                GlStateOps.colorMask()[target] = channels;
            }
        }
        GlStateOps.readFbo(readFramebuffer);
        GlStateOps.writeFbo(drawFramebuffer);
        GlStateManager.DEPTH.mode.enabled = depth;
        GlStateManager.DEPTH.func = depthFunc;
        GlStateManager.DEPTH.mask = depthMask;
        GlStateManager.CULL.enable.enabled = cull;
        GlStateManager.SCISSOR.mode.enabled = scissor;
        GlStateManager.POLY_OFFSET.fill.enabled = polygonOffset;
        GlStateManager.POLY_OFFSET.factor = polygonFactor;
        GlStateManager.POLY_OFFSET.units = polygonUnits;
        #if MC < 26.3
        GlStateManager.BLEND[0].mode.enabled = (blendEnabled & 1) != 0;
        #endif
        synchronizeBlendCache();
        GlStateManager._glUseProgram(program);
        GlStateManager._glBindVertexArray(vertexArray);
        return this;
    }

    /**
     * A distinct additional texture target and its binding query, on units selected by a host's linked samplers.
     * The target must differ from the explicit 2D/array targets and its unit list remains fixed for this layout.
     */
    public record TextureBindings(int target, int bindingQuery, int[] units) {
    }

    @Override
    public void close() {
        GlStateOps.readFbo(-1);
        GlStateOps.writeFbo(-1);
        GlStateOps._glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, readFramebuffer);
        GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
        GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        GlStateManager._scissorBox(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        GlStateManager._glUseProgram(program);
        GlStateManager._glBindVertexArray(vertexArray);
        GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, arrayBuffer);
        GlStateManager._glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
        GlStateManager._glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, dispatchIndirect);
        if (INDIRECT_PARAMETERS) {
            GlStateManager._glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB, parameterBuffer);
        }
        restoreBuffers(GL31C.GL_UNIFORM_BUFFER, UNIFORM_BINDINGS, uniformBuffers, uniformStarts, uniformSizes);
        restoreBuffers(GL43C.GL_SHADER_STORAGE_BUFFER, STORAGE_BINDINGS, storageBuffers, storageStarts, storageSizes);
        GlStateManager._glBindBuffer(GL31C.GL_UNIFORM_BUFFER, uniform);
        GlStateManager._glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, storage);
        for (int i = 0; i < textureUnits.length; i++) {
            int unit = textureUnits[i];
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            if (GlTextureUnit.tracked(unit)) {
                // DSA bindings inside our passes bypass the 2D-binding cache.
                GlStateOps.textures()[unit].binding = -1;
                GlStateOps._bindTexture(textures[i]);
            } else {
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, textures[i]);
            }
            if (textureUnits == arrayTextureUnits) {
                GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, arrayTextures[i]);
            }
        }
        if (textureUnits != arrayTextureUnits) {
            for (int i = 0; i < arrayTextureUnits.length; i++) {
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + arrayTextureUnits[i]);
                GL11C.glBindTexture(GL30C.GL_TEXTURE_2D_ARRAY, arrayTextures[i]);
            }
        }
        for (int i = 0; i < extraTextureBindings.length; i++) {
            var bindings = extraTextureBindings[i];
            var saved = extraTextures[i];
            for (int j = 0; j < saved.length; j++) {
                GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + bindings.units()[j]);
                GL11C.glBindTexture(bindings.target(), saved[j]);
            }
        }
        for (int i = 0; i < samplerUnits.length; i++) {
            GL33C.glBindSampler(samplerUnits[i], samplers[i]);
        }
        GlStateOps._activeTexture(activeTexture);
        restoreImages(images);
        depth(depth);
        GlStateOps._depthFunc(depthFunc);
        GlStateOps._depthMask(depthMask);
        if (stencil) GL11C.glEnable(GL11C.GL_STENCIL_TEST);
        else GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        stencilFront.restore(GL11C.GL_FRONT);
        stencilBack.restore(GL11C.GL_BACK);
        if (depthClamp) GL11C.glEnable(GL32C.GL_DEPTH_CLAMP);
        else GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
        for (int i = 0; i < CLIP_DISTANCES; i++) {
            if ((clipDistances & (1 << i)) != 0) GL11C.glEnable(GL30C.GL_CLIP_DISTANCE0 + i);
            else GL11C.glDisable(GL30C.GL_CLIP_DISTANCE0 + i);
        }
        GL11C.glFrontFace(frontFace);
        cull(cull);
        scissor(scissor);
        polygonOffset(polygonOffset);
        GlStateOps._polygonOffset(polygonFactor, polygonUnits);
        GlStateManager._polygonMode(GL11C.GL_FRONT_AND_BACK, polygonMode[0]);
        restoreBlend();
        for (int target = 0; target < TARGETS; target++) {
            GlStateOps._colorMask(target, (colorMasks >>> (target * 4)) & 15);
        }
        GlStateTracker.invalidateEncoderProgramCache();
        active = false;
    }

    static void captureImages(int[] images) {
        for (int image = 0; image < images.length / IMAGE_FIELDS; image++) {
            int at = image * IMAGE_FIELDS;
            images[at] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_NAME, image);
            images[at + 1] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_LEVEL, image);
            images[at + 2] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_LAYERED, image);
            images[at + 3] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_LAYER, image);
            images[at + 4] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_ACCESS, image);
            images[at + 5] = GL30C.glGetIntegeri(GL42C.GL_IMAGE_BINDING_FORMAT, image);
        }
    }

    static void restoreImages(int[] images) {
        for (int image = 0; image < images.length / IMAGE_FIELDS; image++) {
            int at = image * IMAGE_FIELDS;
            GL42C.glBindImageTexture(image, images[at], images[at + 1], images[at + 2] != 0, images[at + 3],
                    images[at + 4], images[at + 5]);
        }
    }

    static void captureBuffers(int binding, int start, int size, int[] bindings, int[] buffers, long[] starts,
                               long[] sizes) {
        for (int index = 0; index < buffers.length; index++) {
            buffers[index] = GL30C.glGetIntegeri(binding, bindings[index]);
            starts[index] = GL32C.glGetInteger64i(start, bindings[index]);
            sizes[index] = GL32C.glGetInteger64i(size, bindings[index]);
        }
    }

    static void restoreBuffers(int target, int[] bindings, int[] buffers, long[] starts, long[] sizes) {
        for (int index = 0; index < buffers.length; index++) {
            if (sizes[index] == 0) GL30C.glBindBufferBase(target, bindings[index], buffers[index]);
            else GL30C.glBindBufferRange(target, bindings[index], buffers[index], starts[index], sizes[index]);
        }
    }

    private static final class StencilFace {
        private int function;
        private int reference;
        private int valueMask;
        private int writeMask;
        private int fail;
        private int depthFail;
        private int pass;

        void read(boolean back) {
            function = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_FUNC : GL11C.GL_STENCIL_FUNC);
            reference = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_REF : GL11C.GL_STENCIL_REF);
            valueMask = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_VALUE_MASK : GL11C.GL_STENCIL_VALUE_MASK);
            writeMask = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_WRITEMASK : GL11C.GL_STENCIL_WRITEMASK);
            fail = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_FAIL : GL11C.GL_STENCIL_FAIL);
            depthFail = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_PASS_DEPTH_FAIL : GL11C.GL_STENCIL_PASS_DEPTH_FAIL);
            pass = GL11C.glGetInteger(back ? GL20C.GL_STENCIL_BACK_PASS_DEPTH_PASS : GL11C.GL_STENCIL_PASS_DEPTH_PASS);
        }

        void restore(int face) {
            GL20C.glStencilFuncSeparate(face, function, reference, valueMask);
            GL20C.glStencilMaskSeparate(face, writeMask);
            GL20C.glStencilOpSeparate(face, fail, depthFail, pass);
        }
    }

    private void synchronizeBlendCache() {
        GlStateManager.BlendState blend = #if MC >= 26.3 GlStateManager.BLEND #else GlStateManager.BLEND[0] #endif;
        blend.srcRgb = blendState[0];
        blend.dstRgb = blendState[1];
        blend.srcAlpha = blendState[2];
        blend.dstAlpha = blendState[3];
        blend.modeRgb = blendState[4];
        blend.modeAlpha = blendState[5];
    }

    private void restoreBlend() {
        // Blaze3D's tracked factors/equations apply globally, so restore the remaining indexed targets afterwards.
        GlStateOps._blendFuncSeparate(blendState[0], blendState[1], blendState[2], blendState[3]);
        GlStateOps._blendEquationSeparate(blendState[4], blendState[5]);
        #if MC >= 26.3
        for (int target = 0; target < TARGETS; target++) {
            if ((blendEnabled & (1 << target)) != 0) GlStateOps._enableBlend(target);
            else GlStateOps._disableBlend(target);
        }
        #else
        if ((blendEnabled & 1) != 0) GlStateOps._enableBlend(0);
        else GlStateOps._disableBlend(0);
        #endif
        for (int target = 1; target < TARGETS; target++) {
            int at = target * BLEND_FIELDS;
            ARBDrawBuffersBlend.glBlendFuncSeparateiARB(target, blendState[at], blendState[at + 1], blendState[at + 2],
                    blendState[at + 3]);
            ARBDrawBuffersBlend.glBlendEquationSeparateiARB(target, blendState[at + 4], blendState[at + 5]);
            #if MC < 26.3
            if ((blendEnabled & (1 << target)) != 0) GL30C.glEnablei(GL11C.GL_BLEND, target);
            else GL30C.glDisablei(GL11C.GL_BLEND, target);
            #endif
        }
    }

    private static void depth(boolean enabled) {
        if (enabled) GlStateOps._enableDepthTest();
        else GlStateOps._disableDepthTest();
    }

    private static void cull(boolean enabled) {
        if (enabled) GlStateOps._enableCull();
        else GlStateOps._disableCull();
    }

    private static void scissor(boolean enabled) {
        if (enabled) GlStateOps._enableScissorTest();
        else GlStateOps._disableScissorTest();
    }

    private static void polygonOffset(boolean enabled) {
        if (enabled) GlStateOps._enablePolygonOffset();
        else GlStateOps._disablePolygonOffset();
    }
}
