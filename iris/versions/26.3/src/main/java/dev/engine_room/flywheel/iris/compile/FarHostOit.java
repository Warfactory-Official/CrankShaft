package dev.engine_room.flywheel.iris.compile;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.compile.patches.DeferredHostShaders;
import dev.engine_room.flywheel.iris.compile.patches.DeferredOitProfile;
import dev.engine_room.flywheel.iris.engine.FarFrontDepth;
import dev.engine_room.flywheel.iris.mixin.IrisDhProgramAccessor;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeFunction;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.util.shaderc.Shaderc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * DH's transparent pass and the far store's layered records under a deferred profile, in place of Iris's draw of that
 * pass: Iris records DH's transparent batch, and two passes redraw it and the records. The first, colour masked and
 * untested, captures every surface not behind DH's or the main view's opaque depth into the pack's pool, in the main
 * projection's canonical depth. The second, depth tested and written, publishes the nearest surface into DH's
 * transparent targets and, where the profile reads it, its canonical depth into {@link FarFrontDepth}. Built and
 * prepared with Iris's DH programs, closed with them. Render thread.
 */
public final class FarHostOit {
    static final int PASSES = 2;
    /**
     * The opaque snapshot samplers' resource keys, which Iris's sampler discovery takes before these passes build.
     */
    public static final String HOST_OPAQUE = "flywheel/far_host/host_opaque";
    public static final String MAIN_OPAQUE = "flywheel/far_host/main_opaque";
    // Past every render target index: the front's output sorts after the native outputs.
    private static final int FRONT_TARGET = Integer.MAX_VALUE;
    // A packed profile's raster.
    private static final Matrix4fc PACKED = new Matrix4f().m00(0.5f).m11(0.5f).m30(-0.5f).m31(-0.5f);
    private static final BlendMode SOURCE_OVER = new BlendMode(BlendModeFunction.SRC_ALPHA.getGlId(),
            BlendModeFunction.ONE_MINUS_SRC_ALPHA.getGlId(), BlendModeFunction.ONE.getGlId(),
            BlendModeFunction.ONE_MINUS_SRC_ALPHA.getGlId());
    private final IrisRenderingPipeline parent;
    private final DeferredOitProfile profile;
    private final ProgramSource source;
    private final IrisDhProgram transparent;
    private final boolean translucent;
    private final FarDhOit water;
    private final FarLayerDhProgram layers;
    private final Matrix4f inverseHost = new Matrix4f();
    private final Matrix4f hostProjection = new Matrix4f();
    private final Matrix4f mainFromHost = new Matrix4f();
    private final Matrix4f modelView = new Matrix4f();
    private final Vector2f size = new Vector2f();
    private final Vector2f mainOpaqueScale = new Vector2f(1, 1);
    private boolean hostZeroToOne;
    private boolean hostReverseZ;
    private @Nullable GpuTextureView hostOpaque;
    private @Nullable GpuTextureView mainOpaque;

    private FarHostOit(DHCompatInternal compat, IrisRenderingPipeline parent, DeferredOitProfile profile,
                       ProgramSource source, IrisDhProgram transparent, boolean translucent) {
        this.parent = parent;
        this.profile = profile;
        this.source = source;
        this.transparent = transparent;
        this.translucent = translucent;
        water = FarDhOit.host(this, compat, parent, source, translucent);
        layers = FarLayerDhProgram.host(this, compat, parent, source, translucent);
    }

    /**
     * Whether {@code profile} has this host; the others have no layered producer.
     */
    static boolean hosts(DeferredOitProfile profile) {
        return profile == DeferredOitProfile.SUNDIAL || profile == DeferredOitProfile.ITERATION
                || profile == DeferredOitProfile.SEUS_GFME;
    }

    /**
     * The host for {@code source}, the program Iris draws DH's transparent pass with ({@code transparent};
     * {@code translucent}: its transparent program); {@code null} where far visuals cannot draw, without draw
     * parameters, or unless the pack's deferred profile has this host.
     */
    public static @Nullable FarHostOit create(DHCompatInternal compat, IrisRenderingPipeline parent,
                                              ProgramSource source, IrisDhProgram transparent, boolean translucent) {
        var profile = source.getParent().flywheel$deferredOit();
        if (!FarVisuals.available() || !FarLayerDhProgram.drawParameters() || profile == null || !hosts(profile))
            return null;
        if (publishesFront(profile)
                && source.getDirectives().getDrawBuffers().length >= GuestOit.maxColorAttachments())
            throw new BackendUnavailableException("Native LoD material outputs leave no canonical-front attachment");
        return new FarHostOit(compat, parent, profile, source, transparent, translucent);
    }

    /**
     * The current pipeline's host, once prepared.
     */
    public static @Nullable FarHostOit current() {
        var compat = DHCompatInternal.current();
        return compat == null ? null : compat.flywheel$host();
    }

    private static boolean publishesFront(DeferredOitProfile profile) {
        return profile != DeferredOitProfile.ITERATION;
    }

    /**
     * The passes' raster scale: 0.5 where the profile packs its G-buffer.
     */
    float rasterScale() {
        return profile.packed() ? 0.5f : 1;
    }

    /**
     * {@code viewProjection} onto the passes' raster, in {@code dest} where the profile packs its G-buffer.
     */
    Matrix4fc raster(Matrix4fc viewProjection, Matrix4f dest) {
        return profile.packed() ? dest.set(PACKED).mul(viewProjection) : viewProjection;
    }

    public boolean ready() {
        return layers.ready();
    }

    public void prepare() {
        water.prepare();
        layers.prepare();
    }

    /**
     * Replaces DH's transparent pass ({@code transparent}) in {@code host}'s view, {@code frame} being the main view:
     * both passes draw its recorded batch, then the layered records.
     */
    public void render(FarHost host, RenderContext frame, Runnable transparent) {
        water.record(transparent);
        hostProjection.set(host.viewToHostClip());
        hostProjection.invert(inverseHost);
        modelView.set(frame.modelView());
        // The host's view space is the main view's: main clip from it is the main projection in the pack's convention.
        mainFromHost.set(NativeDepth.active() ? frame.projection()
                : MatrixUtils.undoRevZ(new Matrix4f(frame.projection())));
        hostZeroToOne = host.zeroToOne();
        hostReverseZ = host.reverseZ();
        var depth = this.transparent.getFramebuffer().getDepthView();
        size.set(depth.getWidth(0), depth.getHeight(0));
        hostOpaque = DHCompatInternal.current().getDepthTexture(true);
        mainOpaque = ((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets().getDepthTextureView(1);
        for (int pass = 0; pass < PASSES; pass++) {
            var colors = colors(pass);
            water.drawHost(pass, colors, depth);
            layers.drawHost(pass, colors, depth);
        }
    }

    /**
     * Pass {@code pass} of an Iris-transformed {@code fragment} stage, of DH's transparent pass or ({@code retained})
     * of the layered records.
     */
    String fragment(String fragment, int pass, boolean retained) {
        // Iris's uniform patch reprints the stages without directives: the capture library resolves its own first.
        return NativeShaderPreprocessor.preprocessKind(DeferredHostShaders.fragment(fragment, profile, pass, retained, 0,
                        publishesFront(profile) ? source.getDirectives().getDrawBuffers().length : -1),
                "flywheel:iris/far_host_oit/" + source.getName(), Shaderc.shaderc_fragment_shader, Map.of());
    }

    /**
     * Pass {@code pass}'s pipeline, named {@code name}: the capture writes no attachment; the publication blends the
     * native outputs as Iris's transparent draw does and writes the front unblended.
     */
    FarDhOit.Target target(int pass, String name) {
        var framebuffer = transparent.getFramebuffer();
        var nativeOutputs = ((IrisDhProgramAccessor) transparent).flywheel$outputs();
        var depthFormat = framebuffer.getDepthView().texture().getFormat();
        if (pass == 0) {
            var colors = framebuffer.getColorViews();
            return new FarDhOit.Target(name, new FramebufferDescription(colors, depthFormat), nativeOutputs,
                    Collections.nCopies(colors.size(), null), PipelineOps.colorTarget(Optional.empty(),
                    GpuFormat.RGBA32_FLOAT, ColorTargetState.WRITE_NONE),
                    new DepthStencilState(CompareOp.ALWAYS_PASS, false));
        }
        var blends = new ArrayList<>(nativeOutputs.blends(source.getDirectives(), translucent ? SOURCE_OVER : null));
        var outputs = nativeOutputs;
        if (publishesFront(profile)) {
            int[] buffers = source.getDirectives().getDrawBuffers();
            outputs = new ColorAttachmentPlan.Builder().program(name,
                    IntStream.concat(Arrays.stream(buffers), IntStream.of(FRONT_TARGET)).toArray(), Set.of())
                                                       .build(GuestOit.maxColorAttachments()).program(name);
            blends.add(null);
        }
        return new FarDhOit.Target(name, new FramebufferDescription(colors(1), depthFormat), outputs, blends,
                ColorTargetState.DEFAULT, new DepthStencilState(CompareOp.GREATER_THAN, true));
    }

    private List<GpuTextureView> colors(int pass) {
        var colors = transparent.getFramebuffer().getColorViews();
        if (pass == 0 || !publishesFront(profile)) return colors;
        var published = new ArrayList<>(colors);
        published.add(FarFrontDepth.texture(((IrisRenderingPipelineAccessor) parent).flywheel$renderTargets()));
        return published;
    }

    /**
     * The passes' view, registered by their variants.
     */
    void register(HostUniforms host) {
        host.uniformMatrix("_flw_farDeferredInverseHost", () -> inverseHost)
            .uniformMatrix("_flw_farDeferredHostProjection", () -> hostProjection)
            .uniformMatrix("_flw_farDeferredMainFromHost", () -> mainFromHost)
            .uniformMatrix("_flw_farDeferredModelView", () -> modelView)
            .uniform2f("_flw_farDeferredSize", () -> size)
            .uniform1b("_flw_farDeferredHostZeroToOne", () -> hostZeroToOne)
            .uniform1b("_flw_farDeferredHostReverseZ", () -> hostReverseZ)
            .uniform1f("_flw_farDeferredRasterScale", this::rasterScale)
            .uniform2f("_flw_farDeferredMainOpaqueScale", () -> mainOpaqueScale);
    }

    void register(ProgramSamplers resources) {
        resources.addDrawTextureSampler(new TextureBinding(HOST_OPAQUE, () -> hostOpaque, () -> GlSampler.NEAREST),
                false, "_flw_farDeferredHostOpaque");
        resources.addDrawTextureSampler(new TextureBinding(MAIN_OPAQUE, () -> mainOpaque, () -> GlSampler.NEAREST),
                false, "_flw_farDeferredMainOpaque");
    }

    public void close() {
        water.close();
        layers.close();
    }

    /**
     * The host's owner: Iris's DH state.
     */
    public interface Owner {
        @Nullable FarHostOit flywheel$host();
    }
}
