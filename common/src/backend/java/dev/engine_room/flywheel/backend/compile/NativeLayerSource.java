package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#if MC >= 26.3
import com.mojang.renderpearl.api.pipeline.ShaderType;
#endif
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VK10;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A LoD host's native translucent pipeline, rebuilt on Vulkan for {@code NativeWaterLayer}: its stages as the host
 * ships them, the vertex input of its first buffer, its uniform blocks and samplers by name, its depth and blend state
 * and culling. Retired with the host's pipeline. Built on the render thread.
 *
 * @param bindings set-0 binding of each native uniform block and sampler
 */
public record NativeLayerSource(String label, String vertex, String fragment, ShaderDefines defines,
                                VkGraphicsPipeline.VertexLayout vertexInput, Map<String, Integer> bindings,
                                int depthCompareOp, boolean depthWrite, int cullMode, VkGraphicsPipeline.Blend blend) {
    private static final Pattern VERTEX_INPUT = Pattern.compile(
            "layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*in\\s+\\w+\\s+(\\w+)\\s*;");
    private static final Pattern RESOURCE = Pattern.compile(
            "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(?:(\\w+)\\s*\\{|[iu]?sampler\\w*\\s+(\\w+)\\s*;)");

    public NativeLayerSource {
        bindings = Map.copyOf(bindings);
    }

    public static NativeLayerSource of(String label, RenderPipeline pipeline) {
        #if MC >= 26.3
        String vertex = read(pipeline.getShaders().get(ShaderType.VERTEX), ".vsh");
        String fragment = read(pipeline.getShaders().get(ShaderType.FRAGMENT), ".fsh");
        #else
        String vertex = read(pipeline.getVertexShader(), ".vsh");
        String fragment = read(pipeline.getFragmentShader(), ".fsh");
        #endif
        var format = Objects.requireNonNull(pipeline.getVertexFormatBinding(0), label + " has no vertex buffer");
        Map<String, Integer> inputs = new HashMap<>();
        for (Matcher input = VERTEX_INPUT.matcher(vertex); input.find(); ) {
            inputs.put(input.group(2), Integer.parseInt(input.group(1)));
        }
        List<VertexFormatElement> read = new ArrayList<>();
        for (var element : format.getElements()) {
            if (inputs.containsKey(element.name())) read.add(element);
        }
        int[] locations = new int[read.size()];
        int[] formats = new int[read.size()];
        int[] offsets = new int[read.size()];
        for (int i = 0; i < read.size(); i++) {
            locations[i] = inputs.get(read.get(i).name());
            formats[i] = VulkanConst.toVk(read.get(i).format());
            offsets[i] = read.get(i).offset();
        }
        Map<String, Integer> bindings = new LinkedHashMap<>();
        addBindings(bindings, vertex);
        addBindings(bindings, fragment);
        var depth = Objects.requireNonNull(pipeline.getDepthStencilState(), label + " has no depth test");
        return new NativeLayerSource(label, vertex, fragment, pipeline.getShaderDefines(),
                new VkGraphicsPipeline.VertexLayout(format.getVertexSize(), locations, formats, offsets), bindings,
                VulkanConst.toVk(depth.depthTest()), depth.writeDepth(),
                pipeline.isCull() ? VK10.VK_CULL_MODE_BACK_BIT : VK10.VK_CULL_MODE_NONE,
                #if MC >= 26.3
                blend(pipeline.getColorTargetStates().getFirst()));
                #else
                blend(pipeline.getColorTargetState()));
                #endif
    }

    private static void addBindings(Map<String, Integer> bindings, String stage) {
        for (Matcher resource = RESOURCE.matcher(stage); resource.find(); ) {
            String name = resource.group(1) != null ? resource.group(1) : resource.group(2);
            bindings.putIfAbsent(name, bindings.size());
        }
    }

    private static VkGraphicsPipeline.Blend blend(ColorTargetState state) {
        int mask = VulkanConst.toVk(state);
        return state.blendFunction().map(function -> new VkGraphicsPipeline.Blend(true,
                VulkanConst.toVk(function.color().sourceFactor()), VulkanConst.toVk(function.color().destFactor()),
                VulkanConst.toVk(function.color().op()), VulkanConst.toVk(function.alpha().sourceFactor()),
                VulkanConst.toVk(function.alpha().destFactor()), VulkanConst.toVk(function.alpha().op()), mask))
                    .orElseGet(() -> new VkGraphicsPipeline.Blend(false, 0, 0, 0, 0, 0, 0, mask));
    }

    private static String read(Identifier id, String extension) {
        try (var stream = Minecraft.getInstance().getResourceManager()
                                   .getResource(id.withPath(path -> "shaders/" + path + extension)).orElseThrow()
                                   .open()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not read native shader " + id, failure);
        }
    }

    /**
     * The native stages' defines, as the host compiles them.
     */
    void define(Compilation compilation) {
        defines.values().forEach(compilation::define);
        defines.flags().forEach(compilation::define);
    }
}
