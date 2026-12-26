package dev.engine_room.flywheel.backend.engine.terrain;

public interface TerrainResidentBuffers {
    TerrainResidentBuffer createMirror(long stride);

    TerrainResidentBuffer createDynamic();

    default TerrainResidentBuffer createDynamic(long initialBytes) {
        var buffer = createDynamic();
        if (initialBytes > 0) buffer.ensureCapacity(initialBytes);
        return buffer;
    }

    void flushPendingWrites();

    void flushBeforeGrow();
}
