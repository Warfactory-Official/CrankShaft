package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlPipelineRecompiler;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.util.ShaderCompileException;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL20C;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Native stages, written for glslang, compiled to SPIR-V. GL takes Renderpearl's own route for them: the device's
 * recompiler turns the SPIR-V back into GLSL of the engine's version, whose frontend uniforms carry the recompiler's
 * binding names and whose engine descriptors declare their raw GL bindings.
 */
public final class NativeSpirv {
    private static final Set<SpvModule> RECOMPILING = ConcurrentHashMap.newKeySet();

    private NativeSpirv() {
    }

    /**
     * The GLSL version the device's recompiler targets for {@code module}; any thread.
     */
    public static int recompiledGlslVersion(SpvModule module, int vanilla) {
        return RECOMPILING.contains(module) ? GlCompat.MAX_GLSL_VERSION.version : vanilla;
    }

    /**
     * Stages and engine descriptors of one native program; vanilla includes resolve during compilation, on any thread.
     * {@code engineBindings}: the descriptors outside the frontend's bindings, each
     * {@link VkNativePipelineCompiler#ENGINE_BINDING_BASE} above its raw GL binding.
     */
    record Source(AssembledShaderSource stages, Map<String, VkNativePipelineCompiler.EngineBinding> engineBindings)
            implements AssembledShaderSource {
        @Override
        public @Nullable String getShader(Identifier id, ShaderType type) {
            return stages.getShader(id, type);
        }

        @Override
        public @Nullable CachedIncludeSource getInclude(Identifier id) {
            return NativeIncludes.include(id);
        }
    }

    /**
     * Render thread: assembles {@code pipeline}'s stages. The returned task compiles and recompiles them on any thread
     * while {@code compiler} stays open.
     */
    static Supplier<GlStages> prepareGl(VkNativePipelineCompiler compiler, RenderPipeline pipeline, Source source) {
        Map<ShaderType, String> stages = new EnumMap<>(ShaderType.class);
        for (var shader : pipeline.getShaders().entrySet()) {
            stages.put(shader.getKey(), source.getShader(shader.getValue(), shader.getKey()));
        }
        ShaderSource assembled = new Source((_, type) -> stages.get(type), source.engineBindings());
        return () -> recompile(compiler, pipeline, assembled, source.engineBindings());
    }

    private static GlStages recompile(VkNativePipelineCompiler compiler, RenderPipeline pipeline, ShaderSource source,
                                      Map<String, VkNativePipelineCompiler.EngineBinding> engineBindings) {
        try (var compiled = compiler.compile(pipeline, source, engineBindings)) {
            var modules = compiled.shaders().values();
            for (SpvModule module : modules) {
                for (var descriptor : module.reflect().descriptors()) {
                    if (descriptor.descriptorSetIndex() == VkNativePipelineCompiler.ENGINE_SET) {
                        descriptor.binding(descriptor.binding() - VkNativePipelineCompiler.ENGINE_BINDING_BASE);
                    }
                }
            }
            var createInfo = new CompiledRenderPipeline.CreateInfo(pipeline.getLocation().toString(),
                    List.copyOf(modules), compiled.vertexBuffers(), compiled.attributes(),
                    compiled.nativeUniforms(), compiled.pushConstantSize(), pipeline.getDepthStencilState(),
                    pipeline.getPolygonMode(), pipeline.isCull(), pipeline.getColorTargetStates(),
                    pipeline.getPrimitiveTopology(), null);
            var recompiler = ((GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend).recompiler;
            Map<SpvModule, String> decompiled;
            RECOMPILING.addAll(modules);
            try {
                decompiled = recompiler.decompileShaders(createInfo);
            } finally {
                RECOMPILING.removeAll(modules);
            }
            // The recompiler logged the cause.
            if (decompiled == null) {
                throw new BackendUnavailableException("Could not recompile native GL program " + pipeline);
            }
            int count = pipeline.getShaders().size();
            int[] types = new int[count];
            String[] sources = new String[count];
            int index = 0;
            for (var shader : pipeline.getShaders().entrySet()) {
                types[index] = shader.getKey() == ShaderType.VERTEX ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER;
                sources[index++] = decompiled.get(compiled.shaders().get(shader.getKey()));
            }
            return new GlStages(types, sources, compiled.vertexBuffers(), compiled.attributes(),
                    compiled.nativeUniforms());
        } catch (ShaderCompileException failure) {
            throw new BackendUnavailableException("Could not reflect native GL program " + pipeline, failure);
        }
    }

    /**
     * Recompiled GL stages in {@code pipeline.getShaders()} order, their reflected vertex inputs and frontend uniforms.
     */
    record GlStages(int[] types, String[] sources,
                    List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers,
                    List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes,
                    List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms) {
        /**
         * The recompiled program's name for a frontend uniform.
         */
        static String uniformName(CompiledRenderPipeline.CreateInfo.Uniform uniform) {
            return String.format(Locale.ROOT, GlPipelineRecompiler.UNIFORM_FORMAT_STRING, 0, uniform.binding());
        }
    }
}
