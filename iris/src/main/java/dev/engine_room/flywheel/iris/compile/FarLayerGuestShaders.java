package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.far.FarLayerPixels;
import dev.engine_room.flywheel.backend.engine.far.FarStore;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;

/**
 * Retained far-layer records as a guest program's input in place of instances: captured colour, light and material.
 */
public final class FarLayerGuestShaders {
    #if MC >= 26.3
    // 26.3: Iris 1.12 assigns storage bindings.
    static final String RECORDS = FarLayerPixels.RECORD + """
            layout(std430) readonly buffer _FlwFarHits {
                uvec4 _flw_farHitHeader;
                _FlwFarHit _flw_farHits[];
            };
            layout(std430) readonly buffer _FlwFarHitMapping { uint _flw_farHitMapping[]; };
            """;
    #else
    static final String RECORDS = FarLayerPixels.HITS + """
            layout(std430, binding = 25) readonly buffer _FlwFarHitMapping { uint _flw_farHitMapping[]; };
            """;
    #endif

    private FarLayerGuestShaders() {
    }

    /**
     * One record per pixel quad on its own plane, so the pack's vertex stage applies its own projection.
     * {@code emissive}: the pack's emissive program, for the records of every distance.
     */
    public static void vertex(Compilation source, boolean emissive) {
        if (emissive) {
            source.define("_FLW_FAR_LAYER_EMISSIVE");
            source.define("_FLW_FAR_LAYER_EMISSION_ALPHA", Integer.toUnsignedString(FarStore.LAYER_EMISSION_ALPHA) + "u");
        }
        source.appendComponent(new RawSource("far layer records", RECORDS));
        source.appendComponent(new RawSource("far layer guest vertex", """
                uniform mat4 _flw_farLayerProjection;
                uniform mat4 _flw_farLayerInverseProjection;
                uniform mat4 _flw_farLayerViewToWorld;
                uniform mat4 _flw_farLayerWorldToView;
                uniform vec3 _flw_farLayerOrigin;
                uniform vec2 _flw_farHitSize;
                uniform float _flw_farLayerRadius;
                bool _flw_farLayerHost;
                flat out uint _flw_farTextureSlot;
                flat out vec4 _flw_farLayerAlbedo;
                flat out vec2 _flw_farLayerUv;
                vec2 _flw_farLayerCorner;
                vec3 _flw_farLayerView;
                const vec2 _flw_farLayerCorners[6] = vec2[6](
                        vec2(0.0, 0.0), vec2(1.0, 0.0), vec2(1.0, 1.0),
                        vec2(0.0, 0.0), vec2(1.0, 1.0), vec2(0.0, 1.0));
                void _flw_guestVertex() {
                    _flw_guestTime(false);
                    _FlwFarHit hit = _flw_farHits[_flw_farHitMapping[uint(gl_BaseInstanceARB) + uint(gl_InstanceID)]];
                    // The Voxy host pass's own radius test; for emissive records, the depth fill's.
                    _flw_farLayerHost = length(hit.worldDepth.xz) > _flw_farLayerRadius;
                    uint pixel = hit.address.w;
                    uvec2 at = uvec2(pixel % uint(_flw_farHitSize.x), pixel / uint(_flw_farHitSize.x));
                    vec2 ndc = (vec2(at) + _flw_farLayerCorners[gl_VertexID]) / _flw_farHitSize * 2.0 - 1.0;
                    vec3 normal = normalize(hit.normal.xyz);
                    vec3 center = (_flw_farLayerWorldToView * vec4(hit.worldDepth.xyz, 1.0)).xyz;
                    vec3 viewNormal = mat3(_flw_farLayerWorldToView) * normal;
                    vec4 nearPoint = _flw_farLayerInverseProjection * vec4(ndc, 0.25, 1.0);
                    vec4 farPoint = _flw_farLayerInverseProjection * vec4(ndc, 0.5, 1.0);
                    vec3 origin = nearPoint.xyz / nearPoint.w;
                    vec3 ray = farPoint.xyz / farPoint.w - origin;
                    vec3 corner = origin + ray * (dot(viewNormal, center - origin) / dot(viewNormal, ray));
                    _flw_farLayerCorner = ndc;
                    _flw_farLayerView = corner;
                    vec3 world = (_flw_farLayerViewToWorld * vec4(corner, 1.0)).xyz;
                    flw_vertexPos = vec4(world + _flw_farLayerOrigin, 1.0);
                    flw_vertexNormal = normal;
                    // The record's colour is the sampled albedo, tint included: an untinted vertex, as packs see a
                    // texture sample (a tinted vertex without a block id is water to Sundial).
                    #ifdef _FLW_FAR_LAYER_EMISSIVE
                    // Light scales by alpha but for ADDITIVE.
                    float weight = (hit.address.z & _FLW_FAR_LAYER_EMISSION_ALPHA) != 0u ? hit.color.a : 1.0;
                    _flw_farLayerAlbedo = vec4(hit.color.rgb * weight * hit.light.w, 1.0);
                    #else
                    _flw_farLayerAlbedo = vec4(hit.color.rgb, hit.color.a * hit.light.w);
                    #endif
                    flw_vertexColor = vec4(1.0);
                    // Packs derive their TBN from texture-coordinate derivatives (Sundial's calcTbnMatrix), which a
                    // per-record constant leaves 0/0: corners extend the record's UV along its tangent frame by its
                    // captured UV Jacobian. Material maps read the record's own UV at their base level, as the Voxy
                    // host pass's records do.
                    _flw_farLayerUv = uintBitsToFloat(hit.material.xy);
                    vec3 offset = world - hit.worldDepth.xyz;
                    mat2 uvPerBlock = mat2(unpackHalf2x16(hit.uvJacobian.x), unpackHalf2x16(hit.uvJacobian.y));
                    flw_vertexTexCoord = _flw_farLayerUv + uvPerBlock * vec2(dot(offset, hit.tangent.xyz),
                            dot(offset, cross(normal, hit.tangent.xyz) * hit.tangent.w));
                    flw_vertexOverlay = ivec2(0, 10);
                    flw_vertexLight = mix(hit.light.xy, _FLW_GUEST_UNLIT_LIGHT, hit.light.z);
                    _flw_farTextureSlot = hit.material.z & 65535u;
                    _flw_drawTag = 0u;
                    _flw_itemTag = 0u;
                    _flw_irisTangent = hit.tangent;
                    _flw_irisMidTexCoord = _flw_farLayerUv;
                    _flw_irisMidBlock = vec4(0.0);
                    #ifdef _FLW_GUEST_VELOCITY
                    _flw_guestMotion(flw_vertexPos);
                    #endif
                    #ifdef _FLW_GUEST_CONTRACT
                    _flw_packedMaterial = _flw_drawPackedMaterial;
                    clrwl_vertexTangent = _flw_guestTangent();
                    #endif
                    #ifdef _FLW_GUEST_OIT
                    _flw_oitViewZ = (flw_view * flw_vertexPos).z;
                    #endif
                }
                // After the pack's vertex stage. Corners recomputed per record differ in their last bits, so a pixel
                // centre on a shared edge could take both quads or neither: each corner takes its exact pixel corner
                // plus the pack's own offset (its TAA jitter), on a sixteenth-pixel grid that adjacent quads share.
                // Depth comes from the record's plane through the raw projection, so it is hardware depth whether or not
                // Iris remapped the pack's clip depth: its forward conversion (DepthTransformer, 0.5 * (w - z)) cancels
                // per corner to a coarse step, which a native triangle interpolates away but per-pixel quads turn into a
                // staircase.
                void _flw_farLayerRaster() {
                    if (_flw_farLayerHost) { gl_Position = vec4(0.0, 0.0, 2.0, 1.0); return; }
                    vec4 own = _flw_farLayerProjection * vec4(_flw_farLayerView, 1.0);
                    vec2 scale = _flw_farHitSize * 8.0;
                    vec2 offset = round((gl_Position.xy / gl_Position.w - own.xy / own.w) * scale) / scale;
                    gl_Position.xy = (_flw_farLayerCorner + offset) * gl_Position.w;
                    gl_Position.z = own.z / own.w * gl_Position.w;
                }
                """));
    }

    /**
     * After Iris's transform: albedo samples read the record's colour; its maps come from the retained material.
     */
    public static String fragment(String source) {
        var parser = GuestShaders.versionedTransformer();
        parser.setTransformation((tree, root) -> {
            for (var call : root.nodeIndex.getStream(FunctionCallExpression.class).toList()) {
                if (call.getFunctionName() != null && GuestShaders.ALBEDO_SAMPLES.contains(
                        call.getFunctionName().getName())
                        && !call.getParameters().isEmpty()
                        && call.getParameters().getFirst() instanceof ReferenceExpression sampler
                        && GuestShaders.ALBEDO.contains(sampler.getIdentifier().getName()))
                    call.replaceByAndDelete(parser.parseExpression(root, "_flw_farLayerAlbedo"));
            }
            tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS, "flat in vec4 _flw_farLayerAlbedo;");
            tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS, "flat in vec2 _flw_farLayerUv;");
            FarMaterialTextures.redirect(parser, tree, root, "_flw_farLayerUv");
        });
        return parser.transform(source);
    }
}
