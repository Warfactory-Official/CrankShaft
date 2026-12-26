package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.util.ShaderCompileException;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.vulkan.VK12;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compiles native vertex/fragment stages without dropping the engine's storage buffers or input attachments.
 * Native uniforms occupy the ordinary frontend bindings of set 0, which the frontend allocates and writes; engine
 * descriptors keep their sparse bindings in the pushed set 1. The owner joins compilation jobs before closing this
 * compiler or the returned source modules.
 */
public final class VkNativePipelineCompiler implements AutoCloseable {
    private static final ShaderType[] STAGES = ShaderType.values();
    public static final int ENGINE_BINDING_BASE = 64;
    public static final int ENGINE_SET = 1;
    private final GlslCompiler compiler = new GlslCompiler();
    private final GpuDevice device = RenderSystem.getDevice();

    public CompiledSources compile(RenderPipeline pipeline, ShaderSource source,
            Map<String, EngineBinding> engineBindings) {
        NativeIncludes.load();
        EnumMap<ShaderType, SpvModule> modules = new EnumMap<>(ShaderType.class);
        try {
            for (ShaderType stage : STAGES) {
                var id = pipeline.getShaders().get(stage);
                if (id == null) continue;
                ByteBuffer spv = compiler.compileToSpv(id.toString(), source.getShader(id, stage), stage,
                        pipeline.getShaderDefines(), source, device.getDeviceInfo());
                SpvModule module;
                try {
                    module = device.createSpvModule(id.toString(), spv, stage, "main");
                } catch (ShaderCompileException | RuntimeException | Error failure) {
                    MemoryUtil.memFree(spv);
                    throw failure;
                }
                modules.put(stage, module);
            }
            var nativeDeclarations = new HashMap<String, BindGroupLayout.UniformDescription>();
            for (var uniform : BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts())) {
                nativeDeclarations.put(uniform.name(), uniform);
            }
            DescriptorState state = new DescriptorState(nativeDeclarations, engineBindings);
            for (var shader : modules.entrySet()) state.remap(shader.getValue(), stageFlags(shader.getKey()));

            List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers = new ArrayList<>();
            List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes = new ArrayList<>();
            SpvModule vertex = modules.get(ShaderType.VERTEX);
            if (vertex != null) vertexInputs(pipeline, vertex, vertexBuffers, attributes);
            SpvModule fragment = modules.get(ShaderType.FRAGMENT);
            if (vertex != null && fragment != null) validateInterfaces(vertex, fragment);

            for (SpvModule module : modules.values()) {
                var pushes = module.reflect().pushConstants();
                if (pushes.size() > 1) throw unsupported("Multiple native push-constant blocks", pipeline);
                if (!pushes.isEmpty() && pushes.getFirst().size() > pipeline.pushConstantSize()) {
                    throw unsupported("Native push-constant block exceeds its declared payload", pipeline);
                }
            }
            return new CompiledSources(Map.copyOf(modules), List.copyOf(vertexBuffers), List.copyOf(attributes),
                    Object2IntMaps.unmodifiable(state.nativeIndices), List.copyOf(state.nativeUniforms),
                    List.copyOf(state.bindings.values()), List.copyOf(state.engineBindings.values()),
                    List.copyOf(state.engineResources.values()), pipeline.pushConstantSize());
        } catch (ShaderCompileException failure) {
            modules.values().forEach(SpvModule::close);
            throw new BackendUnavailableException("Could not compile native Vulkan producer " + pipeline, failure);
        } catch (RuntimeException | Error failure) {
            modules.values().forEach(SpvModule::close);
            throw failure;
        }
    }

    private static BackendUnavailableException unsupported(String message, RenderPipeline pipeline) {
        return new BackendUnavailableException(message + ": " + pipeline);
    }

    private static int stageFlags(ShaderType stage) {
        return stage == ShaderType.VERTEX ? VK12.VK_SHADER_STAGE_VERTEX_BIT : VK12.VK_SHADER_STAGE_FRAGMENT_BIT;
    }

    private static void vertexInputs(RenderPipeline pipeline, SpvModule vertex,
                                     List<CompiledRenderPipeline.CreateInfo.VertexBuffer> buffers,
                                     List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes)
            throws ShaderCompileException {
        Map<String, SpvModule.Reflection.InterfaceVariable> inputs = new HashMap<>();
        for (var input : vertex.reflect().inputs()) inputs.put(input.name(), input);
        Map<Integer, GpuFormat> formats = new HashMap<>();
        String previousName = null;
        int previousLocation = -1;
        List<VertexFormat> vertexFormats = pipeline.getVertexFormatBindings();
        for (int slot = 0; slot < vertexFormats.size(); slot++) {
            VertexFormat format = vertexFormats.get(slot);
            if (format == null) continue;
            buffers.add(new CompiledRenderPipeline.CreateInfo.VertexBuffer(slot, format.getVertexSize(),
                    format.getStepRate()));
            for (var element : format.getElements()) {
                var input = inputs.get(element.name());
                if (input == null) continue;
                int location = element.name().equals(previousName) ? previousLocation + 1 : input.location();
                attributes.add(new CompiledRenderPipeline.CreateInfo.AttribBinding(slot, location, element.offset(),
                        element.format()));
                formats.put(location, element.format());
                previousName = element.name();
                previousLocation = location;
            }
        }
        for (var input : inputs.values()) {
            if (input.decoration(Spv.SpvDecorationComponent) != 0) {
                throw unsupported("Component-qualified native vertex input", pipeline);
            }
            GpuFormat format = formats.get(input.location());
            if (format == null) {
                throw unsupported("Native vertex input has no matching format: " + input.name(), pipeline);
            }
            int expectedBase = switch (format.componentType()) {
                case UNORM_8, SNORM_8, UNORM_16, SNORM_16, FLOAT_16, FLOAT_32 -> Spvc.SPVC_BASETYPE_FP32;
                case UINT_8, UINT_16, UINT_32 -> Spvc.SPVC_BASETYPE_UINT32;
                case SINT_8, SINT_16, SINT_32 -> Spvc.SPVC_BASETYPE_INT32;
                default -> throw unsupported("Unsupported native vertex format: " + format, pipeline);
            };
            if (input.type().baseType() != expectedBase || input.type().vectorSize() > format.componentCount()) {
                throw unsupported("Native vertex format does not match shader input: " + input.name(), pipeline);
            }
        }
    }

    private static void validateInterfaces(SpvModule vertex, SpvModule fragment) throws ShaderCompileException {
        var outputs = interfaceSlots(vertex.reflect().outputs());
        for (var input : interfaceSlots(fragment.reflect().inputs()).entrySet()) {
            if (!input.getValue().equals(outputs.get(input.getKey()))) {
                throw new BackendUnavailableException("Native Vulkan stage interface mismatch at location "
                        + input.getKey());
            }
        }
    }

    private static Map<Integer, InterfaceSlot> interfaceSlots(List<SpvModule.Reflection.InterfaceVariable> variables) {
        Map<Integer, InterfaceSlot> slots = new HashMap<>();
        for (var variable : variables) {
            if (variable.decoration(Spv.SpvDecorationComponent) != 0) {
                throw new BackendUnavailableException("Component-qualified native stage interface: " + variable.name());
            }
            var type = variable.type();
            if (type.baseType() == Spvc.SPVC_BASETYPE_INT64 || type.baseType() == Spvc.SPVC_BASETYPE_UINT64
                    || type.baseType() == Spvc.SPVC_BASETYPE_FP64 || type.baseType() == Spvc.SPVC_BASETYPE_STRUCT) {
                throw new BackendUnavailableException("Unsupported native stage interface type: " + variable.name());
            }
            int count = 1;
            for (int i = 0; i < type.arrayDimensions(); i++) count = Math.multiplyExact(count, type.arrayLength(i));
            var slot = new InterfaceSlot(type.baseType(), type.vectorSize(),
                    variable.hasDecoration(Spv.SpvDecorationFlat));
            for (int i = 0; i < count; i++) slots.put(variable.location() + i, slot);
        }
        return slots;
    }

    private record InterfaceSlot(int baseType, int components, boolean flat) {
    }

    private static final class DescriptorState {
        private final Map<String, BindGroupLayout.UniformDescription> declarations;
        private final Map<String, EngineBinding> requestedEngineBindings;
        private final Object2IntOpenHashMap<String> nativeIndices = new Object2IntOpenHashMap<>();
        private final List<CompiledRenderPipeline.CreateInfo.Uniform> nativeUniforms = new ArrayList<>();
        private final Map<String, DescriptorShape> shapes = new HashMap<>();
        private final TreeMap<Integer, VkDescriptorLayout.Binding> bindings = new TreeMap<>();
        private final TreeMap<Integer, VkDescriptorLayout.Binding> engineBindings = new TreeMap<>();
        private final TreeMap<Integer, EngineResource> engineResources = new TreeMap<>();

        private DescriptorState(Map<String, BindGroupLayout.UniformDescription> declarations,
                                Map<String, EngineBinding> engineBindings) {
            this.declarations = declarations;
            requestedEngineBindings = Map.copyOf(engineBindings);
            nativeIndices.defaultReturnValue(-1);
        }

        private void remap(SpvModule module, int stage) throws ShaderCompileException {
            for (var descriptor : module.reflect().descriptors()) {
                String name = descriptor.name();
                if (descriptor.type().arrayDimensions() != 0) {
                    throw new BackendUnavailableException("Native descriptor arrays are not supported: " + name);
                }
                int resourceType = descriptor.resourceType();
                int dimension = descriptor.type().dimensions();
                int descriptorType = descriptorType(resourceType, dimension);
                var shape = new DescriptorShape(descriptorType, dimension);
                DescriptorShape oldShape = shapes.putIfAbsent(name, shape);
                if (oldShape != null && !oldShape.equals(shape)) {
                    throw new BackendUnavailableException("Native descriptor differs between stages: " + name);
                }
                EngineBinding requested = requestedEngineBindings.get(name);
                int inputIndex = resourceType == Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT
                        ? descriptor.inputAttachmentIndex() : -1;
                int binding;
                TreeMap<Integer, VkDescriptorLayout.Binding> set;
                if (requested != null) {
                    if (requested.descriptorType != descriptorType) {
                        throw new BackendUnavailableException("Engine descriptor type mismatch: " + name);
                    }
                    binding = requested.binding;
                    set = engineBindings;
                    var previous = engineResources.get(binding);
                    if (previous != null && !previous.name.equals(name)) {
                        throw new BackendUnavailableException("Engine descriptor binding collision: " + binding);
                    }
                    engineResources.put(binding, new EngineResource(name, binding, descriptorType, inputIndex,
                            stage | (previous == null ? 0 : previous.stageFlags)));
                } else {
                    var declaration = declarations.get(name);
                    if (declaration == null) {
                        throw new BackendUnavailableException("Undeclared native Vulkan descriptor: " + name);
                    }
                    int expected = switch (declaration.type()) {
                        case UNIFORM_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                        case COMBINED_IMAGE_SAMPLER -> VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                        case TEXEL_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                        case INPUT_ATTACHMENT -> VK12.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
                    };
                    if (descriptorType != expected) {
                        throw new BackendUnavailableException("Native Vulkan descriptor type mismatch: " + name);
                    }
                    set = bindings;
                    binding = nativeIndices.getInt(name);
                    if (binding < 0) {
                        binding = nativeUniforms.size();
                        nativeIndices.put(name, binding);
                        // Vanilla's reflection reports 0 for undecorated descriptors.
                        nativeUniforms.add(new CompiledRenderPipeline.CreateInfo.Uniform(name,
                                declaration.type() == UniformType.INPUT_ATTACHMENT ? inputIndex : 0, binding,
                                declaration.type(), declaration.gpuFormat()));
                    }
                }
                var previous = set.get(binding);
                if (previous != null && previous.type() != descriptorType) {
                    throw new BackendUnavailableException("Native Vulkan descriptor binding collision: " + binding);
                }
                set.put(binding, new VkDescriptorLayout.Binding(binding, descriptorType,
                        stage | (previous == null ? 0 : previous.stageFlags())));
                descriptor.binding(binding);
                descriptor.descriptorSetIndex(set == engineBindings ? ENGINE_SET : 0);
            }
        }
    }

    private record DescriptorShape(int type, int dimension) {
    }

    private static int descriptorType(int resourceType, int dimension) {
        return switch (resourceType) {
            case Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
            case Spvc.SPVC_RESOURCE_TYPE_STORAGE_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            case Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT -> VK12.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
            case Spvc.SPVC_RESOURCE_TYPE_STORAGE_IMAGE -> dimension == Spv.SpvDimBuffer
                    ? VK12.VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER : VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
            case Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE -> dimension == Spv.SpvDimBuffer
                    ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            case Spvc.SPVC_RESOURCE_TYPE_SEPARATE_IMAGE -> VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
            case Spvc.SPVC_RESOURCE_TYPE_SEPARATE_SAMPLERS -> VK12.VK_DESCRIPTOR_TYPE_SAMPLER;
            default -> throw new IllegalArgumentException("Unsupported native SPIR-V resource type " + resourceType);
        };
    }

    @Override
    public void close() {
        compiler.close();
    }

    public record EngineBinding(int binding, int descriptorType) {
        public EngineBinding {
            if (binding < ENGINE_BINDING_BASE) {
                throw new IllegalArgumentException("Engine descriptor binding must be at least " + ENGINE_BINDING_BASE);
            }
        }
    }

    public record EngineResource(String name, int binding, int descriptorType, int inputAttachmentIndex,
            int stageFlags) {
    }

    /**
     * {@code descriptorBindings}: set 0; {@code engineDescriptorBindings}: set {@link #ENGINE_SET}.
     */
    public record CompiledSources(Map<ShaderType, SpvModule> shaders,
                                   List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers,
                                   List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes,
                                   Object2IntMap<String> nativeUniformIndices,
                                   List<CompiledRenderPipeline.CreateInfo.Uniform> nativeUniforms,
                                   List<VkDescriptorLayout.Binding> descriptorBindings,
                                   List<VkDescriptorLayout.Binding> engineDescriptorBindings,
                                   List<EngineResource> engineResources, int pushConstantSize)
            implements AutoCloseable {
        @Override
        public void close() {
            shaders.values().forEach(SpvModule::close);
        }
    }
}
