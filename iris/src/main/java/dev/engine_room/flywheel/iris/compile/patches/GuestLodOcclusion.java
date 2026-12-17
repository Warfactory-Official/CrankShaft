package dev.engine_room.flywheel.iris.compile.patches;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.compat.VoxyCompat;
import dev.engine_room.flywheel.iris.compile.GuestShaders;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.jspecify.annotations.Nullable;
#if MC >= 26.3
import com.mojang.renderpearl.api.textures.GpuTextureView;
#else
import dev.engine_room.flywheel.backend.gl.GlCompat;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.texture.DepthBufferFormat;
import net.irisshaders.iris.targets.DepthTexture;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryUtil;
#endif

import java.util.HashMap;
import java.util.Map;

/**
 * DH terrain hides guest instance fragments past the vanilla terrain radius, as the shaders-off LoD depth pass does.
 * Voxy tests every pixel, including holes within that conservative radius, and ignores its vanilla-coverage endpoint
 * depths; targets sized to the pack's viewport (render-scaled hosts) match the pack's raster texel for texel. A packed
 * pack's fragments (its G-buffer in the lower-left quadrant at half resolution) unpack to their view ray. LoD water
 * never hides: guest translucents behind it draw and the pack composites the water over them.
 * Applied to the pack fragment before Iris transforms it, the test reads the LoD depth and projection in the pack's
 * own convention and runs before any output or capture.
 */
public final class GuestLodOcclusion {
    /**
     * LoD terrain depth sampler; the program's binder supplies {@link #terrainDepth()}.
     */
    public static final String TERRAIN_DEPTH = "_flw_lodTerrainDepth";
    #if MC >= 26.3
    /**
     * {@link #TERRAIN_DEPTH}'s draw-sampler key, registered before Iris seals the pack's sampler heap.
     */
    public static final String TERRAIN_DEPTH_KEY = "flywheel/lod_terrain_depth";
    #else
    // glCopyImageSubData: DH's depth and the copy are both DEPTH32F (as Iris's own dhDepthTex1 copy).
    private static final boolean COPY = GlCompat.CAPABILITIES != null
            && GlCompat.CAPABILITIES.glCopyImageSubData != MemoryUtil.NULL
            && GlCompat.CAPABILITIES.glGetTextureLevelParameteriv != MemoryUtil.NULL;
    #endif
    private static final String TEST = "_flw_lodOccluded";
    // LodCompat.vanillaRadius: Iris's far is the render distance in blocks.
    private static final String DH_RADIUS_TEST = """
                vec4 ray = gbufferProjectionInverse * vec4(ndc, %s, 1.0);
                float horizontal = length((mat3(gbufferModelViewInverse) * (ray.xyz / -ray.z)).xz);
                if (depth * horizontal <= far + %s) return false;
            """;
    // Depth along the view axis from gl_FragCoord.w: exact where the instance's window depth has no precision left.
    private static final String FUNCTION = """
            bool _flw_lodOccluded() {
                vec2 screen = vec2(viewWidth, viewHeight);
                vec2 ndc = gl_FragCoord.xy / screen * %8$s - 1.0;
                float depth = 1.0 / gl_FragCoord.w;
            %4$s
                ivec2 texel = %7$s;
                float lod = %3$stexelFetch(%1$s, texel, 0).r;
                if (%5$s) return false;
                vec4 view = %2$s * vec4(ndc, %6$s, 1.0);
                return depth > -view.z / view.w;
            }
            """;
    private static final Map<Key, String> APPLIED = new HashMap<>();
    #if MC < 26.3
    private static @Nullable DepthTexture terrain;
    private static int terrainWidth, terrainHeight;
    #endif

    private GuestLodOcclusion() {
    }

    /**
     * The LoD mod drawing into this pipeline's targets, or {@code null}. Both mods reload the pipeline when their
     * rendering toggles.
     */
    public static @Nullable Source source(IrisRenderingPipeline pipeline) {
        if (DistantHorizonsCompat.ACTIVE && DhOverride.drawsInto(pipeline)) {
            #if MC < 26.3
            return COPY ? Source.DISTANT_HORIZONS : null;
            #else
            return Source.DISTANT_HORIZONS;
            #endif
        }
        return VoxyCompat.drawsInto(pipeline) ? Source.VOXY : null;
    }

    #if MC >= 26.3
    /**
     * DH's opaque depth, which Iris copies after each opaque pass. Render thread, while a guest program with the test
     * draws.
     */
    public static GpuTextureView terrainDepth() {
        return DHCompatInternal.current().getDepthTexture(true);
    }
    #else
    /**
     * Main pass, render thread, before guest draws: DH's depth holds this frame's opaque LoDs and none of its deferred
     * translucents yet (they follow at {@code renderGroup(TRANSLUCENT)}, before the guest translucent seam). Read by
     * the guest occlusion test and by static DH main draws, whichever of them runs.
     */
    public static void captureTerrainDepth(IrisRenderingPipeline pipeline) {
        if (!COPY || !DistantHorizonsCompat.ACTIVE || !DhOverride.drawsInto(pipeline)) return;
        int depth = pipeline.getDHCompat().getDepthTex();
        if (depth <= 0) return;
        int width = GL45C.glGetTextureLevelParameteri(depth, 0, GL11C.GL_TEXTURE_WIDTH);
        int height = GL45C.glGetTextureLevelParameteri(depth, 0, GL11C.GL_TEXTURE_HEIGHT);
        if (terrain == null || width != terrainWidth || height != terrainHeight) {
            releaseTerrainDepth();
            terrain = new DepthTexture("flywheel:lod_terrain_depth", width, height, DepthBufferFormat.DEPTH32F);
            // Minecraft's no-mipmap sampler still has a mipmap min filter; this copy defines only level zero.
            GL45C.glTextureParameteri(terrain.getTextureId(), GL12C.GL_TEXTURE_MAX_LEVEL, 0);
            terrainWidth = width;
            terrainHeight = height;
        }
        IrisRenderSystem.copyImageSubData(depth, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, terrain.getTextureId(),
                GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);
    }

    public static int terrainDepth() {
        return terrain == null ? 0 : terrain.getTextureId();
    }

    /**
     * Iris pipeline destruction, render thread.
     */
    public static void releaseTerrainDepth() {
        if (terrain != null) {
            terrain.destroy();
            terrain = null;
        }
    }
    #endif

    /**
     * Render thread; {@link GuestShaders} clears the memo with its own. {@code reversed}: the pack takes raw reversed
     * depth and projections, the DH ones zero-to-one and Voxy's in the device's clip range. {@code packed}: the pack
     * packs its G-buffer ({@link DeferredOitProfile#packed}). {@code pipeline}: the host {@code source} draws into.
     */
    public static String apply(String fragment, Source source, boolean reversed, boolean packed,
                               IrisRenderingPipeline pipeline) {
        boolean viewportTexels = source == Source.VOXY && VoxyCompat.viewportTargets(pipeline);
        return APPLIED.computeIfAbsent(new Key(fragment, source, reversed, packed, viewportTexels), key -> {
            var parser = GuestShaders.versionedTransformer();
            parser.setTransformation((tree, root) -> {
                ShaderDeclarations.uniform(tree, root, parser, "float", "viewWidth");
                ShaderDeclarations.uniform(tree, root, parser, "float", "viewHeight");
                if (source != Source.VOXY) {
                    ShaderDeclarations.uniform(tree, root, parser, "mat4", "gbufferProjectionInverse");
                    ShaderDeclarations.uniform(tree, root, parser, "mat4", "gbufferModelViewInverse");
                    ShaderDeclarations.uniform(tree, root, parser, "float", "far");
                }
                ShaderDeclarations.uniform(tree, root, parser, "sampler2D", source.depth);
                ShaderDeclarations.uniform(tree, root, parser, "mat4", source.projectionInverse);
                tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS, "bool " + TEST + "();");
                boolean voxy = source == Source.VOXY;
                String lodNdc = !reversed || voxy && !RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()
                        ? "lod * 2.0 - 1.0" : "lod";
                tree.parseAndInjectNode(parser, ASTInjectionPoint.END,
                        FUNCTION.formatted(source.depth, source.projectionInverse,
                                source.raw && !reversed ? "1.0 - " : "",
                                voxy ? "" : DH_RADIUS_TEST.formatted(reversed ? "1.0" : "-1.0",
                                        LodCompat.RADIUS_MARGIN),
                                voxy ? "lod <= 0.0 || lod >= 1.0" : reversed ? "lod <= 0.0" : "lod >= 1.0", lodNdc,
                                viewportTexels ? "ivec2(gl_FragCoord.xy)"
                                        : "ivec2(gl_FragCoord.xy / screen * vec2(textureSize(" + source.depth + ", 0)))",
                                packed ? "4.0" : "2.0"));
                tree.prependMainFunctionBody(parser, "if (" + TEST + "()) discard;");
            });
            return parser.transform(key.fragment());
        });
    }

    public static void clearMemo() {
        APPLIED.clear();
    }

    // LoD terrain depth, current at both guest seams. Mainline Iris copies DH's opaque-only dhDepthTex1 when its
    // deferred translucents start, after guest opaque draws: the previous frame's there.
    public enum Source {
        // 26.2: a copy. 26.3: Iris draws DH's deferred translucents at beginTranslucents, before the translucent seam,
        // and copies the depth it binds as dhDepthTex1 after each opaque pass; the test binds that texture itself, as a
        // pack may never declare dhDepthTex1. Either way raw: Iris inverts reads of its own depth samplers only.
        DISTANT_HORIZONS(TERRAIN_DEPTH, "dhProjectionInverse", true),
        // Voxy draws its translucents beside its opaque LoDs, before either seam.
        VOXY("vxDepthTexOpaque", "vxProjInv", false);

        private final String depth;
        private final String projectionInverse;
        private final boolean raw;

        Source(String depth, String projectionInverse, boolean raw) {
            this.depth = depth;
            this.projectionInverse = projectionInverse;
            this.raw = raw;
        }
        }

    private record Key(String fragment, Source source, boolean reversed, boolean packed, boolean viewportTexels) {
    }

    // Loaded only beside DH.
    private static final class DhOverride {
        static boolean drawsInto(IrisRenderingPipeline pipeline) {
            #if MC >= 26.3
            // 26.3: DHCompatInternal has no override flag; Iris creates it only while DH renders.
            return pipeline.getDHCompat().getInstance() instanceof DHCompatInternal dh && !dh.incompatiblePack();
            #else
            return pipeline.getDHCompat().getInstance() instanceof DHCompatInternal dh && dh.shouldOverride;
            #endif
        }
    }
}
