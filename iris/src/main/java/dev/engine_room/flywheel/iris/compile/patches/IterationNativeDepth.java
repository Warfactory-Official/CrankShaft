package dev.engine_room.flywheel.iris.compile.patches;

import java.nio.file.Path;
import java.util.Map;

final class IterationNativeDepth {
    private IterationNativeDepth() {
    }

    // Keep the pack's minimum scattering thickness while reversing the depth difference.
    static boolean apply(Path root, Map<Path, String> staged) {
        return NativeDepthAudit.edit(root, staged, "/Lib/BasicFunctions/Sunlight_Shadow.glsl",
                "scatteringDepth += max(sampleCoord.z - sampleDepth,",
                "scatteringDepth += max(sampleDepth - sampleCoord.z,");
    }
}
