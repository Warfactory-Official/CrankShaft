package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.4
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.backend.gl.GlStates;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
#endif
import com.mojang.renderpearl.backend.opengl.GlStateManager;

/**
 * Expands to the native GL state calls for the selected Minecraft version: 26.4 moved the tracked state onto the GL
 * device's instance and dropped the untracked wrappers, which keep their 26.3 names here as raw GL.
 */
public macro class GlStateOps {
    void _activeTexture(int texture) {
        #if MC >= 26.4
        GlStates.STATE._activeTexture(texture);
        #else
        GlStateManager._activeTexture(texture);
        #endif
    }

    void _colorMask(int writeMask) {
        #if MC >= 26.4
        GlStates.STATE._colorMask(writeMask);
        #else
        GlStateManager._colorMask(writeMask);
        #endif
    }

    void _colorMask(int index, int writeMask) {
        #if MC >= 26.4
        GlStates.STATE._colorMask(index, writeMask);
        #else
        GlStateManager._colorMask(index, writeMask);
        #endif
    }

    void _depthMask(boolean mask) {
        #if MC >= 26.4
        GlStates.STATE._depthMask(mask);
        #else
        GlStateManager._depthMask(mask);
        #endif
    }

    void _depthFunc(int func) {
        #if MC >= 26.4
        GlStates.STATE._depthFunc(func);
        #else
        GlStateManager._depthFunc(func);
        #endif
    }

    void _enableDepthTest() {
        #if MC >= 26.4
        GlStates.STATE._enableDepthTest();
        #else
        GlStateManager._enableDepthTest();
        #endif
    }

    void _disableDepthTest() {
        #if MC >= 26.4
        GlStates.STATE._disableDepthTest();
        #else
        GlStateManager._disableDepthTest();
        #endif
    }

    void _enableBlend(int index) {
        #if MC >= 26.4
        GlStates.STATE._enableBlend(index);
        #else
        GlStateManager._enableBlend(index);
        #endif
    }

    void _disableBlend(int index) {
        #if MC >= 26.4
        GlStates.STATE._disableBlend(index);
        #else
        GlStateManager._disableBlend(index);
        #endif
    }

    void _blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        #if MC >= 26.4
        GlStates.STATE._blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        #else
        GlStateManager._blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        #endif
    }

    void _blendEquationSeparate(int modeRgb, int modeAlpha) {
        #if MC >= 26.4
        GlStates.STATE._blendEquationSeparate(modeRgb, modeAlpha);
        #else
        GlStateManager._blendEquationSeparate(modeRgb, modeAlpha);
        #endif
    }

    void _enableCull() {
        #if MC >= 26.4
        GlStates.STATE._enableCull();
        #else
        GlStateManager._enableCull();
        #endif
    }

    void _disableCull() {
        #if MC >= 26.4
        GlStates.STATE._disableCull();
        #else
        GlStateManager._disableCull();
        #endif
    }

    void _enablePolygonOffset() {
        #if MC >= 26.4
        GlStates.STATE._enablePolygonOffset();
        #else
        GlStateManager._enablePolygonOffset();
        #endif
    }

    void _disablePolygonOffset() {
        #if MC >= 26.4
        GlStates.STATE._disablePolygonOffset();
        #else
        GlStateManager._disablePolygonOffset();
        #endif
    }

    void _polygonOffset(float factor, float units) {
        #if MC >= 26.4
        GlStates.STATE._polygonOffset(factor, units);
        #else
        GlStateManager._polygonOffset(factor, units);
        #endif
    }

    void _enableScissorTest() {
        #if MC >= 26.4
        GlStates.STATE._enableScissorTest();
        #else
        GlStateManager._enableScissorTest();
        #endif
    }

    void _disableScissorTest() {
        #if MC >= 26.4
        GlStates.STATE._disableScissorTest();
        #else
        GlStateManager._disableScissorTest();
        #endif
    }

    int _genTexture() {
        #if MC >= 26.4
        return GlStates.STATE._genTexture();
        #else
        return GlStateManager._genTexture();
        #endif
    }

    void _deleteTexture(int id) {
        #if MC >= 26.4
        GlStates.STATE._deleteTexture(id);
        #else
        GlStateManager._deleteTexture(id);
        #endif
    }

    void _bindTexture(int id) {
        #if MC >= 26.4
        GlStates.STATE._bindTexture(id);
        #else
        GlStateManager._bindTexture(id);
        #endif
    }

    void _glBindFramebuffer(int target, int framebuffer) {
        #if MC >= 26.4
        GlStates.STATE._glBindFramebuffer(target, framebuffer);
        #else
        GlStateManager._glBindFramebuffer(target, framebuffer);
        #endif
    }

    void _glDeleteFramebuffers(int framebuffer) {
        #if MC >= 26.4
        GlStates.STATE._glDeleteFramebuffers(framebuffer);
        #else
        GlStateManager._glDeleteFramebuffers(framebuffer);
        #endif
    }

    int activeTexture() {
        return #if MC >= 26.4 GlStates.STATE.activeTexture #else GlStateManager.activeTexture #endif;
    }

    void activeTexture(int unit) {
        #if MC >= 26.4 GlStates.STATE.activeTexture #else GlStateManager.activeTexture #endif = unit;
    }

    GlStateManager.TextureState[] textures() {
        return #if MC >= 26.4 GlStates.STATE.TEXTURES #else GlStateManager.TEXTURES #endif;
    }

    int[] colorMask() {
        return #if MC >= 26.4 GlStates.STATE.COLOR_MASK #else GlStateManager.COLOR_MASK #endif;
    }

    int readFbo() {
        return #if MC >= 26.4 GlStates.STATE.readFbo #else GlStateManager.readFbo #endif;
    }

    void readFbo(int framebuffer) {
        #if MC >= 26.4 GlStates.STATE.readFbo #else GlStateManager.readFbo #endif = framebuffer;
    }

    int writeFbo() {
        return #if MC >= 26.4 GlStates.STATE.writeFbo #else GlStateManager.writeFbo #endif;
    }

    void writeFbo(int framebuffer) {
        #if MC >= 26.4 GlStates.STATE.writeFbo #else GlStateManager.writeFbo #endif = framebuffer;
    }
    #if MC >= 26.4

    static GlStateManager.BlendState GlStateManager.BLEND = GlStates.STATE.blend;

    static boolean[] GlStateManager.BLEND_ENABLE = GlStates.STATE.blendEnable;

    static GlStateManager.DepthState GlStateManager.DEPTH = GlStates.STATE.depth;

    static GlStateManager.CullState GlStateManager.CULL = GlStates.STATE.cull;

    static GlStateManager.PolygonOffsetState GlStateManager.POLY_OFFSET = GlStates.STATE.polyOffset;

    static GlStateManager.ScissorState GlStateManager.SCISSOR = GlStates.STATE.scissor;

    // The three binds keep GlStateTracker and the GL encoder's pipeline cache coherent, as 26.3's
    // GlStateManagerMixin hooks did.
    static void GlStateManager._glUseProgram(int program) {
        GlStateTracker.useProgram(program);
    }

    static void GlStateManager._glBindVertexArray(int arrayId) {
        GlStateTracker.bindVao(arrayId);
    }

    static void GlStateManager._glBindBuffer(int target, int buffer) {
        GL15C.glBindBuffer(target, buffer);
        GlStateTracker._setBuffer(target, buffer);
    }

    static void GlStateManager._viewport(int x, int y, int width, int height) {
        GL11C.glViewport(x, y, width, height);
    }

    static void GlStateManager._scissorBox(int x, int y, int width, int height) {
        GL11C.glScissor(x, y, width, height);
    }

    static void GlStateManager._polygonMode(int face, int mode) {
        GL11C.glPolygonMode(face, mode);
    }

    static void GlStateManager._texParameter(int target, int name, int value) {
        GL11C.glTexParameteri(target, name, value);
    }

    static int GlStateManager._getError() {
        return GL11C.glGetError();
    }

    static int GlStateManager.glGetProgrami(int program, int pname) {
        return GL20C.glGetProgrami(program, pname);
    }

    static void GlStateManager.glDeleteProgram(int program) {
        GL20C.glDeleteProgram(program);
    }

    static int GlStateManager.glGetShaderi(int shader, int pname) {
        return GL20C.glGetShaderi(shader, pname);
    }

    static int GlStateManager.glCreateShader(int type) {
        return GL20C.glCreateShader(type);
    }

    static int GlStateManager.glCreateProgram() {
        return GL20C.glCreateProgram();
    }

    static void GlStateManager.glCompileShader(int shader) {
        GL20C.glCompileShader(shader);
    }

    static void GlStateManager.glAttachShader(int program, int shader) {
        GL20C.glAttachShader(program, shader);
    }

    static void GlStateManager._glBindAttribLocation(int program, int location, CharSequence name) {
        GL20C.glBindAttribLocation(program, location, name);
    }

    static void GlStateManager.glLinkProgram(int program) {
        GL20C.glLinkProgram(program);
    }

    static String GlStateManager.glGetProgramInfoLog(int program, int maxLength) {
        return GL20C.glGetProgramInfoLog(program, maxLength);
    }

    static String GlStateManager.glGetShaderInfoLog(int shader, int maxLength) {
        return GL20C.glGetShaderInfoLog(shader, maxLength);
    }

    static void GlStateManager.glDeleteShader(int shader) {
        GL20C.glDeleteShader(shader);
    }

    static void GlStateManager._glUniform1i(int location, int v0) {
        GL20C.glUniform1i(location, v0);
    }
    #endif
}
