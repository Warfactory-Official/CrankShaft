package dev.engine_room.flywheel.backend.gl.shader;

import dev.engine_room.flywheel.backend.gl.GlObject;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import dev.engine_room.flywheel.backend.gl.GlTextureUnit;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL31.*;

public class GlProgram extends GlObject {
    private static final Logger LOGGER = LogManager.getLogger(GlProgram.class);

    private final Object2IntMap<String> uniformLocationCache = new Object2IntOpenHashMap<>();

    public GlProgram(int handle) {
        handle(handle);
    }

    public static void unbind() {
        GlStateTracker.useProgram(0);
    }

    public void bind() {
        GlStateTracker.useProgram(handle());
    }

    public void setFloat(String glslName, float value) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform1f(uniform, value);
    }

    public void setVec2(String glslName, float x, float y) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform2f(uniform, x, y);
    }

    public void setVec3(String glslName, float x, float y, float z) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform3f(uniform, x, y, z);
    }

    public void setVec4(String glslName, float x, float y, float z, float w) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform4f(uniform, x, y, z, w);
    }

    public void setMat4(String glslName, Matrix4fc matrix) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        try (var stack = MemoryStack.stackPush()) {
            long values = stack.nmalloc(Float.BYTES, 16 * Float.BYTES);
            matrix.getToAddress(values);
            GL20C.nglUniformMatrix4fv(uniform, 1, false, values);
        }
    }

    public void setMat3(String glslName, Matrix3fc matrix) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        try (var stack = MemoryStack.stackPush()) {
            long values = stack.nmalloc(Float.BYTES, 9 * Float.BYTES);
            matrix.getToAddress(values);
            GL20C.nglUniformMatrix3fv(uniform, 1, false, values);
        }
    }

    public void setBool(String glslName, boolean bool) {
        setInt(glslName, bool ? 1 : 0);
    }

    public void setUInt(String glslName, int value) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform1ui(uniform, value);
    }

    public void setUVec2(String name, int x, int y) {
        int uniform = getUniformLocation(name);

        if (uniform < 0) {
            return;
        }

        glUniform2ui(uniform, x, y);
    }

    public void setInt(String glslName, int value) {
        int uniform = getUniformLocation(glslName);

        if (uniform < 0) {
            return;
        }

        glUniform1i(uniform, value);
    }

    public int getUniformLocation(String uniform) {
        return uniformLocationCache.computeIfAbsent(uniform, _ -> {
            int index = glGetUniformLocation(this.handle(), uniform);

            if (index < 0) {
                LOGGER.debug("No active uniform '{}' exists. Could be unused.", uniform);
            }
            return index;
        });
    }

    public void setSamplerBinding(String name, GlTextureUnit binding) {
        setSamplerBinding(name, binding.number);
    }

    public void setSamplerBinding(String name, int binding) {
        int samplerUniform = getUniformLocation(name);

        if (samplerUniform >= 0) {
            glUniform1i(samplerUniform, binding);
        }
    }

    public void setUniformBlockBinding(String name, int binding) {
        int index = glGetUniformBlockIndex(handle(), name);

        if (index == GL_INVALID_INDEX) {
            LOGGER.debug("No active uniform block '{}' exists. Could be unused.", name);
            return;
        }

        glUniformBlockBinding(handle(), index, binding);
    }

    public void bindAttribLocation(String attribute, int binding) {
        glBindAttribLocation(handle(), binding, attribute);
    }

    @Override
    protected void deleteInternal(int handle) {
        glDeleteProgram(handle);
    }
}
