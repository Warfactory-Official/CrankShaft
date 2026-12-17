package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.RenderPassUniforms;
import dev.engine_room.flywheel.backend.engine.far.FarStaticDraw;
import dev.engine_room.flywheel.backend.engine.far.FarStaticMeshes;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.IndirectCommands;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.shaderpack.properties.PackShadowDirectives;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3i;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Frozen block-entity casters compacted against Iris's light frustum and drawn through the pack's shadow program,
 * independently of the main-view host. Render thread.
 */
final class FarStaticShadows implements AutoCloseable {
    private static final Identifier RESET = ResourceUtil.rl("iris/far_static_shadow_reset.comp");
    private static final Identifier CULL = ResourceUtil.rl("iris/far_static_shadow_cull.comp");
    private static final Set<String> STORAGE = Set.of("_FlwStaticShadowTemplates", "_FlwStaticShadowGroups",
            "_FlwStaticShadowCommands", "_FlwStaticShadowInputs", "_FlwStaticInstances", "_FlwStaticMapping");
    private final Int2ObjectOpenHashMap<IntOpenHashSet> members = new Int2ObjectOpenHashMap<>();
    private final List<FarStaticMeshes.Template> templates = new ArrayList<>();
    private final FarStaticMeshes.Listener listener = this::changed;
    private final ByteBuffer frustum = ByteBuffer.allocateDirect(ShadowFrustumBlock.SIZE).order(ByteOrder.nativeOrder());
    private final ByteBuffer counts = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder());
    private final Map<String, List<GpuBufferSlice>> computeBuffers = new HashMap<>();
    private @Nullable FarStaticMeshes meshes;
    private @Nullable GpuBuffer inputs;
    private @Nullable GpuBuffer groups;
    private @Nullable GpuBuffer mapping;
    private @Nullable GpuBuffer commands;
    private int inputCount;
    private boolean dirty;

    /**
     * Warm-up: the kernels and every caster material's shadow program.
     */
    static void warm(List<Material> materials) {
        GuestPipelines.compute(RESET, null, STORAGE);
        GuestPipelines.compute(CULL, null, STORAGE);
        for (var material : materials) {
            if (casts(material)) GuestPipelines.warmStaticShadow(material);
        }
    }

    private static boolean casts(Material material) {
        var transparency = material.transparency();
        return material.writeMask().depth() && !GuestDrawManager.emissive(material)
                && transparency != Transparency.ADDITIVE && transparency != Transparency.LIGHTNING
                && transparency != Transparency.ORDER_INDEPENDENT_ADDITIVE;
    }

    /**
     * Within Iris's opaque shadow pass, after the guests; {@code view} is origin-relative, {@code buffers} the guests'
     * frame blocks.
     */
    void draw(Map<String, List<GpuBufferSlice>> buffers, RenderPassUniforms uniforms, Vec3i origin, Vec3 camera,
              PackShadowDirectives directives) {
        var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        var far = manager == null ? null : manager.farVisuals();
        var source = far == null ? null : far.staticMeshes();
        if (source == null || source.size() == 0) return;
        // The far device's staged writes land first, and its later work waits for these reads.
        try (var _ = source.gpu().hostScope()) {
            draw(source, buffers, uniforms, origin, camera, directives);
        }
    }

    private void draw(FarStaticMeshes source, Map<String, List<GpuBufferSlice>> buffers, RenderPassUniforms uniforms,
                      Vec3i origin, Vec3 camera, PackShadowDirectives directives) {
        attach(source);
        upload();
        if (inputCount == 0) return;
        double distance = directives.getDistanceRenderMul() < 0 ? ShadowRenderingState.getRenderDistance() * 16.0
                : directives.getDistance() * directives.getDistanceRenderMul();
        if (!ShadowFrustumBlock.write(MemoryUtil.memAddress(frustum), origin, camera, distance)) return;
        cull(origin);
        buffers.put("_FlwStaticInstances", List.of(source.instanceBuffer().slice()));
        buffers.put("_FlwStaticMapping", List.of(mapping.slice()));
        // Never read: every compacted mapping carries the no-clip bit.
        buffers.put("_FlwStaticClips", List.of(mapping.slice()));
        IrisRenderPass pass = null;
        GuestPipelines.Program active = null;
        try {
            for (int index = 0; index < templates.size(); index++) {
                var material = templates.get(index).material();
                var program = GuestPipelines.staticShadow(material);
                if (program == null) continue;
                if (program != active) {
                    if (pass != null) pass.close();
                    pass = program.open();
                    active = program;
                    pass.setVertexBuffer(0, source.vertexBuffer().slice());
                    pass.setIndexBuffer(source.indexBuffer(), IndexType.INT);
                }
                program.staticOrigin(origin);
                buffers.put("_FlwInstanceDraw", List.of(uniforms.material(MaterialEncoder.packProperties(material),
                        null)));
                var albedo = Minecraft.getInstance().getTextureManager().getTexture(material.texture())
                                      .getTextureView();
                program.bind(pass, buffers, Map.of(), albedo, MaterialSamplers.get(material));
                ((IndirectCommands) pass).flywheel$drawIndexedIndirect(commands.slice(
                        (long) index * FarStaticDraw.COMMAND_BYTES, FarStaticDraw.COMMAND_BYTES), 1,
                        FarStaticDraw.COMMAND_BYTES);
            }
        } finally {
            if (pass != null) pass.close();
        }
    }

    private void attach(FarStaticMeshes source) {
        if (meshes == source) return;
        if (meshes != null) meshes.removeListener(listener);
        members.clear();
        meshes = source;
        source.addListener(listener);
        for (var entry : source.entries()) changed(null, entry);
        dirty = true;
    }

    private void changed(FarStaticMeshes.@Nullable Entry previous, FarStaticMeshes.@Nullable Entry next) {
        if (previous == null && next == null) members.clear();
        if (previous != null) {
            for (var instance : previous.instances()) {
                var slots = members.get(instance.templateId());
                slots.remove(instance.slot());
                if (slots.isEmpty()) members.remove(instance.templateId());
            }
        }
        if (next != null) {
            for (var instance : next.instances()) {
                members.computeIfAbsent(instance.templateId(), _ -> new IntOpenHashSet()).add(instance.slot());
            }
        }
        dirty = true;
    }

    private void upload() {
        if (!dirty) return;
        templates.clear();
        var references = new IntArrayList();
        var descriptors = new IntArrayList();
        inputCount = 0;
        for (var entry : members.int2ObjectEntrySet()) {
            var template = meshes.template(entry.getIntKey());
            if (!casts(template.material())) continue;
            int group = templates.size();
            templates.add(template);
            descriptors.add(template.id());
            descriptors.add(inputCount);
            descriptors.add(entry.getValue().size());
            descriptors.add(0);
            for (int slot : entry.getValue()) {
                references.add(slot);
                references.add(group);
                inputCount++;
            }
        }
        if (inputCount != 0) {
            inputs = grow(inputs, (long) inputCount * 8, "flywheel far static shadow inputs");
            groups = grow(groups, (long) templates.size() * 16, "flywheel far static shadow groups");
            mapping = grow(mapping, (long) inputCount * 8, "flywheel far static shadow mapping");
            commands = grow(commands, (long) templates.size() * FarStaticDraw.COMMAND_BYTES,
                    "flywheel far static shadow commands");
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            encoder.writeToBuffer(inputs.slice(0, (long) references.size() * 4), ints(references));
            encoder.writeToBuffer(groups.slice(0, (long) descriptors.size() * 4), ints(descriptors));
        }
        dirty = false;
    }

    private static ByteBuffer ints(IntArrayList values) {
        var data = ByteBuffer.allocateDirect(values.size() * 4).order(ByteOrder.nativeOrder());
        data.asIntBuffer().put(values.elements(), 0, values.size());
        return data;
    }

    private void cull(Vec3i origin) {
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        int alignment = device.getDeviceInfo().limits().minUniformOffsetAlignment();
        counts.clear();
        counts.putInt(origin.getX()).putInt(origin.getY()).putInt(origin.getZ()).putInt(0);
        counts.putInt(inputCount).putInt(templates.size()).putInt(0).putInt(0);
        computeBuffers.put("_FlwStaticShadowCull", List.of(encoder.transientMemory().uploadGpu(counts.flip(),
                alignment, GpuBuffer.USAGE_UNIFORM)));
        computeBuffers.put("_FlwShadowCull", List.of(encoder.transientMemory().uploadGpu(frustum.clear(), alignment,
                GpuBuffer.USAGE_UNIFORM)));
        computeBuffers.put("_FlwStaticShadowTemplates", List.of(meshes.templateBuffer().slice()));
        computeBuffers.put("_FlwStaticShadowGroups", List.of(groups.slice()));
        computeBuffers.put("_FlwStaticShadowCommands", List.of(commands.slice()));
        computeBuffers.put("_FlwStaticShadowInputs", List.of(inputs.slice()));
        computeBuffers.put("_FlwStaticInstances", List.of(meshes.instanceBuffer().slice()));
        computeBuffers.put("_FlwStaticMapping", List.of(mapping.slice()));
        GuestPipelines.compute(RESET, null, STORAGE).dispatch(computeBuffers,
                new Vector3i((templates.size() + 63) / 64, 1, 1));
        GuestPipelines.compute(CULL, null, STORAGE).dispatch(computeBuffers,
                new Vector3i((inputCount + 127) / 128, 1, 1));
        GuestPipelines.computeToDraws();
    }

    private static GpuBuffer grow(@Nullable GpuBuffer old, long bytes, String name) {
        if (old != null && old.size() >= bytes) return old;
        var next = Iris.getRenderBackend().createStorageBuffer(name, Math.max(256, bytes), null);
        if (old != null) Iris.getRenderBackend().retire(old::close);
        return next;
    }

    @Override
    public void close() {
        if (meshes != null) meshes.removeListener(listener);
        meshes = null;
        for (var buffer : new GpuBuffer[]{inputs, groups, mapping, commands}) {
            if (buffer != null) Iris.getRenderBackend().retire(buffer::close);
        }
    }
}
