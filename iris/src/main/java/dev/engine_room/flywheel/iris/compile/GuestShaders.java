package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.CutoutShader;
import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.material.WriteMask;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.component.BufferTextureInstanceComponent;
import dev.engine_room.flywheel.backend.compile.component.HeapComponent;
import dev.engine_room.flywheel.backend.compile.component.InstanceStructComponent;
import dev.engine_room.flywheel.backend.compile.component.SsboInstanceComponent;
import dev.engine_room.flywheel.backend.compile.component.StructComponent;
import dev.engine_room.flywheel.backend.compile.component.UberInstanceComponent;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.far.FarStaticDraw;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.gl.GlBindlessTable;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.iris.compile.patches.ContractPatches;
import dev.engine_room.flywheel.iris.compile.patches.DeferredOitProfile;
import dev.engine_room.flywheel.iris.compile.patches.OrderedBillboardCapture;
import dev.engine_room.flywheel.iris.compile.patches.SortedBillboardBlend;
import dev.engine_room.flywheel.iris.compile.patches.GuestLodOcclusion;
import dev.engine_room.flywheel.iris.compile.patches.SundialTranslucent;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import dev.engine_room.flywheel.lib.material.CutoutShaders;
import dev.engine_room.flywheel.lib.material.FogShaders;
import dev.engine_room.flywheel.lib.material.LightShaders;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.Version;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.InterfaceBlockDeclaration;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.declaration.VariableDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.Expression;
import io.github.douira.glsl_transformer.ast.node.expression.LiteralExpression;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.ArrayAccessExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.BinaryExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.LessThanExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.GroupingExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.MemberAccessExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.NegationExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.statement.selection.SelectionStatement;
import io.github.douira.glsl_transformer.ast.node.statement.terminal.DiscardStatement;
import io.github.douira.glsl_transformer.ast.node.type.initializer.ExpressionInitializer;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.*;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.print.PrintType;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.query.RootSupplier;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.gl.blending.AlphaTests;
import net.irisshaders.iris.gl.state.ShaderAttributeInputs;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.shaderpack.properties.PackDirectives;
#if MC >= 26.3
import net.irisshaders.iris.shaderpack.texture.TextureStage;
#endif
import net.irisshaders.iris.vertices.IrisVertexFormats;
import net.irisshaders.iris.vertices.ExtendedDataHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Render-thread transforms; resource warmup clears memos.
 */
public final class GuestShaders {
    static final String[] ATTRIBUTES = {"_flw_aPosition", "_flw_aColor", "_flw_aTexCoord", "_flw_aOverlay",
            "_flw_aLight", "_flw_aNormal", "_flw_aIrisEntity", "_flw_aMidTexCoord", "_flw_aTangent", "_flw_aMidBlock",
            "_flw_aFaceNormal"};

    private static final Identifier HEADER = ResourceUtil.rl("iris/guest_header.vert");
    private static final Identifier VERTEX_LIGHT_HEADER = ResourceUtil.rl("iris/guest_vertex_light_header.vert");
    private static final Identifier VERTEX_LIGHT = ResourceUtil.rl("iris/guest_vertex_light.vert");
    private static final Identifier INSTANCING = ResourceUtil.rl("iris/guest_instancing.vert");
    private static final Identifier INDIRECT = ResourceUtil.rl("iris/guest_indirect.vert");
    private static final Identifier SORTED_BLEND_VERTEX = ResourceUtil.rl("iris/sorted_billboard_gate.vert");
    private static final Identifier DRAW_COMMAND = ResourceUtil.rl("internal/indirect/draw_command.glsl");
    private static final Identifier MATRICES = ResourceUtil.rl("internal/indirect/matrices.glsl");
    private static final Identifier CONTRACT_HEADER = ResourceUtil.rl("iris/guest_contract_header.frag");
    private static final Identifier CONTRACT = ResourceUtil.rl("iris/guest_contract.frag");
    private static final Identifier CONTRACT_GEOMETRY = ResourceUtil.rl("iris/guest_contract_geom.glsl");
    private static final Identifier DIFFUSE = ResourceUtil.rl("internal/diffuse.glsl");
    private static final Identifier INSTANCING_LIGHT = ResourceUtil.rl("internal/instancing/light.glsl");
    private static final Identifier INDIRECT_LIGHT = ResourceUtil.rl("internal/indirect/light.glsl");
    private static final SourceComponent CONTRACT_PROTOTYPE = new ShaderAssembly.RawSource("guest contract prototypes",
            "void clrwl_computeFragment(vec4 sampleColor, out vec4 fragColor, out vec2 fragLight, out float ao, "
                    + "out vec4 fragOverlay);\nbool _flw_isUnlit();\nfloat _flw_unlitCardinalFactor();\nbool _flw_hasFog();\n"
                    + "float _flw_emissionCoverage();\nbool _flw_borrowedBlock();\n"
                    // Colorwheel's fragment vertex inputs: pack code precedes the library's ClrwlVertexData block.
                    + "vec4 _flw_clrwlVertexPos();\nvec4 _flw_clrwlVertexColor();\nvec2 _flw_clrwlVertexTexCoord();\n"
                    + "ivec2 _flw_clrwlVertexOverlay();\nvec2 _flw_clrwlVertexLight();\nvec3 _flw_clrwlVertexNormal();\n");
    private static final Consumer<Compilation> CONTRACT_VERTEX_INPUTS = ctx -> {
        ctx.define("clrwl_vertexPos", "_flw_clrwlVertexPos()");
        ctx.define("clrwl_vertexColor", "_flw_clrwlVertexColor()");
        ctx.define("clrwl_vertexTexCoord", "_flw_clrwlVertexTexCoord()");
        ctx.define("clrwl_vertexOverlay", "_flw_clrwlVertexOverlay()");
        ctx.define("clrwl_vertexLight", "_flw_clrwlVertexLight()");
        ctx.define("clrwl_vertexNormal", "_flw_clrwlVertexNormal()");
    };
    // Super Resolution's Iris extension: this frame's minus the previous frame's view position.
    static final String VELOCITY = "at_velocity";
    // Lets glsl-transformer parse a bare snippet.
    static final String PARSE_HEADER = "#version 460\n";
    // Entity shadows recycle their block-aligned quads across blocks: no motion of their own.
    static final Set<InstanceType<?>> STATIC_GEOMETRY = Set.of(InstanceTypes.SHADOW);
    private static final Pattern STORAGE_BLOCK = Pattern.compile("\\bbuffer\\b");

    private static final Map<String, String> INPUT_SOURCES = Map.ofEntries(
            Map.entry("iris_Position", "vec4(flw_vertexPos.xyz, 1.0)"),
            Map.entry("iris_Color", "_flw_guestColor()"),
            Map.entry("iris_Normal", "vec4(_flw_guestIrisNormal(), 0.0)"),
            Map.entry("iris_UV0", "vec4(flw_vertexTexCoord, 0.0, 1.0)"),
            Map.entry("iris_UV1", "ivec4(flw_vertexOverlay, 0, 0)"),
            Map.entry("iris_UV2", "vec4(round(flw_vertexLight * 256.0), 0.0, 1.0)"),
            Map.entry("iris_Entity", "_flw_guestIrisEntity()"),
            Map.entry("iris_LineWidth", "vec4(1.0)"),
            Map.entry("mc_Entity", "ivec4(_flw_guestMcEntity(), 0, 1)"),
            Map.entry("mc_midTexCoord", "vec4(_flw_irisMidTexCoord, 0.0, 1.0)"),
            Map.entry("at_tangent", "_flw_guestTangent()"),
            Map.entry("at_midBlock", "_flw_irisMidBlock"),
            Map.entry(VELOCITY, "_flw_guestVelocity"));
    // The particle hand-off's colour input is white: GuestParticleFlatten.VERTEX_OUTPUTS carry the cloudlet's.
    private static final Map<String, String> HANDOFF_INPUT_SOURCES = withInput(INPUT_SOURCES, "iris_Color", "1.0");
    private static final List<String> PROXY_INPUTS = List.of("mc_midTexCoord", "at_tangent", "at_midBlock");
    static final Set<String> ALBEDO = Set.of("tex", "texture", "gtexture", "u_MainSampler");
    static final Set<String> ALBEDO_SAMPLES = Set.of("texture", "textureLod", "textureGrad", "textureProj",
            "textureProjLod", "textureProjGrad", "texelFetch", "texelFetchOffset", "textureOffset", "textureLodOffset",
            "textureGradOffset", "textureProjOffset", "textureProjLodOffset", "textureProjGradOffset");
    private static final String ALBEDO_SOURCE = "sampler2D(_flw_textureHandles[_flw_guestTexSlot])";
    private static final Map<String, String> ALBEDO_UNIFORMS = Map.of(
            "atlasSize", "_flw_guestTextureInfo[_flw_guestTexSlot * 2u].xy",
            "gtextureSize", "_flw_guestTextureInfo[_flw_guestTexSlot * 2u].zw",
            "gtextureId", "_flw_guestTextureInfo[_flw_guestTexSlot * 2u + 1u].x");

    private static final ShaderAttributeInputs INPUTS = new ShaderAttributeInputs(IrisVertexFormats.ENTITY, false,
            false, false, false, false);
    private static final ShaderAttributeInputs GLINT_INPUTS = new ShaderAttributeInputs(
            DefaultVertexFormat.POSITION_TEX,
            false, false, true, false, false);

    private static final Pattern VERSION_LINE = Pattern.compile("#version\\s+(\\d+)[^\\n]*\\n");
    private static final Pattern EARLY_CAPTURE = Pattern.compile(
            "layout\\s*\\(\\s*early_fragment_tests\\s*\\)\\s*in\\s*;");
    private static final Set<String> LATE_CAPTURES = ConcurrentHashMap.newKeySet();

    private static final SingleASTTransformer<JobParameters> TRANSFORMER = versionedTransformer();
    private static final SingleASTTransformer<JobParameters> FRAGMENT_TRANSFORMER = versionedTransformer();
    private static final Map<TextPair, String> ADAPTED = new HashMap<>();
    private static final Map<String, String> CHUNK_FADE = new HashMap<>();
    private static final Map<PackEdits, String> EDITED = new HashMap<>();
    private static final Map<String, String> SHIFTED = new HashMap<>();
    private static final Map<String, Rewritten> REWRITTEN = new HashMap<>();
    private static final Map<TextPair, Bindless> BINDLESS = new HashMap<>();
    private static final Map<TextPair, String> CUTOUT = new HashMap<>();
    private static final Map<TextPair, String> CLIP_GEOMETRY = new HashMap<>();
    private static final Map<String, OitFragment> DEMOTED = new HashMap<>();
    private static @Nullable VertexInterface lastInterface;
    private static @Nullable Map<Integer, String> lastOutputs;

    static {
        TRANSFORMER.setTransformation((TranslationUnit tree, Root root) -> lastInterface = rewriteInputs(tree, root));
        FRAGMENT_TRANSFORMER.setTransformation(
                (TranslationUnit tree, Root root) -> lastOutputs = demoteOutputs(tree, root));
    }

    private GuestShaders() {
    }

    /**
     * A guest stage, all through one compilation: the host's GLSL version, then {@code directives}, {@code before},
     * the Iris-transformed pack stage {@code pack} (version dropped, extensions hoisted), and the components
     * {@code after} appends ({@code null}: none). Library renames pack code must not see are positional defines
     * inside those components.
     */
    static String stage(Consumer<Compilation> directives, List<SourceComponent> before, String name, String pack,
                        @Nullable Consumer<Compilation> after) {
        Compilation ctx = compilation(directives);
        ShaderAssembly.appendComponents(ctx, before);
        ctx.appendHostStage(new ShaderAssembly.RawSource(name, pack));
        if (after != null) library(ctx, after);
        return ctx.assembledSource();
    }

    /**
     * An engine-only stage of a guest program.
     */
    static String engineStage(Consumer<Compilation> components) {
        Compilation ctx = compilation(ShaderAssembly.NO_EXTRA);
        library(ctx, components);
        return ctx.assembledSource();
    }

    private static Compilation compilation(Consumer<Compilation> directives) {
        Compilation ctx = new Compilation();
        ctx.version(ShaderAssembly.glslVersion());
        #if MC >= 26.3
        ctx.define("_FLW_GUEST_FLAT_COEFFICIENTS");
        #endif
        directives.accept(ctx);
        return ctx;
    }

    // Positional, after the pack: Mellow and Bliss declare their own fma.
    private static void library(Compilation ctx, Consumer<Compilation> components) {
        if (ShaderAssembly.glslVersion().compareTo(GlslVersion.V400) < 0) {
            ctx.appendComponent(new ShaderAssembly.RawSource("fma polyfill", "#define fma(a, b, c) ((a) * (b) + (c))\n"));
        }
        components.accept(ctx);
    }

    static void requireSupportedStage(String label, @Nullable String stage) {
        if (stage == null) return;
        Matcher version = VERSION_LINE.matcher(stage);
        if (!version.find()) throw new IllegalStateException(label + " without #version");
        int required = Integer.parseInt(version.group(1));
        GlslVersion available = ShaderAssembly.glslVersion();
        if (required > available.version) {
            throw new BackendUnavailableException(label + " needs GLSL " + required + "; available " + available);
        }
    }

    /**
     * Raises a pack stage below GLSL 4.30, the far renderer's injected library level.
     */
    static void requireFarVersion(TranslationUnit tree) {
        if (tree.getVersionStatement().version.compareTo(Version.fromNumber(430)) < 0) {
            tree.getVersionStatement().version = Version.fromNumber(430);
        }
    }

    public static SingleASTTransformer<JobParameters> versionedTransformer() {
        SingleASTTransformer<JobParameters> transformer = new SingleASTTransformer<>() {
            @Override
            public TranslationUnit parseTranslationUnit(Root rootInstance, String input) {
                Matcher matcher = VERSION_LINE.matcher(input);
                if (!matcher.find()) {
                    throw new IllegalStateException("Iris output without #version");
                }
                getLexer().version = Version.fromNumber(Integer.parseInt(matcher.group(1)));
                return super.parseTranslationUnit(rootInstance, input);
            }
        };
        transformer.setRootSupplier(RootSupplier.PREFIX_UNORDERED_ED_EXACT);
        transformer.setPrintType(PrintType.SIMPLE);
        return transformer;
    }

    /**
     * How a pipeline drawing {@code source}'s guest light capture tests depth. Under early fragment tests ({@code
     * DeferredSources.earlyFragmentTests}) the live depth holds all the snapshot does, so the in-shader snapshot test
     * ({@code flw_captureTest}) compiles out. A pipeline writing depth through a program that may discard keeps late
     * tests (early ones would write that depth for discarded fragments too) and tests the seam's snapshot ({@code
     * CaptureSnapshot}) in the shader; so does one with an always-passing depth test.
     */
    enum Capture {
        EARLY,
        SNAPSHOT,
        TESTED,
        LATE
    }

    static boolean capturesLight(ProgramSource source) {
        return source.getFragmentSource().orElseThrow().contains("flw_captureLight(");
    }

    static Capture capture(ProgramSource source, ProgramKey key, boolean depthWrite, boolean depthTested,
                           String pipeline) {
        if (!capturesLight(source)) return Capture.EARLY;
        String fragment = source.getFragmentSource().orElseThrow();
        boolean early = EARLY_CAPTURE.matcher(fragment).find();
        if (early && depthWrite && (key.cutout() != CutoutShaders.OFF || fragment.contains("discard"))) {
            if (LATE_CAPTURES.add(pipeline)) {
                FlwBackend.LOGGER.debug("{} writes depth and may discard; {} captures light under late depth tests",
                        pipeline, source.getName());
            }
            return Capture.LATE;
        }
        return early && depthTested ? Capture.EARLY : Capture.TESTED;
    }

    record DepthState(DepthTest test, WriteMask mask) {
        Material apply(Material material) {
            return SimpleMaterial.builder().copyFrom(material).depthTest(test).writeMask(mask);
        }
    }

    private static final DepthState[] COLOR_STATES = {
            new DepthState(DepthTest.LEQUAL, WriteMask.COLOR_DEPTH), new DepthState(DepthTest.LEQUAL, WriteMask.COLOR),
            new DepthState(DepthTest.ALWAYS, WriteMask.COLOR_DEPTH), new DepthState(DepthTest.ALWAYS, WriteMask.COLOR)
    };
    private static final DepthState[] DEPTH_ONLY_STATES = {
            new DepthState(DepthTest.LEQUAL, WriteMask.DEPTH), new DepthState(DepthTest.ALWAYS, WriteMask.DEPTH)
    };

    /** All depth classes {@link #capture} tells apart for this registered variant. */
    static DepthState[] depthStates(Material material) {
        return material.writeMask().color() ? COLOR_STATES : DEPTH_ONLY_STATES;
    }

    /**
     * {@code contract}: Colorwheel {@code clrwl_computeFragment} interface.
     */
    /**
     * {@code glyph}: R8 font coverage sampled as white RGB, red alpha (GuestGlyphAlbedo). {@code null}: an Iris 1.12
     * table variant ({@link ProgramKey#withBindless}) whose pack albedo {@link GuestAlbedoTable} cannot convert.
     */
    static @Nullable Stages build(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha,
                                  ProgramKey key, boolean contract, @Nullable OitSpec oit, boolean glyph,
                                  Capture capture) {
        return build(pipeline, source, alpha, key, contract, oit, false, glyph, capture);
    }

    static @Nullable Stages build(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha,
                                  ProgramKey key, boolean contract, @Nullable OitSpec oit, boolean visibleInstances,
                                  boolean glyph, Capture capture) {
        return build(pipeline, source, alpha, key, contract, oit, visibleInstances, glyph, capture, false);
    }

    static Stages buildStaticShadow(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha,
                                    ProgramKey key, boolean contract) {
        return build(pipeline, source, alpha, key, contract, null, false, false, Capture.EARLY, true);
    }

    private static @Nullable Stages build(IrisRenderingPipeline pipeline, ProgramSource source, AlphaTest alpha,
                                          ProgramKey key, boolean contract, @Nullable OitSpec oit,
                                          boolean visibleInstances, boolean glyph, Capture capture,
                                          boolean staticGeometry) {
        String packFragment = source.getFragmentSource().orElseThrow();
        String packVertex = source.getVertexSource().orElseThrow();
        boolean adapted = packFragment.contains(ContractPatches.NATIVE_TRANSLUCENT)
                || packFragment.contains(ContractPatches.NATIVE_SHADOW_TRANSLUCENT)
                || packFragment.contains(ContractPatches.NATIVE_ADDITIVE);
        if (adapted) contract = false;
        if (contract && packFragment.contains(SundialTranslucent.MARKER)) {
            packFragment = ADAPTED.computeIfAbsent(new TextPair("fragment", source.getVertexSource().orElseThrow(),
                    packFragment), pair -> SundialTranslucent.adapt(pair.first(), pair.second()));
        }
        if (contract && packFragment.contains(SundialTranslucent.SHADOW_MARKER)) {
            packVertex = ADAPTED.computeIfAbsent(new TextPair("shadowVertex", packVertex, packFragment),
                    pair -> SundialTranslucent.shadowVertex(pair.first(), pair.second()));
        }
        GuestLodOcclusion.Source lod = key.role().shadow ? null : GuestLodOcclusion.source(pipeline);
        if (lod != null) {
            var pack = ((IrisRenderingPipelineAccessor) pipeline).flywheel$pack();
            var profile = pack.flywheel$deferredOit() != null ? pack.flywheel$deferredOit()
                    : pack.flywheel$forwardProfile();
            packFragment = GuestLodOcclusion.apply(packFragment, lod, pack.flywheel$nativeDepth(),
                    profile != null && profile.packed(), pipeline);
        }
        // Compat with Iris: virtual shadow names must satisfy its depth transform's shadow-name predicate.
        String transformName = key.role().shadow ? source.getName() + "_shadow" : source.getName();
        Map<PatchShaderType, String> patched = TransformPatcher.patchVanilla(transformName,
                packVertex, source.getGeometrySource().orElse(null),
                source.getTessControlSource().orElse(null), source.getTessEvalSource().orElse(null),
                packFragment, alpha, false, false, true,
                !contract && key.role() == PackRole.GLINT ? GLINT_INPUTS : INPUTS,
                pipeline.getTextureMap()
                #if MC >= 26.3 , pipeline.getTextureOverrides(TextureStage.GBUFFERS_AND_SHADOW) #endif);
        patched.forEach((stage, text) -> requireSupportedStage(source.getName() + "/" + stage, text));
        String patchedVertex = patched.get(PatchShaderType.VERTEX);
        String patchedFragment = edited(new PackEdits(patched.get(PatchShaderType.FRAGMENT),
                #if MC >= 26.3 false #else true #endif, capture == Capture.LATE,
                capture == Capture.TESTED || capture == Capture.LATE, key.role() == PackRole.ADDITIVE));
        String patchedGeometry = patched.get(PatchShaderType.GEOMETRY);
        String patchedTessControl = patched.get(PatchShaderType.TESS_CONTROL);
        String patchedTessEval = patched.get(PatchShaderType.TESS_EVAL);
        if (key.farLayer()) patchedFragment = FarLayerGuestShaders.fragment(patchedFragment);
        if (!contract && !adapted && alpha == AlphaTests.OFF && key.cutoutPredicate()
                && source.getDirectives().getAlphaTestOverride().isEmpty()) {
            patchedFragment = CUTOUT.computeIfAbsent(new TextPair("cutout",
                    FlwPrograms.SOURCES.get(Objects.requireNonNull(key.cutout()).source()).source(),
                    patchedFragment), pair -> cutout(pair.first(), pair.second()));
        }
        if (glyph) {
            patchedVertex = GuestGlyphAlbedo.patch(patchedVertex);
            patchedFragment = GuestGlyphAlbedo.patch(patchedFragment);
            if (patchedGeometry != null) patchedGeometry = GuestGlyphAlbedo.patch(patchedGeometry);
            if (patchedTessControl != null) patchedTessControl = GuestGlyphAlbedo.patch(patchedTessControl);
            if (patchedTessEval != null) patchedTessEval = GuestGlyphAlbedo.patch(patchedTessEval);
        }
        Map<String, String> albedo = Map.of();
        #if MC < 26.3
        if (key.bindless()) {
            Bindless converted = BINDLESS.computeIfAbsent(new TextPair("bindless", patchedVertex, patchedFragment),
                    pair -> bindless(pair.first(), pair.second()));
            patchedVertex = converted.vertex();
            patchedFragment = converted.fragment();
            albedo = converted.assignments();
        }
        #endif
        boolean particleHandoff = key.role() == PackRole.PARTICLES_FLATTEN || key.role() == PackRole.PARTICLES_HANDOFF;
        if (key.role() == PackRole.PARTICLES_FLATTEN) patchedFragment = GuestParticleFlatten.flatten(patchedFragment);
        if (key.role() == PackRole.PARTICLES_HANDOFF) {
            patchedFragment = GuestParticleFlatten.handoff(patchedFragment, key.alphaTest(), key.cutoutPredicate()
                            ? FlwPrograms.SOURCES.get(Objects.requireNonNull(key.cutout()).source()).source() : null,
                    #if MC >= 26.3 false #else GuestFlattenTarget.DEMOTE #endif);
        }
        if (particleHandoff) {
            albedo = new LinkedHashMap<>(albedo);
            albedo.put(GuestParticleFlatten.HANDOFF_COLOR, "_flw_guestColor()");
            albedo.put(GuestParticleFlatten.UV, "flw_vertexTexCoord");
            albedo.put(GuestParticleFlatten.ID, "float(gl_InstanceID)");
        }

        boolean shadow = key.role().shadow;
        Rewritten rewritten = REWRITTEN.computeIfAbsent(
                shiftBufferBindings(modelChunkFade(patchedVertex, shadow)), text -> {
                    String transformed = TRANSFORMER.transform(text);
                    VertexInterface rewrittenInputs = Objects.requireNonNull(lastInterface);
                    lastInterface = null;
                    return new Rewritten(transformed, rewrittenInputs);
                });
        String vertex = rewritten.source();
        VertexInterface inputs = rewritten.inputs();
        boolean velocity = inputs.types().containsKey(VELOCITY) && !shadow
                && #if MC >= 26.3 key.velocity() #else true #endif;
        boolean history = velocity && key.velocity();

        boolean frozen = staticGeometry || key.farLayer();
        // Frozen casters and retained layers carry no instance clip plane.
        int clipDistances = frozen ? 0 : key.clip().distances;
        boolean heapHistory = false;
        List<SourceComponent> body = new ArrayList<>();
        if (!frozen && key.indirect() && !key.crumbling()) {
            List<InstanceType<?>> types = InstanceTypeIds.snapshot().types();
            boolean structs = GuestHeap.fits(pipeline);
            body.add(FlwPrograms.SOURCES.get(DRAW_COMMAND));
            body.add(FlwPrograms.SOURCES.get(MATRICES));
            body.add(new UberInstanceComponent(types, FlwPrograms.SOURCES, structs));
            if (history) {
                body.add(UberInstanceComponent.history(types, BufferBindings.HISTORY_INSTANCE, STATIC_GEOMETRY, structs));
                heapHistory = structs && HeapComponent.readBy(types);
            }
        } else if (!frozen) {
            InstanceType<?> type = Objects.requireNonNull(key.type());
            heapHistory = history && !type.structs().isEmpty();
            body.addAll(StructComponent.of(type.structs(), HeapComponent.DRAW));
            body.add(new InstanceStructComponent(type));
            body.add(InstanceStructComponent.typeShader(type, FlwPrograms.SOURCES.get(type.vertexShader())));
            body.add(#if MC >= 26.3 new SsboInstanceComponent(type) #else key.indirect()
                    ? new SsboInstanceComponent(type) : new BufferTextureInstanceComponent(type) #endif);
            if (history) {
                body.add(#if MC >= 26.3 SsboInstanceComponent.history(type, BufferBindings.HISTORY_INSTANCE) #else key.indirect()
                        ? SsboInstanceComponent.history(type, BufferBindings.HISTORY_INSTANCE)
                        : BufferTextureInstanceComponent.history(type) #endif);
            }
        }
        if (!frozen) {
            body.add(FlwPrograms.SOURCES.get(key.materialVertex()));
            body.add(FlwPrograms.SOURCES.get(key.indirect() ? INDIRECT : INSTANCING));
        }

        boolean proxy = contract || PROXY_INPUTS.stream()
                                                .anyMatch(inputs.types()::containsKey);
        boolean emissive = key.role() == PackRole.ADDITIVE;
        String fragment = modelChunkFade(patchedFragment, shadow);
        if (key.sortedBlendPass() == SortedBlendPass.FAST) {
            fragment = SortedBillboardBlend.applyFastFragment(fragment);
        }
        fragment = shiftBufferBindings(fragment);
        if (key.sortedBlendPass() != SortedBlendPass.FAST
                && contract && key.type() == InstanceTypes.BILLBOARD && !shadow && key.oit() == null
                && source.getParent().flywheel$deferredOit() == DeferredOitProfile.ITERATION
                && ContractProgram.byName(source.getName()) == ContractProgram.GBUFFERS_UNLIT_TRANSLUCENT
                && OrderedBillboardCapture.enabled()) {
            fragment = OrderedBillboardCapture.apply(fragment);
        }
        OitFragment demoted = oit == null ? null : demoteForOit(fragment);
        if (demoted != null) fragment = demoted.source();
        String geometry = shiftBufferBindings(modelChunkFade(patchedGeometry, shadow));
        String tessControl = shiftBufferBindings(modelChunkFade(patchedTessControl, shadow));
        String tessEval = shiftBufferBindings(modelChunkFade(patchedTessEval, shadow));
        if (clipDistances > 0) {
            if (tessControl != null || tessEval != null) {
                throw new BackendUnavailableException(source.getName() + " has tessellation stages, which do not "
                        + "pass clip distances on");
            }
            if (geometry != null) {
                geometry = CLIP_GEOMETRY.computeIfAbsent(new TextPair("clip" + clipDistances, geometry, ""),
                        pair -> forwardClipDistances(source.getName(), pair.first(), clipDistances));
            }
        }
        #if MC >= 26.3
        if (key.bindless()) {
            if (tessControl != null || tessEval != null || geometry != null && !shadow) return null;
            var table = GuestAlbedoTable.convert(vertex, geometry, fragment);
            if (table == null) return null;
            vertex = table.vertex();
            geometry = table.geometry();
            fragment = table.fragment();
            Map<String, String> assignments = new LinkedHashMap<>(table.assignments());
            assignments.putAll(albedo);
            albedo = assignments;
        }
        #endif

        String name = source.getName();
        Library library = library(body, key,
                !frozen && !contract && !key.crumbling() && !emissive && key.role() != PackRole.GLINT
                        ? source.getParent().getPackDirectives() : null, contract, oit != null, proxy, emissive,
                emissive && ((IrisRenderingPipelineAccessor) pipeline).flywheel$pack().flywheel$deferredEmissive(),
                visibleInstances, velocity, history, heapHistory, frozen, clipDistances);
        SourceComponent entry = vertexEntry(inputs, particleHandoff ? HANDOFF_INPUT_SOURCES : INPUT_SOURCES, albedo,
                key.sortedBlendPass(), key.farLayer() && !particleHandoff, clipDistances > 0);
        String vertexStage = stage(library.directives(), List.of(), name, vertex, library.components().andThen(ctx -> {
            if (particleHandoff) {
                ctx.appendComponent(new ShaderAssembly.RawSource("particle hand-off outputs",
                        GuestParticleFlatten.VERTEX_OUTPUTS));
            }
            ctx.appendComponent(entry);
        }));
        String fragmentStage;
        if (contract) {
            Library fragmentLibrary = contractLibrary(key, source.getParent().getPackDirectives(), oit != null,
                    frozen);
            Consumer<Compilation> components = fragmentLibrary.components();
            if (demoted != null) {
                components = components.andThen(ctx -> ctx.appendComponent(
                        GuestOitCodegen.producerComponent(oit, demoted.outputs())));
            }
            fragmentStage = stage(fragmentLibrary.directives().andThen(CONTRACT_VERTEX_INPUTS),
                    List.of(CONTRACT_PROTOTYPE), name, fragment, components);
        } else if (demoted != null) {
            fragmentStage = stage(ShaderAssembly.NO_EXTRA, List.of(), name, fragment,
                    GuestOitCodegen.producerLibrary(oit, demoted.outputs()));
        } else {
            fragmentStage = stage(ShaderAssembly.NO_EXTRA, List.of(), name, fragment, null);
        }
        return new Stages(vertexStage, geometry == null ? null : stage(ShaderAssembly.NO_EXTRA,
                contract ? List.of(FlwPrograms.SOURCES.get(CONTRACT_GEOMETRY)) : List.of(), name, geometry, null),
                tessControl == null ? null : stage(ShaderAssembly.NO_EXTRA, List.of(), name, tessControl, null),
                tessEval == null ? null : stage(ShaderAssembly.NO_EXTRA, List.of(), name, tessEval, null),
                fragmentStage, clipDistances);
    }

    // Where Iris appends its alpha test (CommonTransformer): iris_FragData0 only, so packs declaring their own outputs
    // keep neither.
    private static String cutout(String predicate, String fragment) {
        var parser = versionedTransformer();
        parser.setTransformation((tree, root) -> {
            if (!root.identifierIndex.has("iris_FragData0")) return;
            tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_FUNCTIONS, predicate);
            if (root.identifierIndex.has("flw_sampleColor")) {
                var samples = root.nodeIndex.getStream(FunctionCallExpression.class).filter(call ->
                        call.getFunctionName() != null && ALBEDO_SAMPLES.contains(call.getFunctionName().getName())
                                && !call.getParameters().isEmpty()
                                && call.getParameters().getFirst() instanceof ReferenceExpression sampler
                                && ALBEDO.contains(sampler.getIdentifier().getName())).toList();
                if (samples.isEmpty())
                    throw new UnsupportedOperationException("Native cutout requires an albedo sample");
                tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS, "vec4 flw_sampleColor;");
                for (var sample : samples)
                    sample.replaceByAndDelete(parser.parseExpression(root,
                            "(flw_sampleColor = " + ASTPrinter.printSimple(sample) + ")"));
            }
            tree.getOneMainDefinitionBody().getStatements()
                .add(parser.parseStatement(root, "if (flw_discardPredicate(iris_FragData0)) discard;"));
        });
        return parser.transform(fragment);
    }

    /**
     * The pack's geometry stage passes each emitted vertex the clip distances of the input vertex whose inputs it read
     * last (an input array element or Colorwheel's {@code clrwl_setVertexOut}): packs copy a vertex's inputs before
     * emitting it. Matching positions instead misses offset copies (Sundial's transparent shadow half, voxel quads).
     */
    private static String forwardClipDistances(String program, String geometry, int distances) {
        var parser = versionedTransformer();
        parser.setTransformation((tree, root) -> {
            if (root.identifierIndex.has("EmitStreamVertex") || root.identifierIndex.has("EndStreamPrimitive")) {
                throw new BackendUnavailableException(program + " emits geometry output streams, which do not pass "
                        + "clip distances on");
            }
            Set<String> inputs = new HashSet<>(Set.of("gl_in"));
            for (ExternalDeclaration external : tree.getChildren()) {
                if (!(external instanceof DeclarationExternalDeclaration declaration)) continue;
                if (declaration.getDeclaration() instanceof TypeAndInitDeclaration typed
                        && hasStorage(typed.getType().getTypeQualifier(), StorageQualifier.StorageType.IN)) {
                    typed.getMembers().forEach(member -> inputs.add(member.getName().getName()));
                } else if (declaration.getDeclaration() instanceof InterfaceBlockDeclaration block
                        && hasStorage(block.getTypeQualifier(), StorageQualifier.StorageType.IN)
                        && block.getVariableName() != null) {
                    inputs.add(block.getVariableName().getName());
                }
            }
            List<Expression> vertices = new ArrayList<>();
            for (var access : root.nodeIndex.getStream(ArrayAccessExpression.class).toList()) {
                if (access.getLeft() instanceof ReferenceExpression array
                        && inputs.contains(array.getIdentifier().getName())) vertices.add(access.getRight());
            }
            for (var call : root.nodeIndex.getStream(FunctionCallExpression.class).toList()) {
                if (call.getFunctionName() != null && call.getFunctionName().getName().equals("clrwl_setVertexOut")) {
                    vertices.add(call.getParameters().getFirst());
                }
            }
            for (Expression vertex : vertices) {
                var read = (FunctionCallExpression) parser.parseExpression(root, "_flw_clipRead(int(0))");
                vertex.replaceBy(read);
                ((FunctionCallExpression) read.getParameters().getFirst()).getParameters().getFirst()
                                                                         .replaceByAndDelete(vertex);
            }
            root.rename("EmitVertex", "_flw_clipEmitVertex");
            StringBuilder emit = new StringBuilder("void _flw_clipEmitVertex() {\n");
            for (int i = 0; i < distances; i++) {
                emit.append("    gl_ClipDistance[").append(i).append("] = gl_in[_flw_clipInput].gl_ClipDistance[")
                    .append(i).append("];\n");
            }
            tree.parseAndInjectNodes(parser, ASTInjectionPoint.BEFORE_FUNCTIONS, Stream.of(
                    "int _flw_clipInput = 0;",
                    "int _flw_clipRead(int vertex) { _flw_clipInput = vertex; return vertex; }",
                    "void _flw_clipEmitVertex();"));
            // gl_in takes a variable index only after the input primitive layout, which a pack may declare after
            // its first function.
            tree.parseAndInjectNode(parser, ASTInjectionPoint.END, emit.append("    EmitVertex();\n}\n").toString());
        });
        return parser.transform(geometry);
    }

    private static @Nullable String modelChunkFade(@Nullable String stage, boolean shadow) {
        if (stage == null || shadow) return stage;
        return CHUNK_FADE.computeIfAbsent(stage, GuestShaders::withoutChunkFade);
    }

    private static String withoutChunkFade(String stage) {
        var parser = versionedTransformer();
        parser.setTransformation((tree, root) -> {
            int changed = 0;
            for (ExternalDeclaration external : tree.getChildren()) {
                if (!(external instanceof DeclarationExternalDeclaration declaration)
                        || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)) continue;
                for (DeclarationMember member : typed.getMembers()) {
                    if (!member.getName().getName().equals("mc_chunkFade")) continue;
                    if (typed.getMembers().size() != 1
                            || !hasStorage(typed.getType().getTypeQualifier(), StorageQualifier.StorageType.CONST)
                            || !ASTPrinter.printSimple(typed.getType().getTypeSpecifier()).strip().equals("float")
                            || !(member.getInitializer() instanceof ExpressionInitializer initializer)
                            || !missingChunkFade(initializer.getExpression())) {
                        throw new IllegalStateException("Unexpected Iris model chunk-fade sentinel");
                    }
                    initializer.setExpression(parser.parseExpression(root, "1.0"));
                    changed++;
                }
            }
            if (changed != 1)
                throw new IllegalStateException("Expected one Iris model chunk-fade sentinel: " + changed);
        });
        return parser.transform(stage);
    }

    /**
     * The pack fragment's variant edits, on Iris's output: one Iris transform serves every variant.
     */
    private static String edited(PackEdits edits) {
        if (!edits.lightPhaseUniform() && !edits.lateCapture() && !edits.captureTest() && !edits.additive()) {
            return edits.fragment();
        }
        return EDITED.computeIfAbsent(edits, GuestShaders::applyEdits);
    }

    private static String applyEdits(PackEdits edits) {
        var parser = versionedTransformer();
        parser.setTransformation((tree, root) -> {
            for (ExternalDeclaration external : List.copyOf(tree.getChildren())) {
                if (!(external instanceof DeclarationExternalDeclaration declaration)) continue;
                if (edits.lateCapture() && declaration.getDeclaration() instanceof VariableDeclaration defaults
                        && defaults.getNames().isEmpty() && earlyFragmentTests(defaults.getTypeQualifier())) {
                    external.detachAndDelete();
                    continue;
                }
                if (!(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                        || typed.getMembers().size() != 1
                        || !hasStorage(typed.getType().getTypeQualifier(), StorageQualifier.StorageType.CONST)
                        || !(typed.getMembers().getFirst().getInitializer() instanceof ExpressionInitializer initializer)
                        || !(initializer.getExpression() instanceof LiteralExpression literal)) continue;
                String name = typed.getMembers().getFirst().getName().getName();
                if (edits.lightPhaseUniform() && name.equals("flw_lightPhase") && literal.isInteger()
                        && literal.getInteger() == 0) {
                    external.replaceByAndDelete(parser.parseExternalDeclaration(root, "uniform int flw_lightPhase;"));
                } else if (edits.captureTest() && name.equals("flw_captureTest") && literal.isBoolean()
                        && !literal.getBoolean()) {
                    initializer.setExpression(parser.parseExpression(root, "true"));
                }
            }
            if (!edits.additive()) return;
            // Additive guests drop the pack's alpha-dithered discards (`if (color.a < ... dither ...) discard;`).
            for (var selection : root.nodeIndex.getStream(SelectionStatement.class).toList()) {
                if (selection.hasIfFalse() || !(selection.getIfTrue() instanceof DiscardStatement)) continue;
                Expression left = selection.getCondition();
                while (left instanceof BinaryExpression binary && !(left instanceof LessThanExpression)) {
                    left = binary.getLeft();
                }
                if (left instanceof LessThanExpression less
                        && less.getLeft() instanceof MemberAccessExpression access
                        && access.getOperand() instanceof ReferenceExpression
                        && access.getMember().getName().equals("a")
                        && root.identifierIndex.getStream("dither").anyMatch(
                                identifier -> identifier.hasAncestor(selection.getCondition()))) {
                    selection.detachAndDelete();
                }
            }
        });
        return parser.transform(edits.fragment());
    }

    // `layout(early_fragment_tests) in;`
    private static boolean earlyFragmentTests(TypeQualifier qualifier) {
        var parts = qualifier.getParts();
        return parts.size() == 2 && hasStorage(qualifier, StorageQualifier.StorageType.IN)
                && parts.stream().anyMatch(part -> part instanceof LayoutQualifier layout && layout.getParts().size() == 1
                && layout.getParts().getFirst() instanceof NamedLayoutQualifierPart named
                && named.getName().getName().equals("early_fragment_tests"));
    }

    private static boolean missingChunkFade(Expression expression) {
        while (expression instanceof GroupingExpression grouping) expression = grouping.getOperand();
        if (expression instanceof NegationExpression negation) {
            expression = negation.getOperand();
            while (expression instanceof GroupingExpression grouping) expression = grouping.getOperand();
            return expression instanceof LiteralExpression literal && literal.isFloatingPoint()
                    && literal.getFloating() == 1.0;
        }
        return expression instanceof LiteralExpression literal && literal.isFloatingPoint()
                && literal.getFloating() == -1.0;
    }

    static @Nullable String shiftBufferBindings(@Nullable String stage) {
        return shiftBufferBindings(stage, GuestSsbos.BINDING_OFFSET);
    }

    /**
     * Shifts pack storage declarations above a host's borrowed geometry bindings during shader assembly.
     */
    public static @Nullable String shiftBufferBindings(@Nullable String stage, int offset) {
        #if MC >= 26.3
        return stage;
        #else
        if (stage == null || !STORAGE_BLOCK.matcher(stage).find()) return stage;
        return SHIFTED.computeIfAbsent(offset + "\n" + stage, _ -> shifted(stage, offset));
        #endif
    }

    private static String shifted(String stage, int offset) {
        var parser = versionedTransformer();
        parser.setTransformation((_, root) -> {
            for (var block : root.nodeIndex.getStream(InterfaceBlockDeclaration.class).toList()) {
                if (block.getTypeQualifier().getParts().stream()
                         .noneMatch(part -> part instanceof StorageQualifier storage
                                 && storage.storageType == StorageQualifier.StorageType.BUFFER)) continue;
                boolean found = false;
                for (var part : block.getTypeQualifier().getParts()) {
                    if (!(part instanceof LayoutQualifier layout)) continue;
                    for (var item : layout.getParts()) {
                        if (item instanceof NamedLayoutQualifierPart named && named.getName().getName()
                                                                                   .equals("binding")) {
                            String shifted = named.getExpression() instanceof LiteralExpression literal
                                    ? Long.toString(Math.addExact(literal.getInteger(), offset))
                                    : "(" + ASTPrinter.printSimple(named.getExpression()) + ") + " + offset;
                            named.setExpression(parser.parseExpression(root, shifted));
                            found = true;
                        }
                    }
                }
                if (!found) {
                    var dummy = (DeclarationExternalDeclaration) parser.parseExternalDeclaration(root,
                            "layout(binding = " + offset + ") buffer _FlwImplicitBinding { uint _flw_unused; };");
                    var implicit = (InterfaceBlockDeclaration) dummy.getDeclaration();
                    var bindingLayout = (LayoutQualifier) implicit.getTypeQualifier().getParts().getFirst();
                    var existing = block.getTypeQualifier().getParts().stream()
                                        .filter(LayoutQualifier.class::isInstance)
                                        .map(LayoutQualifier.class::cast).findFirst();
                    if (existing.isPresent())
                        existing.get().getParts().add(bindingLayout.getParts().getFirst().cloneInto(root));
                    else block.getTypeQualifier().getParts().addFirst(bindingLayout.cloneInto(root));
                    dummy.detachAndDelete();
                }
            }
        });
        return parser.transform(stage);
    }

    /**
     * {@code velocity}: compute {@code _flw_guestVelocity}; {@code history}: from the previous frame's instances and
     * embedding poses, else from this frame's (camera motion only); {@code heapHistory}: and from its compute heap.
     */
    private static Library library(List<SourceComponent> body, ProgramKey key, @Nullable PackDirectives vertexLight,
                                   boolean contract, boolean oit, boolean proxy, boolean emissive, boolean emissivePeak,
                                   boolean visibleInstances, boolean velocity, boolean history, boolean heapHistory,
                                   boolean frozen, int clipDistances) {
        boolean crumbling = key.crumbling();
        boolean indirect = key.indirect();
        Consumer<Compilation> directives = ctx -> {
            if (frozen) {
                ctx.define("_FLW_GUEST_STATIC");
                ctx.define("_FLW_GUEST_STATIC_RENDER_TYPE", Integer.toString(ExtendedDataHelper.BLOCK_RENDER_TYPE));
            }
            #if MC >= 26.3
            if (!indirect) {
                ctx.define("_FLW_GUEST_STORAGE_INSTANCES");
                ctx.define("_FLW_GUEST_INSTANCE_UINTS", Integer.toString(
                        (Objects.requireNonNull(key.type()).layout().byteSize() + 15) / 16 * 4));
            }
            #endif
            if (key.embedded()) {
                ctx.define("FLW_EMBEDDED");
            }
            if (key.selector()) {
                ctx.define("_FLW_INSTANCING_SELECTOR");
            } else if (crumbling || indirect) {
                ctx.requireExtension("GL_ARB_shader_draw_parameters");
            }
            if (crumbling) {
                ctx.define("_FLW_CRUMBLING");
            }
            if (indirect) {
                ctx.define("_FLW_GUEST_INDIRECT");
            }
            if (visibleInstances) {
                ctx.define("_FLW_GUEST_VISIBLE_INSTANCES");
            }
            if (clipDistances > 0) {
                ctx.define("_FLW_GUEST_CLIP_DISTANCES", Integer.toString(clipDistances));
            }
            if (velocity) {
                ctx.define("_FLW_GUEST_VELOCITY");
                #if MC >= 26.3
                ctx.define("_FLW_GUEST_STORAGE_HISTORY");
                #endif
            }
            if (history) {
                ctx.define("_FLW_GUEST_PREV_INSTANCES");
                ctx.define("_FLW_PREV_MATRICES_BINDING", Integer.toString(BufferBindings.HISTORY_MATRICES));
                ctx.define("_FLW_PREV_MOVED_BINDING", Integer.toString(BufferBindings.HISTORY_MOVED));
                // An indirect uber program asks _flw_timeAnimatedUber for its instance types instead.
                if (key.timeAnimated() || (crumbling || !indirect) && (heapHistory
                        || Objects.requireNonNull(key.type()).timeAnimated())) {
                    ctx.define("_FLW_GUEST_TIME_ANIMATED");
                }
                if (heapHistory) ctx.define("_FLW_GUEST_PREV_HEAP");
            }
            if (contract) {
                ctx.define("_FLW_GUEST_CONTRACT");
            }
            if (oit) {
                ctx.define("_FLW_GUEST_OIT");
            }
            if (proxy) {
                ctx.define("_FLW_GUEST_PROXY_VERTEX");
            }
            if (emissive || key.role() == PackRole.ENTITIES) {
                ctx.define("_FLW_GUEST_MESH_LIGHT");
            }
            if (emissivePeak) {
                ctx.define("_FLW_GUEST_EMISSIVE_PEAK");
            }
            if (key.role() == PackRole.GLINT && !contract) {
                ctx.define("_FLW_GUEST_GLINT");
            }
            // 26.3: the table variant is GuestAlbedoTable's.
            #if MC < 26.3
            if (key.bindless()) {
                ctx.define("_FLW_GUEST_BINDLESS");
                ctx.define("_FLW_TEXTURE_HANDLES_BINDING", Integer.toString(GlBindlessTable.HANDLES_BINDING));
                ctx.define("_FLW_GUEST_TEXTURE_INFO_BINDING", Integer.toString(GuestTextureInfo.BINDING));
            }
            #endif
            if (vertexLight != null) {
                ctx.define("_FLW_GUEST_VERTEX_LIGHT");
                if (vertexLight.shouldUseSeparateAo()) {
                    ctx.define("_FLW_GUEST_SEPARATE_AO");
                }
                ctx.define("_FLW_AO_STRENGTH", Float.toString(vertexLight.getAmbientOcclusionLevel()));
                ctx.define("_FLW_AO_OPTION_ENABLED", "(_flw_renderOrigin.w != 0)");
                Objects.requireNonNull(key.smoothness())
                       .appendDefines(ctx);
                if (#if MC >= 26.3 true #else indirect #endif) {
                    ctx.define("_FLW_LIGHT_LUT_BUFFER_BINDING", String.valueOf(BufferBindings.LIGHT_LUT));
                    ctx.define("_FLW_LIGHT_SECTIONS_BUFFER_BINDING", String.valueOf(BufferBindings.LIGHT_SECTION));
                }
            }
            if (key.sortedBlendPass() != SortedBlendPass.NORMAL) {
                ctx.define("_FLW_SORTED_BLEND_BINDING", Integer.toString(GuestSsbos.BINDING_OFFSET + 8));
                ctx.define("_FLW_SORTED_BLEND_FAST", Boolean.toString(key.sortedBlendPass() == SortedBlendPass.FAST));
            }
        };
        List<SourceComponent> roots = new ArrayList<>();
        roots.add(FlwPrograms.SOURCES.get(HEADER));
        if (vertexLight != null) {
            roots.add(FlwPrograms.SOURCES.get(VERTEX_LIGHT_HEADER));
            roots.add(
                    FlwPrograms.SOURCES.get(#if MC >= 26.3 INDIRECT_LIGHT #else indirect ? INDIRECT_LIGHT : INSTANCING_LIGHT #endif));
            roots.add(FlwPrograms.SOURCES.get(Objects.requireNonNull(key.light())));
            roots.add(FlwPrograms.SOURCES.get(VERTEX_LIGHT));
        }
        roots.addAll(body);
        if (key.sortedBlendPass() != SortedBlendPass.NORMAL) {
            roots.add(FlwPrograms.SOURCES.get(SORTED_BLEND_VERTEX));
        }
        return new Library(directives, ctx -> {
            ShaderAssembly.appendComponents(ctx, heapHistory ? HeapHistory.of(roots) : roots);
            if (key.farLayer()) {
                FarLayerGuestShaders.vertex(ctx, key.role() == PackRole.ADDITIVE);
                return;
            }
            if (frozen) frozenVertex(ctx);
        });
    }

    // Captured static meshes as the guest vertex (far static shadow casters). 26.3: Iris assigns storage bindings.
    private static void frozenVertex(Compilation ctx) {
        #if MC >= 26.3
        FarStaticDraw.vertex(ctx, false, -1, -1, -1);
        #else
        FarStaticDraw.vertex(ctx, false, 0, 1, 2);
        #endif
        ctx.appendComponent(new ShaderAssembly.RawSource("frozen guest vertex", FROZEN_VERTEX));
    }

    private static final String FROZEN_VERTEX = """
                void _flw_guestVertex() {
                    _flw_staticInit();
                    flw_vertexPos = vec4(_flw_staticWorld, 1.0);
                    flw_vertexNormal = normalize(_flw_staticNormal);
                    flw_vertexColor = _flw_staticColor;
                    flw_vertexTexCoord = _flw_staticUv;
                    flw_vertexOverlay = _flw_staticOverlay;
                    flw_vertexLight = _flw_staticLight;
                    _flw_staticIdentity = _flw_staticMaterial & 65535u;
                    _flw_drawTag = (1u << 24u) | (_flw_staticIdentity + 1u);
                    _flw_itemTag = 0u;
                    _flw_irisMidTexCoord = _flw_staticUv;
                    _flw_irisMidBlock = vec4(0.0);
                    #ifdef _FLW_GUEST_CONTRACT
                    _flw_packedMaterial = uvec2(_flw_drawTag, _flw_drawPackedMaterial.y);
                    clrwl_vertexTangent = _flw_guestTangent();
                    #endif
                }
            """;

    private static Library contractLibrary(ProgramKey key, PackDirectives directives, boolean oit, boolean frozen) {
        CutoutShader cutout = Objects.requireNonNull(key.cutout());
        Consumer<Compilation> defines = ctx -> {
            if (key.role() == PackRole.TERRAIN_TRANSLUCENT) ctx.define("_FLW_GUEST_BORROWED_BLOCK");
            if (key.role() == PackRole.ADDITIVE && key.transparency() == Transparency.ADDITIVE) {
                ctx.define("_FLW_GUEST_ADDITIVE_ONE");
            }
            if (FogShaders.NONE.source().equals(key.fog())) ctx.define("_FLW_GUEST_FOG_NONE");
            ctx.define("_FLW_AO_STRENGTH", Float.toString(directives.getAmbientOcclusionLevel()));
            ctx.define("_FLW_AO_OPTION_ENABLED", "(_flw_renderOrigin.w != 0)");
            ctx.define("_FLW_CARDINAL_ENABLED", Boolean.toString(directives.isOldLighting()));
            Objects.requireNonNull(key.smoothness())
                   .appendDefines(ctx);
            if (#if MC >= 26.3 true #else key.indirect() #endif) {
                ctx.define("_FLW_LIGHT_LUT_BUFFER_BINDING", String.valueOf(BufferBindings.LIGHT_LUT));
                ctx.define("_FLW_LIGHT_SECTIONS_BUFFER_BINDING", String.valueOf(BufferBindings.LIGHT_SECTION));
            }
            if (key.embedded()) {
                ctx.define("FLW_EMBEDDED");
            }
            if (directives.isOldLighting()) {
                ctx.define("_FLW_GUEST_OLD_LIGHTING");
            }
            if (oit) {
                ctx.define("_FLW_GUEST_OIT");
                if (!key.role().shadow) ctx.define("_FLW_GUEST_MAIN_OIT");
            }
            if (cutout != CutoutShaders.OFF) {
                ctx.define("_FLW_USE_DISCARD");
            }
        };

        List<SourceComponent> roots = new ArrayList<>();
        roots.add(FlwPrograms.SOURCES.get(CONTRACT_HEADER));
        if (oit) {
            roots.add(FlwPrograms.SOURCES.get(GuestOitCodegen.LIBRARY));
        }
        roots.add(FlwPrograms.SOURCES.get(DIFFUSE));
        if (frozen) {
            // Frozen casters and retained layers carry captured light; their chunks no longer belong to the live
            // light volume.
            roots.add(FlwPrograms.SOURCES.get(LightShaders.NONE.source()));
        } else {
            roots.add(FlwPrograms.SOURCES.get(
                    #if MC >= 26.3 INDIRECT_LIGHT #else key.indirect() ? INDIRECT_LIGHT : INSTANCING_LIGHT #endif));
            roots.add(FlwPrograms.SOURCES.get(Objects.requireNonNull(key.light())));
        }
        roots.add(FlwPrograms.SOURCES.get(Objects.requireNonNull(key.materialFragment())));
        if (cutout != CutoutShaders.OFF) {
            roots.add(FlwPrograms.SOURCES.get(cutout.source()));
        }
        roots.add(FlwPrograms.SOURCES.get(CONTRACT));
        return new Library(defines, ctx -> ShaderAssembly.appendComponents(ctx, roots));
    }

    public static OitFragment demoteForOit(String patchedFragment) {
        return DEMOTED.computeIfAbsent(patchedFragment, text -> {
            String transformed = FRAGMENT_TRANSFORMER.transform(text);
            Map<Integer, String> outputs = Objects.requireNonNull(lastOutputs);
            lastOutputs = null;
            return new OitFragment(transformed, outputs);
        });
    }

    static void clearTransformMemos() {
        BINDLESS.clear();
        CUTOUT.clear();
        CLIP_GEOMETRY.clear();
        ADAPTED.clear();
        CHUNK_FADE.clear();
        EDITED.clear();
        SHIFTED.clear();
        REWRITTEN.clear();
        DEMOTED.clear();
        GuestLodOcclusion.clearMemo();
    }

    /**
     * Adds variant directives through Compilation before the shader patch is printed.
     */
    static void preamble(SingleASTTransformer<JobParameters> parser, TranslationUnit tree,
                         Consumer<Compilation> extra) {
        var compilation = new Compilation();
        extra.accept(compilation);
        tree.parseAndInjectNodes(parser, ASTInjectionPoint.BEFORE_DECLARATIONS,
                compilation.assembledSource().lines().filter(line -> !line.isBlank()).map(line -> line + '\n'));
    }

    /**
     * Albedo samplers and Iris's albedo-derived uniforms become flat varyings the vertex stage reads from the bindless
     * tables (GL_ARB_bindless_texture admits sampler varyings): merged batches mix textures within one draw.
     */
    private static Bindless bindless(String vertex, String fragment) {
        Map<String, String> fragmentTypes = new LinkedHashMap<>();
        String convertedFragment = albedoVaryings(fragment, "flat in", fragmentTypes, Map.of());
        Map<String, String> vertexTypes = new LinkedHashMap<>(fragmentTypes);
        String convertedVertex = albedoVaryings(vertex, "flat out", vertexTypes, fragmentTypes);
        Map<String, String> assignments = new LinkedHashMap<>();
        vertexTypes.forEach((name, type) -> assignments.put(name, ALBEDO.contains(name) ? ALBEDO_SOURCE
                : type + "(" + ALBEDO_UNIFORMS.get(name) + ")"));
        return new Bindless(convertedVertex, convertedFragment, assignments);
    }

    /**
     * {@code types}: converted name -> GLSL type; {@code required} names are declared when the stage lacks them.
     */
    private static String albedoVaryings(String stage, String storage, Map<String, String> types,
                                         Map<String, String> required) {
        var parser = versionedTransformer();
        parser.setTransformation((tree, root) -> {
            preamble(parser, tree, compilation -> compilation.requireExtension("GL_ARB_bindless_texture"));
            Set<String> declared = new HashSet<>();
            for (ExternalDeclaration external : List.copyOf(tree.getChildren())) {
                if (!(external instanceof DeclarationExternalDeclaration declaration)
                        || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                        || !hasStorage(typed.getType().getTypeQualifier(), StorageQualifier.StorageType.UNIFORM)) {
                    continue;
                }
                String type = ASTPrinter.printSimple(typed.getType().getTypeSpecifier()).strip();
                for (DeclarationMember member : List.copyOf(typed.getMembers())) {
                    String name = member.getName().getName();
                    if (member.getArraySpecifier() != null || !(ALBEDO.contains(name) ? type.equals("sampler2D")
                            : ALBEDO_UNIFORMS.containsKey(name))) {
                        continue;
                    }
                    types.put(name, type);
                    declared.add(name);
                    ExternalDeclaration varying = parser.parseExternalDeclaration(root,
                            storage + " " + type + " " + name + ";");
                    if (typed.getMembers().size() == 1) {
                        external.replaceByAndDelete(varying);
                    } else {
                        member.detachAndDelete();
                        tree.injectNode(ASTInjectionPoint.BEFORE_DECLARATIONS, varying);
                    }
                }
            }
            required.forEach((name, type) -> {
                if (!declared.contains(name)) {
                    tree.injectNode(ASTInjectionPoint.BEFORE_DECLARATIONS,
                            parser.parseExternalDeclaration(root, storage + " " + type + " " + name + ";"));
                }
            });
        });
        return parser.transform(stage);
    }

    /**
     * The guest vertex stage's {@code main}: the engine's vertex, then {@code albedo}'s assignments, the pack's inputs
     * from it ({@code inputSources}) and their deferred initializers, then the pack's own vertex stage.
     */
    private static SourceComponent vertexEntry(VertexInterface inputs, Map<String, String> inputSources,
                                               Map<String, String> albedo, SortedBlendPass sortedBlendPass,
                                               boolean farLayer, boolean clip) {
        StringBuilder out = new StringBuilder("void main() {\n");
        if (sortedBlendPass != SortedBlendPass.NORMAL) {
            out.append("    if (!_flw_sortedBlendDrawEnabled()) { gl_Position = vec4(2.0, 0.0, 0.0, 1.0); return; }\n");
        }
        out.append("    _flw_guestVertex();\n");
        albedo.forEach((name, source) -> out.append("    ").append(name).append(" = ").append(source).append(";\n"));
        inputs.types()
              .forEach((name, glslType) -> out.append("    ")
                                              .append(name)
                                              .append(" = ")
                                              .append(glslType)
                                              .append('(')
                                              .append(inputSources.get(name))
                                              .append(");\n"));
        inputs.deferredInitializers()
              .forEach(statement -> out.append("    ")
                                       .append(statement)
                                       .append('\n'));
        out.append("    _flw_irisMain();\n");
        if (clip) out.append("    _flw_guestClipDistances();\n");
        if (farLayer) out.append("    _flw_farLayerRaster();\n");
        return new ShaderAssembly.RawSource("guest vertex entry", out.append("}\n")
                                                                     .toString());
    }

    private static Map<String, String> withInput(Map<String, String> sources, String input, String source) {
        Map<String, String> result = new HashMap<>(sources);
        result.put(input, source);
        return Map.copyOf(result);
    }

    private static VertexInterface rewriteInputs(TranslationUnit tree, Root root) {
        Map<String, String> types = new LinkedHashMap<>();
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
            if (INPUT_SOURCES.containsKey(name) && hasStorage(typed.getType()
                                                                   .getTypeQualifier(),
                    StorageQualifier.StorageType.IN)) {
                types.put(name, ASTPrinter.printSimple(typed.getType()
                                                            .getTypeSpecifier())
                                          .strip());
                typed.getType()
                     .setTypeQualifier(null);
            }
        }

        List<String> deferred = new ArrayList<>();
        Pattern reference = Pattern.compile("\\b(" + String.join("|", types.keySet()) + ")\\b");
        if (!types.isEmpty()) {
            for (ExternalDeclaration external : tree.getChildren()) {
                if (!(external instanceof DeclarationExternalDeclaration declaration)
                        || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)) {
                    continue;
                }
                TypeQualifier qualifier = typed.getType()
                                               .getTypeQualifier();
                if (hasStorage(qualifier, StorageQualifier.StorageType.CONST)
                        || hasStorage(qualifier, StorageQualifier.StorageType.UNIFORM)) {
                    continue;
                }
                for (DeclarationMember member : typed.getMembers()) {
                    if (!(member.getInitializer() instanceof ExpressionInitializer initializer)) {
                        continue;
                    }
                    String expression = ASTPrinter.printSimple(initializer.getExpression())
                                                  .strip();
                    if (reference.matcher(expression)
                                 .find()) {
                        deferred.add(member.getName()
                                           .getName() + " = " + expression + ";");
                        member.setInitializer(null);
                    }
                }
            }
        }

        root.rename("main", "_flw_irisMain");
        return new VertexInterface(types, deferred);
    }

    static Map<Integer, String> demoteOutputs(TranslationUnit tree, Root root) {
        Map<Integer, String> outputs = new HashMap<>();
        outputs(tree).forEach((location, typed) -> {
            String name = typed.getMembers().getFirst().getName().getName();
            // Compat with Super Duper Vanilla: the pack writes vec3 material targets. Keep the original
            // variables for its assignments and widen only the reads by the RGBA accumulators.
            String value = switch (ASTPrinter.printSimple(typed.getType().getTypeSpecifier()).strip()) {
                case "float" -> "vec4(" + name + ", 0.0, 0.0, 1.0)";
                case "vec2" -> "vec4(" + name + ", 0.0, 1.0)";
                case "vec3" -> "vec4(" + name + ", 1.0)";
                default -> name;
            };
            outputs.put(location, value);
            typed.getType().setTypeQualifier(null);
        });
        root.rename("main", "_flw_irisMain");
        return outputs;
    }

    /**
     * Fragment outputs by layout location.
     */
    static Map<Integer, TypeAndInitDeclaration> outputs(TranslationUnit tree) {
        Map<Integer, TypeAndInitDeclaration> outputs = new HashMap<>();
        for (ExternalDeclaration external : tree.getChildren()) {
            if (!(external instanceof DeclarationExternalDeclaration declaration)
                    || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                    || !hasStorage(typed.getType()
                                        .getTypeQualifier(), StorageQualifier.StorageType.OUT)) {
                continue;
            }
            if (typed.getMembers()
                     .size() != 1) {
                throw new IllegalStateException("Fragment output declaration with several members");
            }
            String name = typed.getMembers()
                               .getFirst()
                               .getName()
                               .getName();
            if (outputs.put(location(typed.getType()
                                          .getTypeQualifier(), name), typed) != null) {
                throw new IllegalStateException("Fragment outputs share a location: " + name);
            }
        }
        return outputs;
    }

    private static int location(TypeQualifier qualifier, String output) {
        for (TypeQualifierPart part : qualifier.getParts()) {
            if (part instanceof LayoutQualifier layout) {
                for (LayoutQualifierPart layoutPart : layout.getParts()) {
                    if (layoutPart instanceof NamedLayoutQualifierPart named && named.getName()
                                                                                     .getName()
                                                                                     .equals("location")
                            && named.getExpression() instanceof LiteralExpression literal) {
                        return (int) literal.getInteger();
                    }
                }
            }
        }
        throw new IllegalStateException("Fragment output " + output + " has no layout location");
    }

    private static boolean hasStorage(@Nullable TypeQualifier qualifier, StorageQualifier.StorageType type) {
        return qualifier != null && qualifier.getParts()
                                             .stream()
                                             .anyMatch(part -> part instanceof StorageQualifier storage
                                                     && storage.storageType == type);
    }

    /**
     * {@code clipDistances}: {@code gl_ClipDistance} entries the vertex stage writes, enabled while the program draws.
     */
    record Stages(String vertex, @Nullable String geometry, @Nullable String tessControl, @Nullable String tessEval,
                  String fragment, int clipDistances) {
        Stages(String vertex, @Nullable String geometry, @Nullable String tessControl, @Nullable String tessEval,
               String fragment) {
            this(vertex, geometry, tessControl, tessEval, fragment, 0);
        }
    }

    record OitSpec(OitPass pass, ContractProperties.Oit oit, int[] drawBuffers, boolean shadow) {
    }

    public record OitFragment(String source, Map<Integer, String> outputs) {
    }

    private record TextPair(String kind, String first, String second) {
    }

    /**
     * {@code lightPhaseUniform}: mainline sets the deferred light phase per draw. {@code lateCapture}: the pipeline's
     * light capture runs under late depth tests ({@link Capture#LATE}). {@code captureTest}: the capture tests the
     * snapshot in the shader.
     */
    private record PackEdits(String fragment, boolean lightPhaseUniform, boolean lateCapture, boolean captureTest,
                             boolean additive) {
    }

    private record Library(Consumer<Compilation> directives, Consumer<Compilation> components) {
    }

    private record Rewritten(String source, VertexInterface inputs) {
    }

    private record Bindless(String vertex, String fragment, Map<String, String> assignments) {
    }

    private record VertexInterface(Map<String, String> types, List<String> deferredInitializers) {
    }

    public static void dump(String label, GuestShaders.Stages stages) {
        Path dir = Minecraft.getInstance().gameDirectory.toPath()
                                                        .resolve("flywheel_sources/iris");
        String stem = dumpStem(label.substring(label.indexOf('/') + 1)
                                    .replace('/', '_'));
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(stem + ".vsh"), stages.vertex());
            Files.writeString(dir.resolve(stem + ".fsh"), stages.fragment());
            if (stages.geometry() != null) {
                Files.writeString(dir.resolve(stem + ".gsh"), stages.geometry());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // File systems cap a path component at 255 characters: long variant names keep a prefix and a hash of the whole.
    static String dumpStem(String stem) {
        return stem.length() <= 200 ? stem : stem.substring(0, 180) + '_' + Integer.toHexString(stem.hashCode());
    }
}
