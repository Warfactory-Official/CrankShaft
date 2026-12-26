package dev.engine_room.flywheel.iris.compile.patches;

/**
 * The material sort queues 64x64 tiles for the rear reflection passes. One indirect dispatch
 * layer covers an 8x8 grid of workgroups. The seventh light plane is free after capture on
 * Iris 1.12. Iris 1.11 uses it for light demand and keeps its full-screen dispatches.
 */
enum RearReflectionTiles {
    SUNDIAL("composite1", 2, "flw_lightHeads"),
    ITERATION("composite49", 3, "flw_heads");

    static final String DIRECT_ORIGIN = "ivec2 flw_origin = ivec2(gl_WorkGroupID.xy) * 8;";
    private static final boolean INDIRECT = #if MC >= 26.3 true #else false #endif;
    private final String program;
    private final int counters;
    private final String lights;

    RearReflectionTiles(String program, int counters, String lights) {
        this.program = program;
        this.counters = counters;
        this.lights = lights;
    }

    String properties() {
        if (!INDIRECT) return "";
        String location = " = " + counters + " 32\n";
        return "indirect." + program + location + "indirect." + program + "_a" + location;
    }

    String clear() {
        if (!INDIRECT) return "";
        return """
                if (all(equal(gl_GlobalInvocationID.xy, uvec2(0u)))) flw_rearDispatch = uvec4(8u, 8u, 0u, 0u);
                uvec2 flw_size = uvec2(screenSize);
                uvec2 flw_tiles = (flw_size + 63u) >> 6u;
                if (all(lessThan(gl_GlobalInvocationID.xy, flw_tiles))) {
                    uint flw_cell = gl_GlobalInvocationID.y * flw_tiles.x + gl_GlobalInvocationID.x;
                    %s[6u * flw_size.x * flw_size.y + flw_cell] = 0u;
                }
                """.formatted(lights);
    }

    String collect(String sort) {
        if (!INDIRECT) return sort;
        // Each word holds a claim bit for that screen tile and a packed coordinate for that queue
        // slot. They can be written concurrently, so neither update may overwrite the other half.
        String enqueue = """
                uvec2 flw_tile = flw_coord >> 6u;
                uint flw_base = 6u * uint(screenSize.x) * uint(screenSize.y);
                uint flw_word = flw_base + flw_tile.y * ((uint(screenSize.x) + 63u) >> 6u) + flw_tile.x;
                if ((%1$s[flw_word] & 0x80000000u) == 0u
                        && (atomicOr(%1$s[flw_word], 0x80000000u) & 0x80000000u) == 0u) {
                    uint flw_slot = atomicAdd(flw_rearDispatch.z, 1u);
                    atomicOr(%1$s[flw_base + flw_slot], (flw_tile.y << 16u) | flw_tile.x);
                }
                """.formatted(lights);
        return sort.replace("if (flw_length > 0u) {", "if (flw_length > 0u) {\n" + enqueue);
    }

    String dispatch(String shader) {
        String origin = DIRECT_ORIGIN;
        if (INDIRECT) {
            origin += """
                    uint flw_tile = %s[6u * uint(screenSize.x) * uint(screenSize.y) + gl_WorkGroupID.z];
                    flw_origin += ivec2(flw_tile & 0xffffu, (flw_tile >> 16u) & 0x7fffu) * 64;
                    """.formatted(lights);
        }
        return shader.replace("_FLW_REAR_ORIGIN", origin);
    }
}
