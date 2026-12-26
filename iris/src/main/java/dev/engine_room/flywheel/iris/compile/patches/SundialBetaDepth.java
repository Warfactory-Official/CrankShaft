package dev.engine_room.flywheel.iris.compile.patches;

import static dev.engine_room.flywheel.iris.compile.patches.NativeDepthAudit.edit;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

final class SundialBetaDepth {
    private SundialBetaDepth() {
    }

    static boolean apply(Path root, Map<Path, String> staged) {
        String reflection = "/libs/Reflection.glsl";
        String illumination = "/programs/deferred/Deferred0.frag";
        String shadows = "/programs/deferred/Deferred11.frag";

        // Beta projects the point at infinity for all three screen-space marches. Only XY goes from
        // clip to texture coordinates. Z and W carry main and LoD depth, both already in [0, 1].
        for (String path : List.of(reflection, illumination, shadows)) {
            if (!edit(root, staged, path,
                    "rayEnd = rayEnd *", "rayEnd.xy = rayEnd.xy *",
                    "projLod()[2].z * -0.5 + 0.5", "-projLod()[2].z")) return false;
        }
        for (String path : List.of(reflection, illumination)) {
            if (!edit(root, staged, path,
                    "originProjDepthLod * originProjScale * 0.5 + 0.5",
                    "originProjDepthLod * originProjScale")) return false;
        }
        if (!edit(root, staged, shadows,
                "originProjDepthLod * projScale + 0.5", "originProjDepthLod / originProjPos.w")) return false;
        if (!edit(root, staged, illumination,
                "screenOrigin = screenOrigin *", "screenOrigin.xy = screenOrigin.xy *")) return false;

        // Reflection reconstructs the hit from the sampled depth, no longer the march position.
        if (!edit(root, staged, reflection,
                "if (sampleDepth == 1.0)", "if (sampleDepth == 0.0)",
                "sampleDepthLod * 2.0 - 1.0", "sampleDepthLod",
                "sampleDepth * 2.0 - 1.0", "sampleDepth",
                "float(targetDepth == 1.0)", "float(targetDepth == 0.0)")) return false;
        if (!edit(root, staged, "/programs/common/Common.vert",
                "prevCenterDepth > 0.0", "prevCenterDepth < 1.0")) return false;
        return edit(root, staged, "/programs/composite/Composite14.frag",
                "float(screenDepth > 1.0)", "float(screenDepth < 0.0)",
                "float(screenDepth == 2.0)", "float(screenDepth == -1.0)");
    }
}
