package dev.engine_room.flywheel.iris.compile;

import com.google.common.primitives.Ints;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.InterfaceBlockDeclaration;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.minecraft.resources.Identifier;
#if MC >= 26.3
import net.irisshaders.iris.shaderpack.texture.TextureStage;
#endif
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Pack {@code gbuffers_terrain} -> Iris {@code patchSodium} -> the engine's MDI draw.
 * <p>
 * The patched stage is nearly self-sufficient: it declares Sodium's vertex inputs itself (bound by element name
 * from the live {@code VertexFormat}), and its {@code _draw_id} / {@code _get_draw_translation} come from
 * {@code a_LightAndData[3]} with the same section packing the engine uses. Only the two PER-REGION uniforms need
 * bridging, and they cannot stay uniforms: one MDI call spans every visible region, so they are demoted to globals
 * the prologue fills from the engine's region buffer.
 */
final class GuestTerrainShaders {
    // The synthetic native UBO keeps its members private; the patched pack owns its global identifiers.
    #if MC >= 26.3
    static final String GLOBALS_BLOCK = """
            layout(std140) uniform iris_Globals {
                ivec3 CameraBlockPos;
                float GlintAlpha;
                vec3 CameraOffset;
                float GameTime;
                vec2 ScreenSize;
                int MenuBlurRadius;
                int UseRgss;
            } _flw_terrainGlobals;
            """;
    #else
    static final String GLOBALS_BLOCK = """
            layout(std140) uniform iris_Globals {
                ivec3 CameraBlockPos;
                vec3 CameraOffset;
                vec2 ScreenSize;
                float GlintAlpha;
                float GameTime;
                int MenuBlurRadius;
                int UseRgss;
            } _flw_terrainGlobals;
            """;
    #endif
    // Sodium's clock and section timestamps share a per-region epoch, including across one MDI call.
    static final String REGION_OFFSET = #if MC >= 26.3 "iris_RegionOffset" #else "u_RegionOffset" #endif;
    static final String REGION_ID = #if MC >= 26.3 "iris_RegionID" #else "u_RegionID" #endif;
    static final String REGION_TIME = #if MC >= 26.3 "iris_CurrentTime" #else "u_CurrentTime" #endif;
    static final List<String> REGION_UNIFORMS = List.of(REGION_OFFSET, REGION_ID, REGION_TIME);
    static final String REGION_TIME_BLOCK = """
            layout(std430, binding = %d) restrict readonly buffer _flw_RegionTimeBuf {
                int _flw_regionTime[];
            };
            """.formatted(GuestTerrainGate.REGION_TIME_BINDING);
    // Mojang's Globals UBO reaches a guest program under Iris's name: GuestProgram.iris$getBlockIndex maps
    // Globals -> iris_Globals, so declaring "Globals" here would never be bound. Declared only when the patched
    // stage did not already declare it, since two declarations of one block fail to link.
    private static final String IRIS_GLOBALS = "iris_Globals";
    private static final SourceComponent ALBEDO_PROTOTYPE = new ShaderAssembly.RawSource("terrain overlay prototype",
            "vec4 _flw_terrainAlbedo(vec4 color);\n");
    private static final String PROLOGUE_HEAD = """
            uniform ivec3 _flw_sodiumCameraInt;
            uniform vec3 _flw_sodiumCameraFrac;
            layout(std430, binding = 10) restrict readonly buffer _flw_RegionInputBuf {
                uvec4 _flw_regionInput[];
            };
            """;

    // Only the uniforms this Iris build actually injected are assigned; the region offset is load-bearing.
    private static final Map<String, String> REGION_ASSIGNMENTS = Map.of(REGION_OFFSET,
            REGION_OFFSET + " = vec3(_flw_regionOrigin * 16 - _flw_sodiumCameraInt) - _flw_sodiumCameraFrac;",
            REGION_ID, REGION_ID + " = _flw_region.z;",
            REGION_TIME, REGION_TIME + " = _flw_regionTime[gl_BaseInstanceARB];");

    private static final SingleASTTransformer<JobParameters> TRANSFORMER = GuestShaders.versionedTransformer();
    private static final SingleASTTransformer<JobParameters> ALBEDO_TRANSFORMER = GuestShaders.versionedTransformer();
    private static final SingleASTTransformer<JobParameters> GEOMETRY_TRANSFORMER = GuestShaders.versionedTransformer();
    private static final Set<String> SAMPLES = Set.of("texture", "textureLod", "textureGrad", "textureOffset",
            "textureLodOffset", "textureGradOffset", "textureProj", "textureProjLod", "textureProjGrad",
            "textureProjOffset", "textureProjLodOffset", "textureProjGradOffset", "texelFetch", "texelFetchOffset");
    // Iris rewrites clip z before each emit; xyw identify the input vertex an emitted one passes through.
    private static final String GEOMETRY_FORWARD = """
            void _flw_terrainEmitVertex() {
                int nearest = 0;
                float best = distance(gl_Position.xyw, gl_in[0].gl_Position.xyw);
                for (int vertex = 1; vertex < gl_in.length(); vertex++) {
                    float candidate = distance(gl_Position.xyw, gl_in[vertex].gl_Position.xyw);
                    if (candidate < best) {
                        best = candidate;
                        nearest = vertex;
                    }
                }
                _flw_terrainPosition = _flw_terrainVertexPosition[nearest];
                _flw_terrainReceiver = _flw_terrainVertexReceiver[nearest];
                EmitVertex();
            }
            """;

    static {
        TRANSFORMER.setTransformation(GuestTerrainShaders::demoteRegionUniforms);
        ALBEDO_TRANSFORMER.setTransformation(GuestTerrainShaders::wrapAlbedo);
        GEOMETRY_TRANSFORMER.setTransformation(GuestTerrainShaders::forwardOverlay);
    }

    // Render thread only: the transformations report through here.
    private static @Nullable List<String> lastDemoted;
    private static String albedoEntry = "main";
    private static int lastWrapped;
    private static boolean lastStreams;

    private GuestTerrainShaders() {
    }

    /**
     * Same terrain body as {@link #build}, wrapped in an OIT producer: the pack's fragment keeps its own shading
     * and its outputs become globals the generated main accumulates from. No contract is involved -- the Sodium
     * patch leaves the stage self-sufficient, exactly as it does for the opaque terrain program.
     */
    static Stages buildOit(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha,
                           int[] sourceTargets, GuestShaders.OitSpec spec, List<Identifier> overlays) {
        Map<PatchShaderType, String> patched = patch(pipeline, source, alpha, false, true);
        String vertex = TRANSFORMER.transform(shift(patched.get(PatchShaderType.VERTEX)));
        List<String> demoted = Objects.requireNonNull(lastDemoted);
        lastDemoted = null;

        GuestShaders.OitFragment fragment = GuestShaders.demoteForOit(shift(patched.get(PatchShaderType.FRAGMENT)));
        String geometry = shift(patched.get(PatchShaderType.GEOMETRY));
        Consumer<Compilation> library = GuestOitCodegen.producerLibrary(spec, remapOutputs(source.getName(),
                sourceTargets, spec.drawBuffers(), fragment.outputs()));
        Fusion fusion = fuse(source, geometry, fragment.source(), "_flw_irisMain", overlays, true, library);
        return new Stages(vertexWithPrologue(vertex, demoted, true, fusion != null, geometry != null),
                packStage(source, fusion == null ? geometry : fusion.geometry()), fusion == null
                ? GuestShaders.stage(ShaderAssembly.NO_EXTRA, List.of(), source.getName(), fragment.source(), library)
                : fusion.fragment());
    }

    static Map<Integer, String> remapOutputs(String program, int[] sourceTargets, int[] sharedTargets,
                                             Map<Integer, String> outputs) {
        if (sourceTargets.length != sharedTargets.length) {
            throw incompatibleTargets(program, sourceTargets, sharedTargets);
        }
        Map<Integer, String> mapped = new HashMap<>();
        for (int slot = 0; slot < sourceTargets.length; slot++) {
            int sharedSlot = Ints.indexOf(sharedTargets, sourceTargets[slot]);
            if (sharedSlot < 0 || mapped.containsKey(sharedSlot)) {
                throw incompatibleTargets(program, sourceTargets, sharedTargets);
            }
            String output = outputs.get(slot);
            if (output == null) {
                throw new IllegalStateException("Terrain OIT program " + program + " declares colortex"
                        + sourceTargets[slot] + " at output location " + slot + " but has no fragment output there");
            }
            mapped.put(sharedSlot, output);
        }
        return mapped;
    }

    private static IllegalStateException incompatibleTargets(String program, int[] sourceTargets, int[] sharedTargets) {
        return new IllegalStateException("Terrain OIT program " + program + " writes colortex targets "
                + Arrays.toString(sourceTargets) + ", but the shared translucent contract writes "
                + Arrays.toString(sharedTargets) + "; both producers must write the same target set");
    }

    /**
     * {@code translucent}: the water program, which Iris 1.12.4 discards behind vanilla's water mask (boat interiors);
     * guest programs bind the mask through Iris's level samplers.
     */
    static Map<PatchShaderType, String> patch(IrisRenderingPipeline pipeline, ProgramSource source,
                                              AlphaTest alpha, boolean shadow, boolean translucent) {
        return TransformPatcher.patchSodium(source.getName(), source.getVertexSource().orElseThrow(),
                source.getGeometrySource().orElse(null), source.getTessControlSource().orElse(null),
                source.getTessEvalSource().orElse(null), source.getFragmentSource().orElseThrow(), alpha,
                pipeline.getTextureMap(),
                #if MC >= 26.3
                pipeline.getTextureOverrides(TextureStage.GBUFFERS_AND_SHADOW),
                #endif
                shadow #if MC >= 26.4 , translucent #endif);
    }

    /**
     * {@code translucent}: the water program, as in {@link #patch}; overlays compose with coverage (its deferred
     * capture).
     */
    static Stages build(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha, boolean shadow,
                        List<Identifier> overlays, boolean translucent) {
        Map<PatchShaderType, String> patched = patch(pipeline, source, alpha, shadow, translucent);

        // A pack's own storage buffers would otherwise sit on the engine's bindings (0..7) and terrain's own
        // region/fade buffers (10, 11); GuestSsbos rebinds them at the shifted slots for the draw.
        String vertex = TRANSFORMER.transform(shift(patched.get(PatchShaderType.VERTEX)));
        List<String> demoted = Objects.requireNonNull(lastDemoted);
        lastDemoted = null;
        String geometry = shift(patched.get(PatchShaderType.GEOMETRY));
        String fragment = shift(patched.get(PatchShaderType.FRAGMENT));
        Fusion fusion = fuse(source, geometry, fragment, "main", overlays, translucent, ShaderAssembly.NO_EXTRA);
        return new Stages(vertexWithPrologue(vertex, demoted, false, fusion != null, geometry != null),
                packStage(source, fusion == null ? geometry : fusion.geometry()),
                fusion == null ? packStage(source, fragment) : fusion.fragment());
    }

    private static @Nullable String packStage(ProgramSource source, @Nullable String stage) {
        return stage == null ? null : GuestShaders.stage(ShaderAssembly.NO_EXTRA, List.of(), source.getName(), stage,
                null);
    }

    /**
     * Overlays shade the pack's albedo samples, so the pack's own lighting, G-buffer encoding and layer capture
     * consume them. {@code library} follows the fused fragment; {@code null} = program left unfused.
     */
    static @Nullable Fusion fuse(ProgramSource source, @Nullable String geometry, String fragment, String entry,
                                 List<Identifier> overlays, boolean translucent, Consumer<Compilation> library) {
        if (overlays.isEmpty()) return null;
        if (geometry != null) {
            geometry = GEOMETRY_TRANSFORMER.transform(geometry);
            if (lastStreams) {
                skipOverlays(source, "geometry stage emits to vertex streams");
                return null;
            }
        }
        albedoEntry = entry;
        String wrapped = ALBEDO_TRANSFORMER.transform(fragment);
        if (lastWrapped == 0) {
            skipOverlays(source, "no albedo sample");
            return null;
        }
        List<SourceComponent> overlay = new ArrayList<>(TerrainOverlayPipelines.prelude(overlays, "0.0"));
        overlay.add(new ShaderAssembly.RawSource("terrain overlay albedo", """
                vec4 _flw_terrainAlbedo(vec4 color) {
                    return %s(color);
                }
                void %s() {
                    _flw_terrainPrepare();
                    _flw_terrainBase();
                }
                """.formatted(translucent ? "_flw_terrainShade" : "_flw_terrainShadeOpaque", entry)));
        Consumer<Compilation> components = ctx -> ShaderAssembly.appendComponents(ctx, overlay);
        return new Fusion(geometry, GuestShaders.stage(ShaderAssembly.NO_EXTRA, List.of(ALBEDO_PROTOTYPE),
                source.getName(), wrapped, components.andThen(library)));
    }

    private static void wrapAlbedo(TranslationUnit tree, Root root) {
        Set<String> samplers = new HashSet<>();
        for (ExternalDeclaration external : tree.getChildren()) {
            if (!(external instanceof DeclarationExternalDeclaration declaration)
                    || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                    || !hasStorage(typed.getType().getTypeQualifier(), StorageQualifier.StorageType.UNIFORM)
                    || !ASTPrinter.printSimple(typed.getType().getTypeSpecifier()).strip().equals("sampler2D")) {
                continue;
            }
            for (DeclarationMember member : typed.getMembers()) {
                if (GuestShaders.ALBEDO.contains(member.getName().getName())) samplers.add(member.getName().getName());
            }
        }
        List<FunctionCallExpression> calls = root.nodeIndex.getStream(FunctionCallExpression.class)
                                                           .filter(call -> call.getFunctionName() != null && SAMPLES.contains(
                                                                   call.getFunctionName().getName())
                                                                   && !call.getParameters().isEmpty()
                                                                   && call.getParameters()
                                                                          .getFirst() instanceof ReferenceExpression reference
                                                                   && samplers.contains(
                                                                   reference.getIdentifier().getName()))
                                                           .toList();
        for (FunctionCallExpression call : calls) {
            var wrapper = (FunctionCallExpression) ALBEDO_TRANSFORMER.parseExpression(root,
                    "_flw_terrainAlbedo(_flw_terrainSample)");
            call.replaceBy(wrapper);
            wrapper.getParameters().getFirst().replaceByAndDelete(call);
        }
        lastWrapped = calls.size();
        if (!calls.isEmpty()) root.rename(albedoEntry, "_flw_terrainBase");
    }

    private static void forwardOverlay(TranslationUnit tree, Root root) {
        lastStreams = root.identifierIndex.has("EmitStreamVertex");
        root.rename("EmitVertex", "_flw_terrainEmitVertex");
        tree.parseAndInjectNodes(GEOMETRY_TRANSFORMER, ASTInjectionPoint.BEFORE_DECLARATIONS, Stream.of(
                "in vec3 _flw_terrainVertexPosition[];", "flat in uint _flw_terrainVertexReceiver[];",
                "out vec3 _flw_terrainPosition;", "flat out uint _flw_terrainReceiver;"));
        tree.parseAndInjectNode(GEOMETRY_TRANSFORMER, ASTInjectionPoint.BEFORE_FUNCTIONS,
                "void _flw_terrainEmitVertex();");
        // Input arrays take a variable index only after the input primitive layout, which a pack may declare after
        // its first function.
        tree.parseAndInjectNode(GEOMETRY_TRANSFORMER, ASTInjectionPoint.END, GEOMETRY_FORWARD);
    }

    static void skipOverlays(ProgramSource source, String reason) {
        FlwBackend.LOGGER.warn("Terrain overlays skip shaderpack program {}: {}", source.getName(), reason);
    }

    private static @Nullable String shift(@Nullable String stage) {
        return GuestShaders.shiftBufferBindings(stage, GuestSsbos.TERRAIN_BINDING_OFFSET);
    }

    private static String vertexWithPrologue(String vertex, List<String> demoted, boolean oit, boolean overlay,
                                             boolean geometry) {
        StringBuilder main = new StringBuilder(overlay ? "void _flw_terrainVertexBase() {\n" : "void main() {\n");
        main.append("""
                    uvec4 _flw_region = _flw_regionInput[gl_BaseInstanceARB];
                    ivec3 _flw_regionOrigin = _flw_unpackRegionOrigin(_flw_region);
                """);
        for (String name : demoted) {
            main.append("    ")
                .append(REGION_ASSIGNMENTS.get(name))
                .append('\n');
        }
        main.append("    _flw_irisMain();\n");
        // Not inverse clip: pack projection, jitter and Iris's z rewrite vary.
        if (overlay) main.append("    _flw_terrainBasePosition = getVertexPosition().xyz;\n");
        if (oit) {
            // clip.w == -viewZ for the projection Sodium builds, so the OIT library's linear depth
            // needs no inverse.
            main.append("    _flw_oitViewZ = -gl_Position.w;\n");
        }
        main.append("}\n");
        List<SourceComponent> parts = new ArrayList<>();
        if (!vertex.contains(IRIS_GLOBALS)) parts.add(new ShaderAssembly.RawSource("terrain globals", GLOBALS_BLOCK));
        parts.add(new ShaderAssembly.RawSource("terrain region bridge", PROLOGUE_HEAD));
        if (demoted.contains(REGION_TIME)) {
            parts.add(new ShaderAssembly.RawSource("terrain region clock", REGION_TIME_BLOCK));
        }
        if (oit) parts.add(new ShaderAssembly.RawSource("terrain view depth", "out float _flw_oitViewZ;\n"));
        if (overlay) {
            parts.add(new ShaderAssembly.RawSource("terrain overlay position", "vec3 _flw_terrainBasePosition;\n"));
        }
        parts.add(new ShaderAssembly.RawSource("terrain entry", main.toString()));
        if (overlay) parts.addAll(TerrainOverlayPipelines.vertexTail());
        return GuestShaders.stage(ctx -> {
            ctx.requireExtension("GL_ARB_shader_draw_parameters");
            if (!overlay) return;
            ctx.define("_FLW_TERRAIN_BASE_POSITION");
            if (geometry) {
                ctx.define("_flw_terrainPosition", "_flw_terrainVertexPosition");
                ctx.define("_flw_terrainReceiver", "_flw_terrainVertexReceiver");
            }
        }, List.of(FlwPrograms.SOURCES.get(ResourceUtil.rl("internal/terrain_region_input.glsl"))),
                "pack terrain vertex", vertex, ctx -> ShaderAssembly.appendComponents(ctx, parts));
    }

    #if MC >= 26.3
    static void unpackSodiumRegionBlock(SingleASTTransformer<JobParameters> parser, TranslationUnit tree) {
        for (var external : List.copyOf(tree.getChildren())) {
            if (!(external instanceof DeclarationExternalDeclaration declaration)
                    || !(declaration.getDeclaration() instanceof InterfaceBlockDeclaration block)
                    || !block.getBlockName().getName().equals("iris_SodiumPushConstants")) continue;
            if (block.getVariableName() != null || block.getArraySpecifier() != null) {
                throw new IllegalStateException("Instanced Sodium region block cannot span engine regions");
            }
            // 26.3: Iris's per-draw UBO becomes per-region globals in the existing MDI and mesh bridges.
            int position = tree.getChildren().indexOf(external);
            for (var member : block.getStructBody().getMembers()) {
                tree.getChildren().add(position++, parser.parseExternalDeclaration(tree.getRoot(),
                        "uniform " + ASTPrinter.printSimple(member)));
            }
            external.detachAndDelete();
        }
    }
    #endif

    private static void demoteRegionUniforms(TranslationUnit tree, Root root) {
        #if MC >= 26.3
        unpackSodiumRegionBlock(TRANSFORMER, tree);
        #endif
        List<String> demoted = new ArrayList<>();
        for (ExternalDeclaration external : tree.getChildren()) {
            if (!(external instanceof DeclarationExternalDeclaration declaration)
                    || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                    || typed.getMembers()
                            .size() != 1) {
                continue;
            }
            String name = typed.getMembers()
                               .getFirst()
                               .getName()
                               .getName();
            TypeQualifier qualifier = typed.getType()
                                           .getTypeQualifier();
            if (REGION_UNIFORMS.contains(name) && hasStorage(qualifier, StorageQualifier.StorageType.UNIFORM)) {
                typed.getType()
                     .setTypeQualifier(null);
                demoted.add(name);
            }
        }
        if (!demoted.contains(REGION_OFFSET)) {
            throw new IllegalStateException("Sodium patch declared no " + REGION_OFFSET + " uniform to bridge");
        }
        lastDemoted = demoted;
        root.rename("main", "_flw_irisMain");
    }

    private static boolean hasStorage(@Nullable TypeQualifier qualifier, StorageQualifier.StorageType type) {
        return qualifier != null && qualifier.getParts()
                                             .stream()
                                             .anyMatch(part -> part instanceof StorageQualifier storage
                                                     && storage.storageType == type);
    }

    record Stages(String vertex, @Nullable String geometry, String fragment) {
    }

    record Fusion(@Nullable String geometry, String fragment) {
    }
}
