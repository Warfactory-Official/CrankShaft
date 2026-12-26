package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.lib.model.part.InstanceTree;

import java.util.List;

final class LayerInstances {
    private LayerInstances() {
    }

    static void flattenNamed(InstanceTree node, String name, List<InstanceTree> nodes, List<String> names) {
        nodes.add(node);
        names.add(name);
        for (int i = 0; i < node.childCount(); i++) {
            flattenNamed(node.child(i), node.childName(i), nodes, names);
        }
    }
}
