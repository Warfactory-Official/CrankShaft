package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.Binding;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether the programs of a tier still fit the device with the compute heap. One registered type reading structs puts
 * it into every merged program, so a tier it does not fit leaves such types out of its programs and has no compute.
 */
public final class HeapSupport {
    // Storage blocks per stage of the largest program, the heap included. GL drivers count declared blocks, used or not.
    // Instances, visible indices, draw commands, matrices.
    private static final int VERTEX = 5;
    // Page descriptors, instances, visible indices, models, matrices, visibility words.
    private static final int CULL = 7;
    // Light lookup and sections, texture handles, an insert producer's heads, nodes and counter. No heap.
    private static final int FRAGMENT = 6;
    // The vertex stage's, mesh vertices and indices; the task stage also has the meshlet bounds.
    private static final int MESH = 7;
    private static final int TASK = 8;

    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    public static final boolean GL_INDIRECT = GlCompat.SUPPORTS_INDIRECT
            && fits("flywheel:indirect", glLimit(VERTEX, 0, 0, VERTEX + FRAGMENT));
    public static final boolean GL_MESH = GL_INDIRECT && GlCompat.SUPPORTS_TERRAIN_MESH
            && fits("flywheel:gl_mesh_shader", glLimit(VERTEX, TASK, MESH, TASK + MESH + FRAGMENT));

    private HeapSupport() {
    }

    /**
     * Whether {@code limit} is null; reports each other one once.
     */
    public static boolean fits(String tier, @Nullable String limit) {
        if (limit == null) return true;
        if (REPORTED.add(tier + limit)) {
            FlwPrograms.LOGGER.warn("{} runs without GPU compute, whose memory its programs cannot hold: {}", tier,
                    limit);
        }
        return false;
    }

    /**
     * The first limit on storage blocks that programs with the heap exceed, or null: {@code vertex} in the vertex
     * stage, {@code combined} over all stages of its program, and a cull like the engine's.
     */
    public static @Nullable String limit(int vertex, int combined) {
        if (!VkContext.isVulkanHost()) return glLimit(vertex, 0, 0, combined);
        String limit = VkCaps.limit("Vertex storage blocks", vertex, VkCaps.MAX_PER_STAGE_DESCRIPTOR_STORAGE_BUFFERS);
        if (limit == null) {
            limit = VkCaps.limit("Compute storage blocks", CULL, VkCaps.MAX_PER_STAGE_DESCRIPTOR_STORAGE_BUFFERS);
        }
        return limit != null ? limit
                : VkCaps.limit("Combined storage blocks", combined, VkCaps.maxLayoutStorageBuffers());
    }

    private static @Nullable String glLimit(int vertex, int task, int mesh, int combined) {
        String limit = VkCaps.limit("Vertex storage blocks", vertex, GlCompat.MAX_VERTEX_SHADER_STORAGE_BLOCKS);
        if (limit == null) {
            limit = VkCaps.limit("Compute storage blocks", CULL, GlCompat.MAX_COMPUTE_SHADER_STORAGE_BLOCKS);
        }
        if (limit == null) limit = VkCaps.limit("Task storage blocks", task, GlCompat.MAX_TASK_SHADER_STORAGE_BLOCKS);
        if (limit == null) limit = VkCaps.limit("Mesh storage blocks", mesh, GlCompat.MAX_MESH_SHADER_STORAGE_BLOCKS);
        return limit != null ? limit
                : VkCaps.limit("Combined storage blocks", combined, GlCompat.MAX_COMBINED_SHADER_STORAGE_BLOCKS);
    }

    /**
     * The limit a layout exceeds only with {@code heap}, or null. A layout the device cannot hold anyway costs its
     * feature with or without it.
     */
    static @Nullable String addedLimit(List<Binding> layout, Binding heap, int pushConstantSize,
                                       int pushConstantStages, boolean bindlessTextures) {
        if (VkDescriptorLayout.limit(layout, pushConstantSize, pushConstantStages, bindlessTextures) != null) return null;
        var extended = new ArrayList<>(layout);
        extended.add(heap);
        return VkDescriptorLayout.limit(extended, pushConstantSize, pushConstantStages, bindlessTextures);
    }

    /**
     * The types an engine draws: those reading structs only with compute.
     */
    public static List<InstanceType<?>> drawn(List<InstanceType<?>> types, boolean compute) {
        return compute ? types : types.stream().filter(type -> type.structs().isEmpty()).toList();
    }
}
