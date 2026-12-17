package dev.engine_room.flywheel.backend.engine.far;

import dev.engine_room.flywheel.backend.vk.VkContext;

import java.util.function.Consumer;

/**
 * Evaluates original animated mesh/material stages of near-tier translucent batches into independent, unlit
 * records ({@link FarLayerCapture} windows) before native pack shading. Render thread.
 */
public abstract class FarLayerMeshCapture implements AutoCloseable {
    /**
     * The capture vertex stage's tail after the batch's mesh stage, its {@code main} renamed
     * {@code _flw_farIrisMeshMain}: the part of the vertex's row.
     */
    public static final String IDENTITY = """
            #undef main
            flat out uint _flw_farIrisPart;
            void main() {
                _flw_farIrisMeshMain();
                uint row=_flw_instanceIndices[uint(gl_BaseInstanceARB)+uint(gl_InstanceID)];
                _flw_farIrisPart=_flw_farRowPart(row);
            }
            """;
    /**
     * The capture fragment stage's record writer after {@link FarLayerCapture#RECORDS}.
     */
    public static final String WRITER = """
            flat in uint _flw_farIrisPart;
            uniform uint _flw_farIrisWidth;
            uniform uint _flw_farIrisSourcePrimitive;
            uniform uint _flw_farIrisFlags;
            uniform vec3 _flw_farLayerCamera;
            void _flw_farCaptureIris(vec4 albedo,vec3 normal,vec4 tangent,vec2 light,float diffuse,
                    float unlit,uvec4 material,vec3 world,uvec2 uvJacobian) {
                uint index=atomicAdd(_flw_farHitHeader.x,1u);
                uint pixel=uint(gl_FragCoord.x)+uint(gl_FragCoord.y)*_flw_farIrisWidth;
                _flw_farHits[index]=_FlwFarHit(albedo,vec4(normal,diffuse),vec4(light,unlit,1.0),material,
                        vec4(world-_flw_farLayerCamera,gl_FragCoord.z),
                        uvec4(_flw_farIrisSourcePrimitive+uint(gl_PrimitiveID)%_flw_farIrisMeshPrimitiveCount+1u,
                                _flw_farIrisPart,
                                _flw_farIrisFlags,pixel),tangent,uvJacobian);
            }
            """;
    // A window of one source command: its primitives and instances, and its material.
    static final String SLICE_BUFFERS = """
            layout(local_size_x=1) in;
            layout(std430,binding=0) readonly buffer Source { uvec4 source[]; };
            layout(std430,binding=3) writeonly buffer Window {
                uvec4 windowDraw;
                uvec4 windowInstance;
                uvec4 windowMaterial;
            };
            """;
    static final String SLICE = """
            void main() {
                uint record=sourceWord>>2u;
                uvec4 draw=source[record];
                uvec4 instance=source[record+1u];
                uvec4 material=source[record+2u];
                uint count=draw.x/3u;
                windowDraw=uvec4(
                        firstPrimitive>=count?0u:3u*min(primitiveCount,count-firstPrimitive),
                        firstInstance>=draw.y?0u:min(instanceCount,draw.y-firstInstance),
                        draw.z+firstPrimitive*3u,draw.w);
                windowInstance=uvec4(instance.x+firstInstance,instance.yzw);
                windowMaterial=material;
            }
            """;
    static final int WINDOW_BYTES = 48;

    /**
     * The service of the current device.
     */
    public static FarLayerMeshCapture create() {
        return VkContext.isVulkanHost() ? new VkFarLayerMeshCapture() : new GlFarLayerMeshCapture();
    }

    /**
     * Its window kernel is built: batches draw as their programs arrive.
     */
    public abstract boolean drawReady();

    /**
     * Every translucent material's program covers the current generation.
     */
    public abstract boolean ready(FarStore store);

    /**
     * {@code classes}: the {@link FarStore.LayerClass#bit()}s of the batches captured; {@code capture}: this
     * device's.
     */
    public void draw(FarStore store, FarLayerView view, FarLayerCapture capture, int classes,
                     Consumer<FarLayerCapture.Window> shade) {
        if (!drawReady()) return;
        try (var _ = capture.scope(store)) {
            store.forEachTranslucentMesh(view, batch -> {
                if ((FarStore.layerClass(batch.material()).bit() & classes) != 0)
                    drawBatch(store, view, batch, capture, shade);
            });
        }
    }

    abstract void drawBatch(FarStore store, FarLayerView view, FarStore.MeshBatch batch, FarLayerCapture capture,
                            Consumer<FarLayerCapture.Window> shade);

    @Override
    public abstract void close();
}
