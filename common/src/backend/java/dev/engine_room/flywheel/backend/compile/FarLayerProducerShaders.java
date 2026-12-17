package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.material.LightShader;
import dev.engine_room.flywheel.api.material.MaterialShaders;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.far.FarLayerCapture;
import dev.engine_room.flywheel.backend.engine.far.FarStore;
import dev.engine_room.flywheel.backend.engine.far.NativeWaterLayer;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitShaders;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * The far layer producers' shaders on every device: near-tier translucent meshes, layered boxes and a LoD host's water
 * layer, emitting into a transparency window. {@code device}: the device's extras, applied before the producer's own.
 */
public final class FarLayerProducerShaders {
    private static final OitMode[] WAVELET = {OitMode.DEPTH_RANGE, OitMode.GENERATE_COEFFICIENTS, OitMode.EVALUATE};
    private static final RawSource KEEP = new RawSource("far native acceptance", """
            uniform sampler2D _flw_farRawOpaque;
            uniform vec3 _flw_farRawCamera;
            uniform float _flw_farRawRadius;
            uniform bool _flw_farRawMain;
            bool _flw_farRawKeep(vec3 position,float depth) {
                vec2 delta=position.xz-_flw_farRawCamera.xz;
                bool inside=dot(delta,delta)<_flw_farRawRadius*_flw_farRawRadius;
                if(inside!=_flw_farRawMain) return false;
                float opaque=texelFetch(_flw_farRawOpaque,ivec2(gl_FragCoord.xy),0).r;
                return _flw_rawReverseZ?depth>=opaque:depth<=opaque;
            }
            """);
    private static final RawSource BOX_SHADING = new RawSource("far native layered shading", """
            flat in uint _flw_farLayerPartSlot;
            in vec3 _flw_farLayerWorld;
            uniform sampler2D Sampler2;
            void main() {
                FarLayerRay ray=_flw_farBeginRay(_flw_farLayerPartSlot,_flw_farLayerCamera,
                        _flw_farLayerWorld-_flw_farLayerCamera);
                _flw_rawBegin();
                FarLayerHit hit;
                _flw_rawLock();
                while(_flw_farNextHit(ray,hit)) {
                    uint flags=hit.identity.z;
                    #ifdef _FLW_FAR_RAW_EMISSION
                    if((flags&_FLW_FAR_LAYER_EMISSIVE)==0u) continue;
                    #else
                    if((flags&_FLW_FAR_LAYER_EMISSIVE)!=0u) continue;
                    #endif
                    if(!_flw_farRawKeep(hit.positionDepth.xyz,hit.positionDepth.w)) continue;
                    vec2 uv=clamp(hit.lightCoverage.xy+0.5/16.0,vec2(0.5/16.0),vec2(15.5/16.0));
                    vec3 light=mix(texture(Sampler2,uv).rgb,vec3(1.0),hit.lightCoverage.z);
                    vec3 rgb=hit.albedo.rgb*light*hit.normalDiffuse.w;
                    #ifdef _FLW_FAR_RAW_EMISSION
                    float weight=(flags&_FLW_FAR_LAYER_EMISSION_ALPHA)!=0u?hit.albedo.a:1.0;
                    _flw_rawEmitAdditive(rgb*weight*hit.lightCoverage.w,
                            _flw_rawLinearDepth(hit.positionDepth.w),_flw_rawDeviceDepth(hit.positionDepth.w));
                    #else
                    _flw_rawEmit(vec4(rgb,hit.albedo.a*hit.lightCoverage.w),
                            _flw_rawLinearDepth(hit.positionDepth.w),_flw_rawDeviceDepth(hit.positionDepth.w));
                    #endif
                }
                _flw_rawUnlock();
            }
            """);
    private static final RawSource NATIVE_ENTRY = new RawSource("native producer entry", """
            void main() {
                _flw_rawOut0 = vec4(0.0);
                // Helpers live through the native stage: its derivatives need the whole quad.
                _flw_nativeProducerMain();
                if (gl_HelperInvocation) discard;
                vec4 shaded = _flw_rawOut0;
                if (shaded.a <= 0.0) discard;
                _flw_rawBegin();
                _flw_rawLock();
                _flw_rawEmit(shaded, _flw_rawLinearDepth(gl_FragCoord.z), _flw_rawDeviceDepth(gl_FragCoord.z));
                _flw_rawUnlock();
            }
            """);

    private static final RawSource WATER_LAYER = new RawSource("far native water layer", """
            uniform sampler2D _flw_farWaterColor;
            uniform sampler2D _flw_farWaterDepth;
            void main() {
                ivec2 at=ivec2(gl_FragCoord.xy);
                vec4 water=texelFetch(_flw_farWaterColor,at,0);
                if(water.a<=0.0) discard;
                float depth=texelFetch(_flw_farWaterDepth,at,0).r;
                _flw_rawBegin();
                _flw_rawLock();
                _flw_rawEmit(vec4(water.rgb/water.a,water.a),_flw_rawLinearDepth(depth),_flw_rawDeviceDepth(depth));
                _flw_rawUnlock();
            }
            """);

    private FarLayerProducerShaders() {
    }

    public static Compilation meshVertex(MaterialShaders material, Consumer<Compilation> device) {
        return RenderPassShaders.farLayerMeshVertex(material, device, ShaderAssembly.NO_EXTRA);
    }

    public static Compilation meshFragment(LightShader light, MaterialShaders material, LightSmoothness smoothness,
                                           Output output, int stage, Consumer<Compilation> device) {
        var fragment = RenderPassShaders.farLayerMeshFragment(light, material, smoothness, device,
                output.emission ? compilation -> compilation.define("_FLW_FAR_RAW_EMISSION") : ShaderAssembly.NO_EXTRA);
        output.appendProducer(fragment, stage, true);
        fragment.appendComponent(KEEP);
        return fragment;
    }

    public static Compilation boxVertex(Consumer<Compilation> device) {
        var vertex = new Compilation();
        vertex.version(GlslVersion.V430);
        device.accept(vertex);
        vertex.define("_FLW_FAR_NO_ROWS");
        RawOitShaders.append(vertex, "internal/far/layer_box.vert");
        return vertex;
    }

    public static Compilation boxFragment(Output output, int stage, Consumer<Compilation> device) {
        var fragment = new Compilation();
        fragment.version(GlslVersion.V430);
        device.accept(fragment);
        fragment.define("_FLW_FAR_NO_ROWS");
        fragment.define("_FLW_FAR_LAYER_EMISSIVE", Integer.toUnsignedString(FarStore.LAYER_EMISSIVE) + "u");
        fragment.define("_FLW_FAR_LAYER_EMISSION_ALPHA", Integer.toUnsignedString(FarStore.LAYER_EMISSION_ALPHA) + "u");
        if (output.emission) fragment.define("_FLW_FAR_RAW_EMISSION");
        RawOitShaders.append(fragment, "internal/far/layer_sample.glsl");
        output.appendProducer(fragment, stage, false);
        fragment.appendComponent(KEEP);
        fragment.appendComponent(BOX_SHADING);
        return fragment;
    }

    /**
     * The shaderpack record capture of published boxes: their samples as {@link FarLayerCapture#WRITER} records.
     */
    public static Compilation captureFragment(Consumer<Compilation> device) {
        var fragment = new Compilation();
        fragment.version(GlslVersion.V430);
        device.accept(fragment);
        fragment.define("_FLW_FAR_NO_ROWS");
        RawOitShaders.append(fragment, "internal/far/layer_sample.glsl");
        fragment.appendComponent(new RawSource("far Iris record writer", FarLayerCapture.WRITER));
        return fragment;
    }

    public static Compilation waterVertex(Consumer<Compilation> device) {
        var vertex = new Compilation();
        vertex.version(GlslVersion.V430);
        device.accept(vertex);
        RawOitShaders.append(vertex, "internal/fullscreen.vert");
        return vertex;
    }

    /**
     * {@link NativeWaterLayer} as one source-over producer of {@code output}'s window, over the whole target; never an
     * emission window. Its draw tests no depth: the layer lies over the host's opaque depth.
     */
    public static Compilation waterFragment(Output output, int stage, Consumer<Compilation> device) {
        var fragment = new Compilation();
        fragment.version(GlslVersion.V430);
        device.accept(fragment);
        output.appendProducer(fragment, stage, false);
        fragment.appendComponent(WATER_LAYER);
        return fragment;
    }

    /**
     * A LoD host's native vertex stage as it ships, but for the device's extras.
     */
    public static Compilation nativeVertex(String label, String vertex, Consumer<Compilation> device) {
        var compilation = new Compilation();
        compilation.version(ShaderAssembly.glslVersion());
        device.accept(compilation);
        compilation.appendNativeStage(new RawSource(label + "/native vertex", vertex));
        return compilation;
    }

    /**
     * A LoD host's native fragment stage as it ships, but for the device's extras: {@link NativeWaterLayer}'s draw.
     */
    public static Compilation nativeLayerFragment(String label, String fragment, Consumer<Compilation> device) {
        var compilation = new Compilation();
        compilation.version(ShaderAssembly.glslVersion());
        device.accept(compilation);
        compilation.appendNativeStage(new RawSource(label + "/native fragment", fragment));
        return compilation;
    }

    /**
     * A LoD host's native fragment stage emitting its shaded {@code colorOutput} into {@code output}'s window; never an
     * emission window.
     */
    public static Compilation nativeFragment(String label, String fragment, String colorOutput, Output output,
                                             int stage, Consumer<Compilation> device) {
        var compilation = new Compilation();
        compilation.version(ShaderAssembly.glslVersion());
        device.accept(compilation);
        compilation.appendComponent(new RawSource("native producer entry aliases",
                "#define main _flw_nativeProducerMain\n#define " + colorOutput + " _flw_rawOut0\n"));
        compilation.appendNativeStage(new RawSource(label + "/native fragment", fragment));
        compilation.appendComponent(new RawSource("native producer entry boundary",
                "#undef main\n#undef " + colorOutput + "\n"));
        output.appendProducer(compilation, stage, true);
        compilation.appendComponent(NATIVE_ENTRY);
        return compilation;
    }

    /**
     * A producer window: wavelet (insert null), one program per pass; inserts and the emission window, one.
     */
    public record Output(@Nullable OitInsertMode insert, boolean emission) {
        public int stages() {
            return insert == null && !emission ? WAVELET.length : 1;
        }

        /**
         * The program index of {@code wavelet}'s pass; 0 for inserts and emission.
         */
        public int stage(@Nullable OitMode wavelet) {
            return insert != null || emission ? 0 : wavelet.ordinal() - 1;
        }

        void appendProducer(Compilation fragment, int stage, boolean externalFirstOutput) {
            if (emission) RawOitShaders.appendEmission(fragment, insert, externalFirstOutput);
            else RawOitShaders.appendProducer(fragment, insert == null ? WAVELET[stage] : null, insert,
                    externalFirstOutput);
        }
    }
}
