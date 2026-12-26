package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.embed.EmbeddedEnvironment;
import dev.engine_room.flywheel.backend.engine.instancing.InstancedDraw;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.iris.compile.GuestBindless;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.lib.math.MoreMath;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import net.irisshaders.iris.Iris;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3i;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One visibility dispatch per type over shared instance, visibility and indirect arenas, and one more for its
 * instance blocks.
 */
final class GuestCulling implements AutoCloseable {
    static final int COMMAND_BYTES = 48;
    private static final int MODEL_BYTES = 112;
    private static final int ORDER_BYTES = 32;
    private static final Identifier CULL = ResourceUtil.rl("iris/guest_cull.comp");
    private static final Identifier RESET = ResourceUtil.rl("iris/guest_reset.comp");
    private static final Identifier ORDER = ResourceUtil.rl("iris/guest_order.comp");
    private static final Set<String> STORAGE = Set.of("InstanceBuffer", "_FlwVisibleInstances", "_FlwGuestCommands",
            "_FlwGuestModels", "_FlwGuestDrawIndices", "_FlwGuestOrderWords", "_FlwGuestOrders", "_FlwHeap");
    private final Map<InstanceType<?>, Batch> instanceBatches = new HashMap<>();
    private final Map<InstanceType<?>, Batch> blockBatches = new HashMap<>();
    private final List<Batch> batches = new ArrayList<>();
    private final Map<GuestInstancer<?>, Data> data = new HashMap<>();
    private final List<GuestInstancer<?>> ordered = new ArrayList<>();
    // The frame's uniforms, then _flw_guestPlanes.
    private static final int PLANES_OFFSET = MoreMath.align16(FrameUniforms.size());
    private final ByteBuffer parameters = ByteBuffer.allocateDirect(PLANES_OFFSET + 96).order(ByteOrder.nativeOrder());
    private ByteBuffer commandData = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
    private ByteBuffer orderData = ByteBuffer.allocateDirect(ORDER_BYTES).order(ByteOrder.nativeOrder());
    private GpuBuffer visible;
    private GpuBuffer commands;
    private GpuBuffer drawIndices;
    private GpuBuffer orders;
    private GpuBuffer orderWords;
    private final Map<String, List<GpuBufferSlice>> orderBuffers = new HashMap<>();
    private ByteBuffer drawIndexData = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
    private final Map<InstancedDraw, Integer> commandIndices = new IdentityHashMap<>();
    private final Matrix4f matrix = new Matrix4f();
    private final Vector4f plane = new Vector4f();
    private final Map<String, List<GpuBufferSlice>> resetBuffers = new HashMap<>();
    private int drawCount;

    /**
     * Warm-up: every type's visibility kernel, with {@code compute} also those of instance blocks, the command reset
     * and the ordered compaction.
     */
    static void warm(Collection<InstanceType<?>> types, boolean compute) {
        for (var type : types) GuestPipelines.cull(CULL, type, false, STORAGE);
        if (compute) {
            for (var program : ShaderWarmupRegistry.computePrograms()) {
                for (var type : program.instances().values()) GuestPipelines.cull(CULL, type, true, STORAGE);
            }
        }
        GuestPipelines.compute(RESET, STORAGE);
        GuestPipelines.compute(ORDER, STORAGE);
    }

    private static GpuBuffer grow(GpuBuffer old, long bytes, String name) {
        if (old != null && old.size() >= bytes) return old;
        GpuBuffer next = Iris.getRenderBackend().createStorageBuffer(name, Math.max(256, bytes), null);
        if (old != null) Iris.getRenderBackend().retire(old::close);
        return next;
    }

    private Batch batch(InstanceType<?> type, boolean blocks) {
        var byType = blocks ? blockBatches : instanceBatches;
        Batch batch = byType.get(type);
        if (batch == null) {
            byType.put(type, batch = new Batch(type, blocks));
            batches.add(batch);
        }
        return batch;
    }

    void prepare(Collection<GuestInstancer<?>> instancers, List<? extends InstancedDraw> draws, boolean changed,
                 GpuBufferSlice heap) {
        batches.forEach(batch -> batch.models.clear());
        ordered.clear();
        int instanceCount = 0;
        int modelDrawCount = 0;
        int orderWordCount = 0;
        for (var instancer : instancers) {
            if (instancer.draws().isEmpty()) continue;
            batch(instancer.type, instancer instanceof GuestBlockInstancer<?>).models.add(instancer);
            Data model = data.computeIfAbsent(instancer, _ -> new Data());
            model.visibleBase = instanceCount;
            // A map resize can reorder surviving instancers without changing the draw list.
            changed |= model.commandBase != modelDrawCount;
            model.commandBase = modelDrawCount;
            if (instancer.ordered) {
                model.orderWord = orderWordCount;
                orderWordCount = Math.addExact(orderWordCount, Math.ceilDiv(instancer.instanceCount(), 32));
                ordered.add(instancer);
            }
            instanceCount = Math.addExact(instanceCount, instancer.instanceCount());
            modelDrawCount = Math.addExact(modelDrawCount, instancer.draws().size());
        }
        changed |= drawCount != draws.size();
        drawCount = draws.size();
        if (drawCount == 0) return;
        visible = grow(visible, (long) instanceCount * 4, "flywheel visible guest instances");
        commands = grow(commands, (long) drawCount * COMMAND_BYTES, "flywheel guest draw commands");
        drawIndices = grow(drawIndices, (long) drawCount * 4, "flywheel guest model draws");
        orderWords = grow(orderWords, (long) orderWordCount * 4, "flywheel ordered guest visibility");
        if (commandData.capacity() < Math.multiplyExact(drawCount, COMMAND_BYTES))
            commandData = ByteBuffer.allocateDirect(Math.multiplyExact(drawCount, COMMAND_BYTES))
                                    .order(ByteOrder.nativeOrder());
        if (drawIndexData.capacity() < Math.multiplyExact(drawCount, 4))
            drawIndexData = ByteBuffer.allocateDirect(Math.multiplyExact(drawCount, 4)).order(ByteOrder.nativeOrder());
        commandData.clear().limit(Math.multiplyExact(drawCount, COMMAND_BYTES));
        boolean upload = changed;
        boolean bindless = GuestBindless.available();
        if (changed) commandIndices.clear();
        for (int index = 0; index < draws.size(); index++) {
            var draw = draws.get(index);
            var instancer = (GuestInstancer<?>) draw.instancer();
            var model = data.get(instancer);
            int offset = index * COMMAND_BYTES;
            if (changed) {
                commandIndices.put(draw, index);
                commandData.position(offset);
                commandData.putInt(draw.mesh().indexCount()).putInt(0).putInt(draw.mesh().firstIndex())
                           .putInt(draw.mesh().baseVertex()).putInt(model.visibleBase).putInt(0)
                           .putInt(instancer.environment.matrixIndex())
                           .putInt(MaterialEncoder.packUberShader(draw.material()))
                           .putInt(MaterialEncoder.packProperties(draw.material()))
                           .putInt(draw.tags() == null ? 0 : draw.tags().itemTag())
                           .putInt(draw.tags() == null ? 0 : draw.tags().drawTag())
                           .putInt(instancer.typeId << 16 | (bindless
                                   ? BindlessSlots.slot(draw.material()) : 0));
            } else {
                // Mesh offsets, environment slots and material values may change without a draw-list edit.
                upload |= updateCommand(offset, draw.mesh().indexCount());
                upload |= updateCommand(offset + 8, draw.mesh().firstIndex());
                upload |= updateCommand(offset + 12, draw.mesh().baseVertex());
                upload |= updateCommand(offset + 16, model.visibleBase);
                upload |= updateCommand(offset + 24, instancer.environment.matrixIndex());
                upload |= updateCommand(offset + 28, MaterialEncoder.packUberShader(draw.material()));
                upload |= updateCommand(offset + 32, MaterialEncoder.packProperties(draw.material()));
                upload |= updateCommand(offset + 44,
                        instancer.typeId << 16 | (bindless ? BindlessSlots.slot(draw.material()) : 0));
            }
        }
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        if (upload) encoder.writeToBuffer(commands.slice(0, commandData.limit()), commandData.position(0));
        if (changed) {
            drawIndexData.clear();
            for (var instancer : instancers)
                for (var draw : instancer.draws()) drawIndexData.putInt(commandIndices.get(draw));
            encoder.writeToBuffer(drawIndices.slice(0, drawIndexData.position()), drawIndexData.flip());
        }
        for (var batch : batches) {
            if (batch.models.isEmpty()) continue;
            int bytes = Math.multiplyExact(batch.models.size(), MODEL_BYTES);
            batch.modelBuffer = grow(batch.modelBuffer, bytes, "flywheel guest culling models");
            if (batch.modelData.capacity() < bytes)
                batch.modelData = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            batch.modelData.clear();
            batch.maxInstances = 0;
            for (var instancer : batch.models) {
                Data model = data.get(instancer);
                if (instancer.environment instanceof EmbeddedEnvironment embedded) matrix.set(embedded.pose());
                else matrix.identity();
                int start = batch.modelData.position();
                matrix.get(start, batch.modelData);
                batch.modelData.position(start + 64);
                batch.modelData.putFloat(instancer.bounds.x()).putFloat(instancer.bounds.y())
                               .putFloat(instancer.bounds.z()).putFloat(instancer.bounds.w());
                batch.modelData.putInt(instancer.baseWord()).putInt(model.visibleBase).putInt(model.commandBase)
                               .putInt(instancer.strideWords());
                batch.modelData.putInt(instancer.instanceCount()).putInt(instancer.draws().size())
                               .putInt(instancer instanceof GuestBlockInstancer<?> block ? block.visibilityAddress() : 0)
                               .putInt(instancer.ordered ? model.orderWord + 1 : 0);
                batch.maxInstances = Math.max(batch.maxInstances, instancer.instanceCount());
            }
            encoder.writeToBuffer(batch.modelBuffer.slice(0, bytes), batch.modelData.flip());
            batch.buffers.put("InstanceBuffer", List.of(batch.models.getFirst().instanceTexels().slice()));
            batch.buffers.put("_FlwVisibleInstances", List.of(visible.slice()));
            batch.buffers.put("_FlwGuestCommands", List.of(commands.slice()));
            batch.buffers.put("_FlwGuestModels", List.of(batch.modelBuffer.slice()));
            batch.buffers.put("_FlwGuestDrawIndices", List.of(drawIndices.slice()));
            batch.buffers.put("_FlwGuestOrderWords", List.of(orderWords.slice()));
            batch.buffers.put("_FlwHeap", List.of(heap));
        }
        if (ordered.isEmpty()) return;
        int orderBytes = Math.multiplyExact(ordered.size(), ORDER_BYTES);
        orders = grow(orders, orderBytes, "flywheel ordered guest models");
        if (orderData.capacity() < orderBytes)
            orderData = ByteBuffer.allocateDirect(orderBytes).order(ByteOrder.nativeOrder());
        orderData.clear();
        for (var instancer : ordered) {
            Data model = data.get(instancer);
            orderData.putInt(instancer.baseWord()).putInt(model.visibleBase).putInt(model.commandBase)
                     .putInt(instancer.strideWords());
            orderData.putInt(instancer.instanceCount()).putInt(instancer.draws().size()).putInt(model.orderWord)
                     .putInt(0);
        }
        encoder.writeToBuffer(orders.slice(0, orderBytes), orderData.flip());
        orderBuffers.put("_FlwGuestOrders", List.of(orders.slice()));
        orderBuffers.put("_FlwGuestOrderWords", List.of(orderWords.slice()));
        orderBuffers.put("_FlwVisibleInstances", List.of(visible.slice()));
        orderBuffers.put("_FlwGuestCommands", List.of(commands.slice()));
        orderBuffers.put("_FlwGuestDrawIndices", List.of(drawIndices.slice()));
    }

    private boolean updateCommand(int offset, int value) {
        if (commandData.getInt(offset) == value) return false;
        commandData.putInt(offset, value);
        return true;
    }

    void cull(Matrix4fc viewProjection) {
        if (drawCount == 0) return;
        resetBuffers.put("_FlwGuestCommands", List.of(commands.slice(0, (long) drawCount * COMMAND_BYTES)));
        GuestPipelines.compute(RESET, STORAGE).dispatch(resetBuffers,
                new Vector3i((drawCount + 63) / 64, 1, 1));
        parameters.clear().position(PLANES_OFFSET);
        MemoryUtil.memCopy(FrameUniforms.ptr(), MemoryUtil.memAddress0(parameters), FrameUniforms.size());
        matrix.set(viewProjection);
        for (int i = 0; i < 6; i++) {
            matrix.frustumPlane(i, plane);
            parameters.putFloat(plane.x).putFloat(plane.y).putFloat(plane.z).putFloat(plane.w);
        }
        var params = RenderSystem.getDevice().createCommandEncoder().transientMemory().uploadGpu(parameters.flip(),
                RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        for (var batch : batches) {
            if (batch.models.isEmpty()) continue;
            batch.buffers.put("_FlwFrameUniforms", List.of(params));
            GuestPipelines.cull(CULL, batch.type, batch.blocks, STORAGE).dispatch(batch.buffers,
                    new Vector3i((batch.maxInstances + 63) / 64, batch.models.size(), 1));
        }
        if (!ordered.isEmpty())
            GuestPipelines.compute(ORDER, STORAGE).dispatch(orderBuffers,
                    new Vector3i(ordered.size(), 1, 1));
        GuestPipelines.computeToDraws();
    }

    GpuBuffer visible() {
        return visible;
    }

    GpuBuffer commands() {
        return commands;
    }

    void remove(GuestInstancer<?> instancer) {
        data.remove(instancer);
    }

    @Override
    public void close() {
        if (visible != null) Iris.getRenderBackend().retire(visible::close);
        if (commands != null) Iris.getRenderBackend().retire(commands::close);
        if (drawIndices != null) Iris.getRenderBackend().retire(drawIndices::close);
        if (orders != null) Iris.getRenderBackend().retire(orders::close);
        if (orderWords != null) Iris.getRenderBackend().retire(orderWords::close);
        for (var batch : batches) {
            if (batch.modelBuffer != null) Iris.getRenderBackend().retire(batch.modelBuffer::close);
        }
        data.clear();
        commandIndices.clear();
        batches.clear();
        instanceBatches.clear();
        blockBatches.clear();
    }

    static final class Data {
        int visibleBase;
        int commandBase;
        int orderWord;
    }

    // One type's models, culled by that type's kernel.
    private static final class Batch {
        final InstanceType<?> type;
        final boolean blocks;
        final List<GuestInstancer<?>> models = new ArrayList<>();
        ByteBuffer modelData = ByteBuffer.allocateDirect(MODEL_BYTES).order(ByteOrder.nativeOrder());
        final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
        GpuBuffer modelBuffer;
        int maxInstances;

        Batch(InstanceType<?> type, boolean blocks) {
            this.type = type;
            this.blocks = blocks;
        }
    }
}
