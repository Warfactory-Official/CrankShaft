package dev.engine_room.flywheel.impl.compat;

import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.system.MemoryStack;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Exact native water stages, asynchronously specialized for the selected OIT graph and owned with the host program.
 */
public final class NativeWaterShaders implements AutoCloseable {
    private static final OitMode[] WAVELET = {
            OitMode.DEPTH_RANGE, OitMode.GENERATE_COEFFICIENTS, OitMode.EVALUATE
    };
    private final String label;
    private final int nativeProgram;
    private final String vertex;
    private final String fragment;
    private final String output;
    private final String[] attributes;
    private final Map<OitMode, AsyncGlProgram> wavelet = new EnumMap<>(OitMode.class);
    private final Map<OitInsertMode, AsyncGlProgram> insert = new EnumMap<>(OitInsertMode.class);
    private boolean closed;
    private @Nullable ShaderSources sources;

    public NativeWaterShaders(String label, int nativeProgram, String vertex, String fragment, String output) {
        this.label = label;
        this.nativeProgram = nativeProgram;
        this.vertex = vertex;
        this.fragment = fragment;
        this.output = output;
        attributes = attributes(nativeProgram);
    }

    public boolean ready() {
        if (closed) return false;
        if (sources != FlwPrograms.SOURCES) {
            closePrograms();
            sources = FlwPrograms.SOURCES;
        }
        OitInsertMode selected = OitConfig.resolveInsertMode();
        if (selected != null) return insert.computeIfAbsent(selected, mode -> build(null, mode)).get() != null;
        boolean ready = true;
        for (OitMode mode : WAVELET) {
            ready &= wavelet.computeIfAbsent(mode, stage -> build(stage, null)).get() != null;
        }
        return ready;
    }

    public GlProgram program(RawOitPass pass) {
        var program = pass.insert() != null ? insert.get(pass.insert()) : wavelet.get(pass.wavelet());
        return Objects.requireNonNull(program.get());
    }

    private AsyncGlProgram build(@Nullable OitMode waveletMode, @Nullable OitInsertMode insertMode) {
        var vert = FarLayerProducerShaders.nativeVertex(label, vertex, ShaderAssembly.NO_EXTRA);
        var window = new FarLayerProducerShaders.Output(insertMode, false);
        var frag = FarLayerProducerShaders.nativeFragment(label, fragment, output, window, window.stage(waveletMode),
                ShaderAssembly.NO_EXTRA);
        return AsyncGlProgram.graphics(label + "/" + (insertMode != null ? insertMode : waveletMode), vert, frag,
                attributes, program -> bindings(program.handle()));
    }

    // Copies the native sampler units and uniform-block bindings into a published specialization.
    private void bindings(int program) {
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            int count = GL20C.glGetProgrami(nativeProgram, GL20C.GL_ACTIVE_UNIFORMS);
            for (int i = 0; i < count; i++) {
                String name = GL20C.glGetActiveUniform(nativeProgram, i, size, type);
                int from = GL20C.glGetUniformLocation(nativeProgram, name);
                if (from < 0) continue;
                int to = GL20C.glGetUniformLocation(program, name);
                if (type.get(0) == GL20C.GL_SAMPLER_2D && to >= 0) {
                    GL41C.glProgramUniform1i(program, to, GL20C.glGetUniformi(nativeProgram, from));
                }
            }
        }
        int blocks = GL20C.glGetProgrami(nativeProgram, GL31C.GL_ACTIVE_UNIFORM_BLOCKS);
        for (int i = 0; i < blocks; i++) {
            String name = GL31C.glGetActiveUniformBlockName(nativeProgram, i);
            int to = GL31C.glGetUniformBlockIndex(program, name);
            if (to != GL31C.GL_INVALID_INDEX) {
                GL31C.glUniformBlockBinding(program, to,
                        GL31C.glGetActiveUniformBlocki(nativeProgram, i, GL31C.GL_UNIFORM_BLOCK_BINDING));
            }
        }
    }

    private static String[] attributes(int program) {
        var locations = new HashMap<Integer, String>();
        int maxLocation = -1;
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            int count = GL20C.glGetProgrami(program, GL20C.GL_ACTIVE_ATTRIBUTES);
            for (int i = 0; i < count; i++) {
                String name = GL20C.glGetActiveAttrib(program, i, size, type);
                int location = GL20C.glGetAttribLocation(program, name);
                locations.put(location, name);
                maxLocation = Math.max(maxLocation, location);
            }
        }
        var result = new String[Math.max(maxLocation + 1, 0)];
        locations.forEach((location, name) -> {
            if (location >= 0) result[location] = name;
        });
        return result;
    }

    @Override
    public void close() {
        closed = true;
        closePrograms();
    }

    private void closePrograms() {
        wavelet.values().forEach(AsyncGlProgram::close);
        insert.values().forEach(AsyncGlProgram::close);
        wavelet.clear();
        insert.clear();
    }
}
