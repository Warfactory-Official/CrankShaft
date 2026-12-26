package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Vanilla Improved Transparency accumulate producers adapted to the engine's insert modes, and their source assembly
 * shared by the GL and Vulkan adapters. 26.4: depth bins draw vanilla producers unadapted.
 */
final class NativeOitProducers {
    static final String DEPTH_BOUNDS = "OIT_DEPTH_BOUNDS";
    static final String TRANSMITTANCE = "OIT_TRANSMITTANCE";
    static final String ACCUMULATE = "OIT_ACCUMULATE";
    static final String ADDITIVE = "OIT_ADDITIVE";
    static final Set<String> NATIVE_READS = Set.of(DepthBinOit.DEPTH_BOUNDS_SAMPLER, DepthBinOit.ACCUMULATE_SAMPLER,
            DepthBinOit.BINS0, DepthBinOit.BINS1);
    private static final Identifier ADAPTER = ResourceUtil.rl("internal/native_oit.glsl");
    private static final Identifier WRAPPER = ResourceUtil.rl("internal/native_oit_main.glsl");
    private static final Pattern VERSION = Pattern.compile("(?m)^\\s*#version[^\\r\\n]*");
    private static final Map<ShaderKey, String> RAW_SHADERS = new ConcurrentHashMap<>();

    private NativeOitProducers() {
    }

    /**
     * Whether {@code variant}'s fragment stage discards every fragment of a producer: additive producers in the
     * inserts, the others in the emission replays (native_oit_main.glsl).
     */
    static boolean discards(Variant variant, boolean additive) {
        return additive != variant.emission;
    }

    static boolean defined(ShaderDefines defines, String name) {
        return defines.flags().contains(name) || defines.values().containsKey(name);
    }

    /**
     * Null: not a native OIT producer.
     */
    static @Nullable OitMode stage(ShaderDefines defines) {
        if (defined(defines, DEPTH_BOUNDS)) return OitMode.DEPTH_RANGE;
        if (defined(defines, TRANSMITTANCE)) return OitMode.GENERATE_COEFFICIENTS;
        if (defined(defines, ACCUMULATE)) return OitMode.EVALUATE;
        return null;
    }

    static boolean isProducer(ShaderDefines defines) {
        return stage(defines) != null;
    }

    static Identifier location(String family, Variant variant, RenderPipeline base) {
        return ResourceUtil.rl("pipeline/" + family + "/" + variant.name().toLowerCase(Locale.ROOT) + "/"
                + base.getLocation().getNamespace() + "/" + base.getLocation().getPath());
    }

    /**
     * {@code projection}: append {@code Projection} when no kept group declares it.
     */
    static List<BindGroupLayout> layouts(RenderPipeline base, Predicate<String> dropped, boolean projection) {
        List<BindGroupLayout> result = new ArrayList<>();
        boolean declared = false;
        for (var layout : base.getBindGroupLayouts()) {
            var uniforms = layout.uniforms().stream().filter(uniform -> !dropped.test(uniform.name())).toList();
            if (uniforms.isEmpty()) continue;
            declared |= uniforms.stream().anyMatch(uniform -> uniform.name().equals("Projection"));
            result.add(new BindGroupLayout(uniforms));
        }
        if (projection && !declared) result.add(BindGroupLayouts.PROJECTION);
        return result;
    }

    /**
     * {@link #readShader}, cached until {@link #reset}.
     */
    static String rawShader(Identifier id, ShaderType type) {
        return RAW_SHADERS.computeIfAbsent(new ShaderKey(id, type), key -> readShader(key.id, key.type));
    }

    /**
     * Native source with its {@code #version} line removed; assembly supplies the engine's version.
     */
    static String readShader(Identifier id, ShaderType type) {
        // 26.4: ShaderType lost its id converter; vanilla still loads shaders/<path><extension>.
        Identifier file = id.withPath(path -> "shaders/" + path + type.getExtension());
        try {
            return VERSION.matcher(Minecraft.getInstance().getResourceManager().getResource(file).orElseThrow()
                                            .readAllAsString()).replaceFirst("");
        } catch (IOException failure) {
            throw new IllegalStateException("Could not read native shader " + id, failure);
        }
    }

    /**
     * {@code source} with its colour output declared as a plain global, for a pipeline no colour attachment reads.
     */
    static String withoutColorOutput(String source) {
        return source.replace("layout(location = 0) out vec4 fragColor;", "vec4 fragColor;");
    }

    /**
     * Resource invalidation, after every compilation reading the caches has completed.
     */
    static void reset() {
        RAW_SHADERS.clear();
    }

    /**
     * An adapted producer's stage, for glslang on either host.
     */
    static String assemble(Identifier id, ShaderType type, Variant variant, List<Identifier> overlays, String cutoff) {
        Compilation compilation = new Compilation();
        compilation.version(ShaderAssembly.glslVersion());
        if (!overlays.isEmpty()) compilation.define("_FLW_TERRAIN_EXPLICIT_VARYINGS");
        if (type == ShaderType.FRAGMENT) {
            assembleFragment(compilation, variant, id, overlays, cutoff);
            return compilation.assembledSource();
        }
        if (!overlays.isEmpty()) {
            compilation.define("gl_VertexID", "gl_VertexIndex");
            compilation.define("main", "_flw_terrainVertexBase");
        }
        compilation.appendComponent(new ShaderAssembly.RawSource(id.toString(), rawShader(id, type)));
        if (!overlays.isEmpty()) ShaderAssembly.appendComponents(compilation, TerrainOverlayPipelines.vertexTail());
        return compilation.assembledSource();
    }

    /**
     * Producer fragment: engine prologue, native source, then the insert wrapper.
     */
    static void assembleFragment(Compilation compilation, Variant variant, Identifier id, List<Identifier> overlays,
                                 String cutoff) {
        compilation.define("MINECRAFT_OIT_GLSL");
        compilation.define("main", "_flw_nativeMain");
        if (variant.emission) {
            RenderPassShaders.mlabEmissionDefines(compilation, variant.insert);
            // The native fragColor carries the emission.
            compilation.define("_FLW_OIT_OUTPUTS_EXTERNAL");
        } else {
            RenderPassShaders.mlabProducerDefines(compilation, variant.insert);
        }
        ShaderAssembly.appendComponents(compilation, List.of(FlwPrograms.SOURCES.get(RenderPassShaders.MLAB)));
        ShaderAssembly.appendComponents(compilation, List.of(FlwPrograms.SOURCES.get(ADAPTER)));
        if (!overlays.isEmpty()) {
            compilation.define("_FLW_TERRAIN_OVERLAY");
            compilation.define("_FLW_TERRAIN_EXPLICIT_VARYINGS");
            ShaderAssembly.appendComponents(compilation,
                    TerrainOverlayPipelines.nativePrelude(overlays, cutoff, false));
        }
        String fragment = rawShader(id, ShaderType.FRAGMENT);
        // An insert writes storage: the wrapper reads the native colour, no attachment does.
        compilation.appendComponent(new ShaderAssembly.RawSource(id.toString(),
                variant.emission ? fragment : withoutColorOutput(fragment)));
        if (!overlays.isEmpty())
            ShaderAssembly.appendComponents(compilation, TerrainOverlayPipelines.nativePostlude(false));
        ShaderAssembly.appendComponents(compilation, List.of(FlwPrograms.SOURCES.get(WRAPPER)));
    }

    /**
     * {@code emission}: the additive replay after every insert, whose other producers discard.
     */
    enum Variant {
        KBUFFER(OitInsertMode.KBUFFER, false),
        MLAB(OitInsertMode.MLAB, false),
        ABUFFER(OitInsertMode.ABUFFER, false),
        KBUFFER_EMISSION(OitInsertMode.KBUFFER, true),
        MLAB_EMISSION(OitInsertMode.MLAB, true),
        ABUFFER_EMISSION(OitInsertMode.ABUFFER, true);

        final OitInsertMode insert;
        final boolean emission;

        Variant(OitInsertMode insert, boolean emission) {
            this.insert = insert;
            this.emission = emission;
        }

        static Variant of(OitInsertMode mode, boolean emission) {
            return switch (mode) {
                case KBUFFER -> emission ? KBUFFER_EMISSION : KBUFFER;
                case MLAB -> emission ? MLAB_EMISSION : MLAB;
                case ABUFFER -> emission ? ABUFFER_EMISSION : ABUFFER;
            };
        }

        /**
         * Throws unless {@code pipeline} is an accumulate producer, the only stage insert replays.
         */
        static void requireStage(RenderPipeline pipeline) {
            if (stage(pipeline.getShaderDefines()) != OitMode.EVALUATE) {
                throw new IllegalStateException("Native OIT pipeline " + pipeline
                        + " is not an accumulate producer");
            }
        }
    }

    private record ShaderKey(Identifier id, ShaderType type) {
    }
}
