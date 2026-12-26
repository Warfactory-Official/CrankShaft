package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.gl.GlBindlessTable;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import net.irisshaders.iris.vulkan.VulkanPackResources;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import net.minecraft.client.renderer.texture.TextureManager;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Merged-texture guest batches: albedo from the GL handle table or flywheel's Vulkan descriptor table
 * (set {@link #SET}), indexed by the draw command's slot.
 */
public final class GuestBindless {
    private static final PatchShaderType[] GRAPHICS_STAGES = {
            PatchShaderType.VERTEX, PatchShaderType.GEOMETRY, PatchShaderType.FRAGMENT
    };
    /**
     * After Iris's frame heap and per-draw descriptor sets.
     */
    public static final int SET = 2;
    /**
     * 26.4: guest programs' engine storage blocks ({@link dev.engine_room.flywheel.iris.GuestProgramSamplers}), pushed
     * per bind after the table: Iris allocates its per-draw set from Minecraft's pool, which holds no storage buffers.
     */
    public static final int STORAGE_SET = SET + 1;
    /**
     * Frame uniform buffers in Iris's heap set.
     */
    private static final int HEAP_UNIFORM_BUFFERS = 15;

    private GuestBindless() {
    }

    public static boolean available() {
        return available((IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable());
    }

    /**
     * {@link #available} for {@code pipeline}, which may still be under construction.
     */
    public static boolean available(IrisRenderingPipeline pipeline) {
        if (!VkContext.isVulkanHost()) return GlCompat.SUPPORTS_BINDLESS_TEXTURES;
        if (!VkCaps.BINDLESS_TEXTURES_NEGOTIATED) return false;
        return heap(pipeline).flywheel$supportsTextureTable();
    }

    private static VulkanSamplerHeap heap() {
        return heap((IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable());
    }

    private static VulkanSamplerHeap heap(IrisRenderingPipeline pipeline) {
        return ((VulkanPackResources) pipeline.getPackSamplers().getResources()).getSamplerHeap();
    }

    /**
     * Iris's heap with the table, before any program's draw descriptors.
     */
    public static boolean fits(Limits limits, VulkanHeapLayout heap) {
        return fitsDescriptors(limits, heap, 0, 0, 0, 0);
    }

    /**
     * Draw samplers count with heap + table; texel buffers count as sampled images.
     */
    private static boolean fitsDescriptors(Limits limits, VulkanHeapLayout heap, long stageSamplers, long stageImages,
                                           long setSamplers, long setImages) {
        long table = VkCaps.BINDLESS_TABLE_CAPACITY;
        long samplers = heap.samplers() + table;
        long images = heap.images() + table;
        return samplers + stageSamplers <= limits.stageSamplers() && samplers + setSamplers <= limits.setSamplers()
                && images + stageImages <= limits.stageImages() && images + setImages <= limits.setImages();
    }

    /**
     * Heap, per-draw descriptor set, table and storage set per stage, including the fragment attachments. The heap's
     * bindings reach every stage.
     */
    public static boolean fitsResources(ShaderResourceLayout program, int colorAttachments, Limits limits,
                                        VulkanHeapLayout heap) {
        long shared = heap.samplers() + heap.images() + heap.buffers() + HEAP_UNIFORM_BUFFERS
                #if MC >= 26.4
                + heap.storageImages()
                #endif
                + VkCaps.BINDLESS_TABLE_CAPACITY;
        long setSamplers = 0, setImages = 0;
        for (var descriptor : program.descriptors()) {
            if (descriptor.set() != SamplerHeapLayout.DRAW_DESCRIPTOR_SET
                    || descriptor.kind() != ShaderResourceLayout.Kind.SAMPLER) continue;
            if (!SamplerHeapLayout.Type.valueOf(descriptor.type()).texelBuffer()) setSamplers += descriptor.count();
            setImages += descriptor.count();
        }
        for (var stage : GRAPHICS_STAGES) {
            long stageSamplers = 0, stageImages = 0, stageResources = 0;
            for (var descriptor : program.descriptors()) {
                if (descriptor.set() != SamplerHeapLayout.DRAW_DESCRIPTOR_SET && descriptor.set() != STORAGE_SET
                        || !descriptor.stages().contains(stage)) continue;
                stageResources += descriptor.count();
                if (descriptor.kind() != ShaderResourceLayout.Kind.SAMPLER) continue;
                if (!SamplerHeapLayout.Type.valueOf(descriptor.type()).texelBuffer())
                    stageSamplers += descriptor.count();
                stageImages += descriptor.count();
            }
            long resources = shared + stageResources + (stage == PatchShaderType.FRAGMENT ? colorAttachments : 0);
            if (resources > limits.stageResources()
                    || !fitsDescriptors(limits, heap, stageSamplers, stageImages, setSamplers, setImages)) return false;
        }
        return true;
    }

    static boolean admits(PatchedShader shader, int colorAttachments) {
        var heap = heap();
        return fitsResources(shader.layout(), colorAttachments, heap.flywheel$textureTableLimits(), heap.layout());
    }

    /**
     * {@link #declareTable} ran on this program.
     */
    public static boolean declaresTable(ShaderResourceLayout layout) {
        for (var descriptor : layout.descriptors()) {
            if (descriptor.set() == SET && descriptor.name().equals("_flw_textures")) return true;
        }
        return false;
    }

    /**
     * Before the pipeline's creation: layouts made earlier lack the table.
     */
    static void prepareTable() {
        if (VkContext.isVulkanHost()) VkBindlessTable.setLayoutHandle();
    }

    /**
     * Vulkan, after Iris's patch.
     */
    static PatchedShader declareTable(PatchedShader shader) {
        String declaration = "layout(set = " + SET + ", binding = 0) uniform sampler2D _flw_textures["
                + VkCaps.BINDLESS_TABLE_CAPACITY + "];\n";
        Map<PatchShaderType, String> sources = new EnumMap<>(PatchShaderType.class);
        shader.sources().forEach((stage, text) -> {
            if (!text.contains("_flw_textures[")) {
                sources.put(stage, text);
                return;
            }
            var parser = GuestShaders.versionedTransformer();
            parser.setTransformation((tree, _) -> {
                GuestShaders.preamble(parser, tree,
                        compilation -> compilation.requireExtension("GL_EXT_nonuniform_qualifier"));
                tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS, declaration);
            });
            sources.put(stage, parser.transform(text));
        });
        var layout = shader.layout();
        var descriptors = new ArrayList<>(layout.descriptors());
        var geometry = sources.get(PatchShaderType.GEOMETRY);
        var stages = geometry != null && geometry.contains("_flw_textures[")
                ? Set.of(PatchShaderType.VERTEX, PatchShaderType.GEOMETRY, PatchShaderType.FRAGMENT)
                : Set.of(PatchShaderType.VERTEX, PatchShaderType.FRAGMENT);
        descriptors.add(new ShaderResourceLayout.Descriptor("_flw_textures", ShaderResourceLayout.Kind.SAMPLER,
                "SAMPLER2D", VkCaps.BINDLESS_TABLE_CAPACITY, SET, 0, null, stages));
        return new PatchedShader(sources,
                new ShaderResourceLayout(layout.uniformBufferSize(), layout.uniforms(), descriptors,
                        layout.pushUniforms()), shader.samplers(), shader.writtenAttachments());
    }

    /**
     * Device update-after-bind descriptor limits.
     */
    public record Limits(long stageSamplers, long setSamplers, long stageImages, long setImages,
                         long stageResources) {
    }

    /**
     * Iris storage-buffer mirrors of the slot tables. Render thread; once per frame, outside passes.
     */
    public static final class Tables implements AutoCloseable {
        private @Nullable GpuBuffer handles;
        private @Nullable GpuBuffer info;
        private int handlesVersion = -1;
        private int infoVersion = -1;

        private static GpuBuffer upload(@Nullable GpuBuffer buffer, String label, ByteBuffer data) {
            if (buffer == null || buffer.size() < data.remaining()) {
                if (buffer != null) Iris.getRenderBackend().retire(buffer::close);
                buffer = Iris.getRenderBackend().createStorageBuffer(label,
                        Math.max(Long.highestOneBit(data.remaining() - 1L) << 1, 1024L), null);
            }
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(0, data.remaining()), data);
            return buffer;
        }

        public void refresh(TextureManager textureManager) {
            if (VkContext.isVulkanHost()) {
                VkBindlessTable.refresh(textureManager);
            } else {
                GlBindlessTable.refresh(textureManager);
            }
            GuestTextureInfo.update(textureManager);
            int slots = GuestTextureInfo.slots();
            if (!VkContext.isVulkanHost() && (handles == null || handlesVersion != GlBindlessTable.version()
                    || handles.size() < (long) slots * Long.BYTES)) {
                ByteBuffer data = ByteBuffer.allocateDirect(slots * Long.BYTES).order(ByteOrder.nativeOrder());
                for (int slot = BindlessSlots.FIRST_MATERIAL_SLOT; slot < slots; slot++) {
                    data.putLong(slot * Long.BYTES, GlBindlessTable.handle(slot));
                }
                handles = upload(handles, "flywheel guest texture handles", data);
                handlesVersion = GlBindlessTable.version();
            }
            if (info == null || infoVersion != GuestTextureInfo.version()) {
                int ints = slots * GuestTextureInfo.SLOT_INTS;
                ByteBuffer data = ByteBuffer.allocateDirect(ints * Integer.BYTES).order(ByteOrder.nativeOrder());
                data.asIntBuffer().put(GuestTextureInfo.data(), 0, ints);
                info = upload(info, "flywheel guest texture info", data);
                infoVersion = GuestTextureInfo.version();
            }
        }

        public void buffers(Map<String, List<GpuBufferSlice>> buffers) {
            if (info != null) buffers.put("_FlwGuestTextureInfo", List.of(info.slice()));
            if (handles != null) buffers.put("_FlwTextureHandles", List.of(handles.slice()));
        }

        @Override
        public void close() {
            if (handles != null) Iris.getRenderBackend().retire(handles::close);
            if (info != null) Iris.getRenderBackend().retire(info::close);
            handles = info = null;
        }
    }
}
