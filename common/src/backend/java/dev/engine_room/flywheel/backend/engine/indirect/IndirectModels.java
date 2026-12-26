package dev.engine_room.flywheel.backend.engine.indirect;

import java.util.ArrayList;
import java.util.List;

/**
 * Models in descriptor order, shared by the two indirect backends. Membership changes rebuild
 * the list. Adding, deleting or moving instances changes page assignments and prefix offsets.
 * Ordinary pose edits leave both intact.
 */
final class IndirectModels {
    private static final long TWO_PHASE_VERTICES = 1L << 18;
    final List<IndirectInstancer<?>> all = new ArrayList<>();
    int instanceCount;
    boolean twoPhase = true;

    void clear() {
        all.clear();
    }

    void addGroup(List<? extends IndirectInstancer<?>> group) {
        for (int i = 0; i < group.size(); i++) {
            all.add(group.get(i));
        }
    }

    boolean update(OrderedInstancers ordered) {
        instanceCount = 0;
        long vertexCount = 0;
        boolean drawsChanged = false;
        ordered.begin();
        for (int i = 0; i < all.size(); i++) {
            var instancer = all.get(i);
            int count = instancer.instanceCount();
            // Mesh and material fields change on a draw-list rebuild, and matrix slots belong to their
            // environments for life. Between rebuilds only the model and instance offsets can move.
            boolean modelMoved = instancer.modelIndex() != i;
            drawsChanged |= modelMoved || instancer.baseInstance() != instanceCount;
            instancer.update(i, instanceCount);
            ordered.add(instancer, modelMoved);
            instanceCount += count;
            vertexCount += (long) count * instancer.modelVertexCount();
        }
        // Small batches cost less to cull once. Use hysteresis when instances appear and disappear.
        twoPhase = twoPhase ? vertexCount >= TWO_PHASE_VERTICES : vertexCount > 2 * TWO_PHASE_VERTICES;
        return drawsChanged;
    }

    void writeModels(long ptr) {
        for (int i = 0; i < all.size(); i++) {
            all.get(i).writeModel(ptr);
            ptr += IndirectBuffers.MODEL_STRIDE;
        }
    }
}
