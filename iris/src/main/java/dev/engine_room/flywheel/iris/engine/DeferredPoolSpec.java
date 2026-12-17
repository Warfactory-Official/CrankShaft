package dev.engine_room.flywheel.iris.engine;

/**
 * Storage ABI: node and counter bindings (counters = slot demand, overflow, maximum layers, metadata), the
 * capture depth snapshot's binding, slot size and capacity policy. A particle table reserves three slots for each
 * pixel of the packed half-resolution quadrant, including its edge, before linked capture nodes.
 */
public record DeferredPoolSpec(int nodesBinding, int countsBinding, int snapshotBinding, int nodeBytes, int minNodes,
                               int nodeGranule, int maxNodesPerPixel, boolean particleTable) {
    public DeferredPoolSpec(int nodesBinding, int countsBinding, int snapshotBinding, int nodeBytes, int minNodes,
                            int nodeGranule, int maxNodesPerPixel) {
        this(nodesBinding, countsBinding, snapshotBinding, nodeBytes, minNodes, nodeGranule, maxNodesPerPixel, false);
    }

    public long minimumNodes(int width, int height) {
        return minNodes + reservedNodes(width, height);
    }

    public long maximumNodes(int width, int height) {
        return (long) maxNodesPerPixel * width * height + reservedNodes(width, height);
    }

    private long reservedNodes(int width, int height) {
        return particleTable ? 3L * (width / 2 + 1) * (height / 2 + 1) : 0;
    }
}
