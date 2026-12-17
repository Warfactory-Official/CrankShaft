package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.vk.VkContext;

/**
 * Groups a complete reconstructed-hit window by source texture into one indirect array draw per texture slot, six
 * vertices per hit ({@link #VERTEX}); records remain independently shaded. Render thread.
 */
public abstract class FarLayerPixels implements AutoCloseable {
    public static final int HIT_BINDING = 24;
    public static final int MAPPING_BINDING = 25;
    public static final int HIT_BYTES = 128;
    public static final int HEADER_BYTES = 16;
    public static final int COMMAND_BYTES = 16;
    public static final String RECORD = """
            struct _FlwFarHit {
                vec4 color;
                vec4 normal;
                vec4 light;
                uvec4 material;
                vec4 worldDepth;
                uvec4 address;
                vec4 tangent;
                uvec2 uvJacobian;
            };
            """;
    public static final String HITS = RECORD + """
            layout(std430, binding = 24) readonly buffer _FlwFarHits {
                uvec4 _flw_farHitHeader;
                _FlwFarHit _flw_farHits[];
            };
            """;
    public static final String VERTEX = """
            layout(std430, binding = 25) readonly buffer _FlwFarHitMapping { uint _flw_farHitMapping[]; };
            flat out uint _flw_farHitIndex;
            flat out uint _flw_farTextureSlot;
            uniform vec2 _flw_farHitSize;
            vec2 _flw_farTaa();
            const vec2 _flw_farHitCorners[6] = vec2[6](
                    vec2(0.0, 0.0), vec2(1.0, 0.0), vec2(1.0, 1.0),
                    vec2(0.0, 0.0), vec2(1.0, 1.0), vec2(0.0, 1.0));
            void main() {
                _flw_farHitIndex = _flw_farHitMapping[uint(gl_BaseInstanceARB) + uint(gl_InstanceID)];
                _FlwFarHit hit = _flw_farHits[_flw_farHitIndex];
                uint pixel = hit.address.w;
                uvec2 at = uvec2(pixel % uint(_flw_farHitSize.x), pixel / uint(_flw_farHitSize.x));
                vec2 corner = (vec2(at) + _flw_farHitCorners[gl_VertexID]) / _flw_farHitSize;
                gl_Position = vec4(corner * 2.0 - 1.0 + _flw_farTaa(), 0.0, 1.0);
                _flw_farTextureSlot = uint(gl_DrawIDARB) + 16u;
            }
            """;
    static final String COMMANDS = """
            struct _FlwFarMaterialCommand { uint count; uint instanceCount; uint first; uint baseInstance; };
            layout(std430, binding = 0) buffer _FlwFarHitCommands { _FlwFarMaterialCommand _flw_farHitCommands[]; };
            """;
    static final String CURSORS = """
            layout(std430, binding = 2) buffer _FlwFarHitCursors { uint _flw_farHitCursors[]; };
            """;
    // Per hit: its material's instance count.
    static final String COUNT = HITS + COMMANDS + """
            layout(local_size_x = 256) in;
            void main() {
                uint index = gl_GlobalInvocationID.x;
                if (index >= _flw_farHitHeader.x) return;
                uint material = (_flw_farHits[index].material.z & 65535u) - 16u;
                atomicAdd(_flw_farHitCommands[material].instanceCount, 1u);
            }
            """;
    // The commands' first instances; the bound command range holds every slot.
    static final String PREFIX = COMMANDS + CURSORS + """
            layout(local_size_x = 1) in;
            void main() {
                uint offset = 0u;
                for (uint material = 0u; material < uint(_flw_farHitCommands.length()); material++) {
                    _flw_farHitCommands[material].count = 6u;
                    _flw_farHitCommands[material].first = 0u;
                    _flw_farHitCommands[material].baseInstance = offset;
                    offset += _flw_farHitCommands[material].instanceCount;
                    _flw_farHitCursors[material] = 0u;
                }
            }
            """;
    static final String SCATTER = HITS + COMMANDS + CURSORS + """
            layout(local_size_x = 256) in;
            layout(std430, binding = 25) writeonly buffer _FlwFarHitMapping { uint _flw_farHitMapping[]; };
            void main() {
                uint index = gl_GlobalInvocationID.x;
                if (index >= _flw_farHitHeader.x) return;
                uint material = (_flw_farHits[index].material.z & 65535u) - 16u;
                uint target = _flw_farHitCommands[material].baseInstance
                        + atomicAdd(_flw_farHitCursors[material], 1u);
                _flw_farHitMapping[target] = index;
            }
            """;

    /**
     * The service of the current device.
     */
    public static FarLayerPixels create() {
        return VkContext.isVulkanHost() ? new VkFarLayerPixels() : new GlFarLayerPixels();
    }

    public abstract boolean ready();

    /**
     * After readiness, groups all records in a window whose allocation bounds its GPU header count.
     */
    public abstract void prepare(GpuBuffer hits, int maximumHits);

    /**
     * The prepared draws: {@link #materials()} array commands of {@link #COMMAND_BYTES}.
     */
    public abstract GpuBuffer commands();

    /**
     * Hit indices in command order, read by {@link #VERTEX} at {@link #MAPPING_BINDING}.
     */
    public abstract GpuBuffer mapping();

    public abstract int materials();

    @Override
    public abstract void close();
}
