package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.RenderPassShaders;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.far.FarGlState;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
#endif
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.*;

import java.util.EnumMap;
import java.util.function.Consumer;

/**
 * The engine's non-insert (26.4: depth-bin, else wavelet) and insert algorithms over borrowed GL host targets. A host
 * preflights its producers and {@link #ready} before replacing a draw. Each callback replays all layers for that pass.
 * No frontend pass opens. Own one chain per independently resolved view; close it on resource teardown. Render thread.
 */
public final class RawOitChain implements AutoCloseable {
    private final @Nullable GlInsertOitChain insert;
    private final OitFramebuffer framebuffer;
    private final boolean ownsStorage;

    public RawOitChain() {
        insert = new GlInsertOitChain();
        framebuffer = insert.framebuffer();
        ownsStorage = true;
    }

    private RawOitChain(OitFramebuffer framebuffer, @Nullable GlInsertOitChain insert) {
        this.framebuffer = framebuffer;
        this.insert = insert;
        ownsStorage = false;
    }

    /**
     * Borrow existing main-chain targets and optional insert storage; this adapter never resolves them.
     */
    public static RawOitChain borrowed(OitFramebuffer framebuffer, @Nullable GlInsertOitChain insert) {
        return new RawOitChain(framebuffer, insert);
    }

    private static final int[] ONE_TARGET = {GL30C.GL_COLOR_ATTACHMENT0};
    private static final int[] TWO_TARGETS = {GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_COLOR_ATTACHMENT1};
    private static final float[] CLEAR_COLOR = {0, 0, 0, 0};
    private static final float[] CLEAR_NEAREST_DEPTH = {-1, 0, 0, 0};
    #if MC >= 26.4
    private static final float[] CLEAR_BOUNDS = {-Float.MAX_VALUE, 0, 0, 0};
    #else
    static final int[] FOUR_TARGETS = {GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_COLOR_ATTACHMENT1,
            GL30C.GL_COLOR_ATTACHMENT2, GL30C.GL_COLOR_ATTACHMENT3};
    private static final float[] CLEAR_BOUNDS = {-Float.MAX_VALUE, -Float.MAX_VALUE, 0, 0};
    #endif

    private final EnumMap<OitInsertMode, AsyncGlProgram> resolves = new EnumMap<>(OitInsertMode.class);
    private final EnumMap<OitInsertMode, AsyncGlProgram> emissionResolves = new EnumMap<>(OitInsertMode.class);
    private @Nullable AsyncGlProgram composite;
    private @Nullable AsyncGlProgram compositeEmission;
    // Emission over the pixels the wavelet composite discards: no occluding layer.
    private @Nullable AsyncGlProgram emissionComposite;
    private @Nullable AsyncGlProgram depthWrite;
    #if MC >= 26.4
    // Vanilla's depth-bounds cull of a standalone depth-bin view.
    private @Nullable AsyncGlProgram cull;
    #endif
    private @Nullable ShaderSources sources;
    private int framebufferId;
    private int vertexArray;
    private @Nullable AsyncGlProgram snapshotBuild;
    private int opaqueDepth;
    private int snapshotWidth;
    private int snapshotHeight;

    /**
     * Requests only the selected resolve and publishes no incomplete group. Null selects wavelet. {@code emission}:
     * frames with emissive producers, whose emission window the resolve adds.
     */
    public boolean ready(@Nullable OitInsertMode mode, boolean emission) {
        if (sources != FlwPrograms.SOURCES) {
            closePrograms();
            sources = FlwPrograms.SOURCES;
        }
        if (depthWrite == null) depthWrite = depthProgram();
        boolean ready = snapshotReady() && depthWrite.get() != null;
        if (mode == null) {
            #if MC >= 26.4
            // Emission joins the accumulation; no program of its own.
            if (cull == null) cull = cullProgram();
            if (composite == null) composite = depthBinCompositeProgram();
            return ready && cull.get() != null && composite.get() != null;
            #else
            if (composite == null) composite = compositeProgram("composite", false, "internal/oit_composite.frag");
            ready &= composite.get() != null && NoiseTextures.BLUE_NOISE != null;
            if (!emission) return ready;
            if (compositeEmission == null) {
                compositeEmission = compositeProgram("composite_emission", true, "internal/oit_composite.frag");
                emissionComposite = compositeProgram("emission", false, "internal/oit_emission.frag");
            }
            return ready && compositeEmission.get() != null && emissionComposite.get() != null;
            #endif
        }
        var resolve = (emission ? emissionResolves : resolves).computeIfAbsent(mode, selected -> {
            var fragment = stage();
            RenderPassShaders.mlabResolveDefines(fragment, selected);
            if (emission) RenderPassShaders.EMISSION_PRODUCER.accept(fragment);
            RawOitShaders.append(fragment, "internal/mlab.glsl", "internal/mlab_resolve.frag");
            return program(selected.name() + (emission ? "_emission" : ""), fragment);
        });
        return ready && resolve.get() != null;
    }

    private static AsyncGlProgram compositeProgram(String label, boolean emission, String path) {
        var fragment = stage();
        if (emission) RenderPassShaders.EMISSION_PRODUCER.accept(fragment);
        RawOitShaders.append(fragment, "internal/wavelet.glsl", path);
        return program(label, fragment);
    }

    /**
     * Only the opaque snapshot program is needed when a main graph owns storage and resolve.
     */
    public boolean borrowedReady() {
        if (sources != FlwPrograms.SOURCES) {
            closePrograms();
            sources = FlwPrograms.SOURCES;
        }
        return snapshotReady();
    }

    private boolean snapshotReady() {
        if (snapshotBuild == null) {
            var copy = stage();
            RawOitShaders.append(copy, "internal/far/opaque_snapshot.glsl");
            snapshotBuild = AsyncGlProgram.compute("raw_oit/snapshot", copy, _ -> {
            });
        }
        return snapshotBuild.get() != null;
    }

    /**
     * Allocates this view's private targets before entering a host render pass.
     */
    public void prepare(int width, int height, @Nullable OitInsertMode mode) {
        if (mode == null) framebuffer.prepare(width, height);
        else {
            framebuffer.prepareSize(width, height);
            framebuffer.prepareNearestDepth(width, height);
        }
        prepareScratch(width, height);
    }

    private void prepareScratch(int width, int height) {
        if (width != snapshotWidth || height != snapshotHeight) {
            if (opaqueDepth != 0) {
                GL11C.glDeleteTextures(opaqueDepth);
                FlwMemoryTracker._freeGpuMemory((long) snapshotWidth * snapshotHeight * 4);
            }
            opaqueDepth = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
            GL45C.glTextureStorage2D(opaqueDepth, 1, GL30C.GL_R32F, width, height);
            snapshotWidth = width;
            snapshotHeight = height;
            FlwMemoryTracker._allocGpuMemory((long) width * height * 4);
        }
        if (framebufferId == 0) framebufferId = GL45C.glCreateFramebuffers();
        if (vertexArray == 0) vertexArray = GL45C.glCreateVertexArrays();
    }

    /**
     * Returns false without taking ownership while asynchronous resolve programs are pending. {@code emission}: the
     * producer also receives the emission window after the occluding passes.
     */
    public boolean render(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission,
                          Consumer<RawOitPass> producer) {
        if (!ready(mode, emission)) return false;
        try (var _ = FarGlState.capture()) {
            prepare(target.width(), target.height(), mode);
            captureOpaque(target);
            if (mode == null) {
                #if MC >= 26.4
                depthBins(target, emission, producer);
                return true;
                #else
                for (OitMode pass : OitMode.PRODUCERS) {
                    attachWavelet(target, pass);
                    if (pass == OitMode.DEPTH_RANGE)
                        clear(0, CLEAR_BOUNDS);
                    else for (int i = 0; i < (pass == OitMode.GENERATE_COEFFICIENTS ? 4 : 1); i++)
                        clear(i, CLEAR_COLOR);
                    var window = new RawOitPass(target, pass, null, false, opaqueDepth,
                            () -> bindProducer(target, pass, null, false));
                    window.bind();
                    producer.accept(window);
                    GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
                }
                #endif
            } else {
                insert.beginStorage(mode, target.width(), target.height(), 0);
                var window = new RawOitPass(target, null, mode, false, opaqueDepth,
                        () -> bindProducer(target, null, mode, false));
                window.bind();
                producer.accept(window);
                GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
            }
            if (emission) {
                framebuffer.prepareEmission();
                attach(target, id(framebuffer.emissionView()));
                clear(0, CLEAR_COLOR);
                var window = borrowedEmission(target, mode, () -> {
                });
                window.bind();
                producer.accept(window);
                GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
            }
            resolve(target, mode, emission);
        }
        return true;
    }

    /**
     * Copies this view's opaque depth once, before any shared producer pass. No target storage is cleared.
     */
    public void beginBorrowed(RawOitTarget target) {
        try (var state = FarGlState.capture()) {
            prepareScratch(target.width(), target.height());
            captureOpaque(target);
        }
    }

    /**
     * Rebinds borrowed producer attachments/read textures/storage; never starts or finishes a separate graph.
     */
    public RawOitPass borrowedPass(RawOitTarget target, @Nullable OitMode wavelet, @Nullable OitInsertMode mode) {
        return new RawOitPass(target, wavelet, mode, false, opaqueDepth,
                () -> bindProducer(target, wavelet, mode, false));
    }

    /**
     * The emission window into the chain's emission target, after its occluding passes; {@code hostBindings} adds
     * what the host's resolve also reads (26.2: the insert resolve's Fabulous layers).
     */
    public RawOitPass borrowedEmission(RawOitTarget target, @Nullable OitInsertMode mode, Runnable hostBindings) {
        OitMode wavelet = mode == null ? OitMode.EVALUATE : null;
        return new RawOitPass(target, wavelet, mode, true, opaqueDepth, () -> {
            bindProducer(target, wavelet, mode, true);
            hostBindings.run();
        });
    }

    #if MC >= 26.4
    /**
     * A depth-bin stage's window into the open renderpearl subpass, whose framebuffer takes its outputs; reads the
     * stage's inputs ({@link DepthBinOit#inputs}). {@code emission}: the stage's additive producers, accumulated.
     */
    public RawOitPass depthBinPass(RawOitTarget target, OitMode stage, boolean emission) {
        int subpass = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        DepthBinOit.Inputs inputs = stage == OitMode.DEPTH_RANGE ? null : DepthBinOit.inputs();
        return new RawOitPass(target, stage, null, emission, opaqueDepth, () -> {
            GlStateOps.writeFbo(-1);
            GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, subpass);
            bindDepthBin(target, stage, inputs);
        });
    }

    // Vanilla's executeOit over this view's targets: bounds, opacity cull, bins, accumulation, composite.
    private void depthBins(RawOitTarget target, boolean emission, Consumer<RawOitPass> producer) {
        GpuTextureView bounds = framebuffer.depthBoundsView();
        GpuTextureView culled = framebuffer.culledBoundsView();
        int bins0 = id(framebuffer.coefficientsView(0));
        int bins1 = id(framebuffer.coefficientsView(1));
        int accumulate = id(framebuffer.accumulateView());
        attach(target, id(bounds));
        clear(0, CLEAR_BOUNDS);
        depthBinStage(target, OitMode.DEPTH_RANGE, false, null, () -> attach(target, id(bounds)), producer);

        // Vanilla's BLIT_DEPTH_BOUNDS: the pixels the cull's depth test rejects keep their bounds.
        GL43C.glCopyImageSubData(id(bounds), GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, id(culled), GL11C.GL_TEXTURE_2D, 0, 0, 0,
                0, target.width(), target.height(), 1);
        attach(target, id(culled));
        fullscreen(target);
        GlStateOps._enableDepthTest();
        GlStateOps._depthMask(true);
        GlStateOps._depthFunc(target.reverseZ() ? GL11C.GL_GEQUAL : GL11C.GL_LEQUAL);
        GlStateOps._disableBlend(0);
        texture(RawOitShaders.DEPTH_RANGE_UNIT, bounds);
        draw(cull.get(), target);

        var inputs = new DepthBinOit.Inputs(culled, framebuffer.coefficientsView(0),
                framebuffer.coefficientsView(1));
        attach(target, bins0, bins1);
        clear(0, CLEAR_COLOR);
        clear(1, CLEAR_COLOR);
        depthBinStage(target, OitMode.GENERATE_COEFFICIENTS, false, inputs, () -> attach(target, bins0, bins1),
                producer);
        attach(target, accumulate);
        clear(0, CLEAR_COLOR);
        depthBinStage(target, OitMode.EVALUATE, false, inputs, () -> attach(target, accumulate), producer);
        if (emission) depthBinStage(target, OitMode.EVALUATE, true, inputs, () -> attach(target, accumulate), producer);

        attach(target, id(target.color()));
        fullscreen(target);
        // Vanilla's composite writes the nearest bound's depth unconditionally.
        GlStateOps._enableDepthTest();
        GlStateOps._depthMask(true);
        GlStateOps._depthFunc(GL11C.GL_ALWAYS);
        GlStateOps._enableBlend(0);
        GlStateOps._blendEquationSeparate(GL14C.GL_FUNC_ADD, GL14C.GL_FUNC_ADD);
        GlStateOps._blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ONE,
                GL11C.GL_ONE_MINUS_SRC_ALPHA);
        bindDepthBinReads(OitMode.EVALUATE, inputs);
        texture(RawOitShaders.ACCUMULATE_UNIT, framebuffer.accumulateView());
        draw(composite.get(), target);
    }

    private void depthBinStage(RawOitTarget target, OitMode stage, boolean emission,
                               DepthBinOit.@Nullable Inputs inputs, Runnable attachments,
                               Consumer<RawOitPass> producer) {
        var window = new RawOitPass(target, stage, null, emission, opaqueDepth, () -> {
            attachments.run();
            bindDepthBin(target, stage, inputs);
        });
        window.bind();
        producer.accept(window);
        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    private void bindDepthBin(RawOitTarget target, OitMode stage, DepthBinOit.@Nullable Inputs inputs) {
        producerState(target, stage, true, false);
        if (inputs != null) bindDepthBinReads(stage, inputs);
    }

    private static void bindDepthBinReads(OitMode stage, DepthBinOit.Inputs inputs) {
        texture(RawOitShaders.DEPTH_RANGE_UNIT, inputs.depthBounds());
        if (stage != OitMode.EVALUATE) return;
        texture(RawOitShaders.COEFFICIENT_UNIT, inputs.bins0());
        texture(RawOitShaders.COEFFICIENT_UNIT + 1, inputs.bins1());
    }

    private void fullscreen(RawOitTarget target) {
        GlStateManager._glBindVertexArray(vertexArray);
        GlStateManager._viewport(0, 0, target.width(), target.height());
        GlStateOps._disableCull();
        GlStateOps._disableScissorTest();
        stencil(target);
        GlStateOps._colorMask(0, 15);
    }

    private static void draw(GlProgram program, RawOitTarget target) {
        program.bind();
        RawOitShaders.bind(program, target);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    private static AsyncGlProgram cullProgram() {
        var fragment = stage();
        RawOitShaders.appendView(fragment);
        fragment.appendComponent(new RawSource("raw OIT depth-bounds cull", """
                uniform sampler2D DepthBoundsSampler;
                layout(location=0) out vec4 bounds;
                void main() {
                    bounds = texelFetch(DepthBoundsSampler, ivec2(gl_FragCoord.xy), 0);
                    float opaque = _flw_rawDeviceDepth(bounds.a);
                    bounds.g = min(bounds.g, _flw_rawLinearDepth(opaque));
                    gl_FragDepth = opaque;
                }
                """));
        return program("depth_bounds_cull", fragment);
    }

    private static AsyncGlProgram depthBinCompositeProgram() {
        var fragment = stage();
        fragment.define("_FLW_EVALUATE");
        fragment.define("_FLW_OIT_OUTPUTS_EXTERNAL");
        fragment.appendComponent(new RawSource("raw OIT composite outputs", "vec4 _flw_accumulate;"));
        RawOitShaders.append(fragment, "internal/oit_producer.glsl");
        RawOitShaders.appendView(fragment);
        fragment.appendComponent(new RawSource("raw OIT depth-bin composite", """
                uniform sampler2D AccumulateSampler;
                layout(location=0) out vec4 color;
                void main() {
                    vec4 accumulated = texelFetch(AccumulateSampler, ivec2(gl_FragCoord.xy), 0);
                    float transmittance = _flw_oitSampleTransmittance(100000.0, 1.0);
                    float coverage = 1.0 - (transmittance < 0.02 ? 0.0 : transmittance);
                    if (coverage < 0.00001 && dot(accumulated.rgb, vec3(1.0)) < 0.00001) discard;
                    float normalization = accumulated.a > 0.00001 ? coverage / accumulated.a : 1.0;
                    color = vec4(accumulated.rgb * normalization, coverage);
                    gl_FragDepth = _flw_rawDeviceDepth(_FLW_DEPTH_BOUNDS_FETCH().b);
                }
                """));
        return program("depth_bin_composite", fragment);
    }
    #endif

    private void captureOpaque(RawOitTarget target) {
        snapshotBuild.get().bind();
        GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + 16);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id(target.depth()));
        GL33C.glBindSampler(16, ((GlSampler) RenderSystem.getSamplerCache()
                                                         .getClampToEdge(FilterMode.NEAREST)).getId());
        GL42C.glBindImageTexture(0, opaqueDepth, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT);
        GL43C.glDispatchCompute((target.width() + 7) / 8, (target.height() + 7) / 8, 1);
        GL42C.glMemoryBarrier(GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    private void bindProducer(RawOitTarget target, @Nullable OitMode wavelet, @Nullable OitInsertMode mode,
                              boolean emission) {
        if (emission) attach(target, id(framebuffer.emissionView()));
        #if MC < 26.4
        else if (mode == null) attachWavelet(target, wavelet);
        #endif
        else attach(target, id(target.color()));
        // Inserts write storage only; wavelet and emission targets add.
        producerState(target, wavelet, mode == null || emission, emission);
        #if MC >= 26.4
        // 26.4: non-insert windows are depthBinPass's.
        insert.bindStorage(mode);
        #else
        if (mode != null) insert.bindStorage(mode);
        else bindWaveletReads(wavelet);
        #endif
    }

    private static void producerState(RawOitTarget target, @Nullable OitMode wavelet, boolean color,
                                      boolean emission) {
        GlStateManager._viewport(0, 0, target.width(), target.height());
        // Host setup uses raw setters; reinstall the producer contract through tracked entry points.
        GlStateManager.SCISSOR.mode.enabled = true;
        GlStateManager.DEPTH.mode.enabled = false;
        GlStateManager.DEPTH.func = -1;
        GlStateManager.DEPTH.mask = true;
        GlStateManager.CULL.enable.enabled = true;
        GlStateOps._disableScissorTest();
        GlStateOps._enableDepthTest();
        GlStateOps._depthFunc(target.reverseZ() ? GL11C.GL_GEQUAL : GL11C.GL_LEQUAL);
        GlStateOps._depthMask(false);
        GlStateOps._disableCull();
        stencil(target);
        int outputs = wavelet != OitMode.GENERATE_COEFFICIENTS || emission ? 1
                : #if MC >= 26.4 OitFramebuffer.BINS #else 4 #endif;
        for (int i = 0; i < outputs; i++) {
            GlStateOps.colorMask()[i] = -1;
            #if MC >= 26.3
            GlStateManager.BLEND_ENABLE[i] = !color;
            #else
            if (i == 0) GlStateManager.BLEND[0].mode.enabled = !color;
            #endif
            GlStateOps._colorMask(i, color ? 15 : 0);
            if (color) GlStateOps._enableBlend(i);
            else GlStateOps._disableBlend(i);
        }
        #if MC >= 26.3
        var blend = GlStateManager.BLEND;
        #else
        var blend = GlStateManager.BLEND[0];
        #endif
        blend.srcRgb = -1;
        blend.modeRgb = -1;
        GlStateOps._blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE, GL11C.GL_ONE, GL11C.GL_ONE);
        int operation = wavelet == OitMode.DEPTH_RANGE ? GL14C.GL_MAX : GL14C.GL_FUNC_ADD;
        GlStateOps._blendEquationSeparate(operation, operation);
    }

    #if MC < 26.4
    private void bindWaveletReads(@Nullable OitMode mode) {
        if (mode == OitMode.DEPTH_RANGE) return;
        texture(RawOitShaders.DEPTH_RANGE_UNIT, framebuffer.depthBoundsView());
        texture(RawOitShaders.NOISE_UNIT,
                NoiseTextures.BLUE_NOISE. #if MC >= 26.4 textureView() #else getTextureView() #endif);
        GL33C.glBindSampler(RawOitShaders.NOISE_UNIT, ((GlSampler) RenderSystem.getSamplerCache()
                                                                               .getRepeat(FilterMode.LINEAR)).getId());
        if (mode == OitMode.EVALUATE || mode == null)
            for (int i = 0; i < 4; i++) texture(RawOitShaders.COEFFICIENT_UNIT + i, framebuffer.coefficientsView(i));
    }
    #endif

    private void resolve(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission) {
        #if MC >= 26.4
        // 26.4: only inserts resolve here; depth bins composite in depthBins.
        attach(target, id(target.color()), id(framebuffer.nearestDepthView()));
        clear(1, CLEAR_NEAREST_DEPTH);
        insert.bindStorage(mode);
        #else
        if (mode == null) {
            attach(target, id(target.color()));
            bindWaveletReads(null);
            texture(RawOitShaders.ACCUMULATE_UNIT, framebuffer.accumulateView());
        } else {
            attach(target, id(target.color()), id(framebuffer.nearestDepthView()));
            clear(1, CLEAR_NEAREST_DEPTH);
            insert.bindStorage(mode);
        }
        #endif
        if (emission) texture(RawOitShaders.EMISSION_UNIT, framebuffer.emissionView());
        GlStateManager._glBindVertexArray(vertexArray);
        GlStateManager._viewport(0, 0, target.width(), target.height());
        GlStateOps._disableDepthTest();
        GlStateOps._depthMask(false);
        GlStateOps._disableCull();
        GlStateOps._disableScissorTest();
        stencil(target);
        GlStateOps._enableBlend(0);
        GlStateOps._colorMask(0, 15);
        if (mode != null) {
            #if MC >= 26.3
            GlStateOps._disableBlend(1);
            #else
            // 26.2: _disableBlend(index) disables every draw buffer; this MRT must leave color blending enabled.
            GL30C.glDisablei(GL11C.GL_BLEND, 1);
            #endif
            GlStateOps._colorMask(1, 15);
        }
        GlStateOps._blendEquationSeparate(GL14C.GL_FUNC_ADD, GL14C.GL_FUNC_ADD);
        // The wavelet composite writes straight colour; its emission variant and every resolve, premultiplied.
        GlStateOps._blendFuncSeparate(mode == null && !emission ? GL11C.GL_SRC_ALPHA : GL11C.GL_ONE,
                GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        GlProgram program = mode == null ? (emission ? compositeEmission : composite).get()
                : (emission ? emissionResolves : resolves).get(mode).get();
        program.bind();
        RawOitShaders.samplers(program);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        if (mode == null && emission) {
            GlStateOps._blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE, GL11C.GL_ONE, GL11C.GL_ONE);
            program = emissionComposite.get();
            program.bind();
            RawOitShaders.samplers(program);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        }

        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
        attach(target, id(target.color()));
        GlStateOps._disableBlend(0);
        GlStateOps._colorMask(0, 0);
        GlStateOps._enableDepthTest();
        GlStateOps._depthMask(true);
        GlStateOps._depthFunc(target.reverseZ() ? GL11C.GL_GEQUAL : GL11C.GL_LEQUAL);
        program = depthWrite.get();
        program.bind();
        RawOitShaders.bind(program, target);
        GL20C.glUniform1i(program.getUniformLocation("_flw_rawInsert"), mode != null ? 1 : 0);
        program.setMat4("_flw_rawProjection", target.projection());
        texture(RawOitShaders.ACCUMULATE_UNIT,
                mode == null ? framebuffer.accumulateView() : framebuffer.nearestDepthView());
        if (mode == null) texture(RawOitShaders.DEPTH_RANGE_UNIT, framebuffer.depthBoundsView());
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
    }

    private static void stencil(RawOitTarget target) {
        if (target.stencil() < 0) GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        else {
            GL11C.glEnable(GL11C.GL_STENCIL_TEST);
            GL11C.glStencilFunc(GL11C.GL_EQUAL, target.stencil(), 0xff);
            GL11C.glStencilOp(GL11C.GL_KEEP, GL11C.GL_KEEP, GL11C.GL_KEEP);
        }
    }

    #if MC < 26.4
    private void attachWavelet(RawOitTarget target, OitMode mode) {
        switch (mode) {
            case DEPTH_RANGE -> attach(target, id(framebuffer.depthBoundsView()));
            case GENERATE_COEFFICIENTS -> attach(target, FOUR_TARGETS, id(framebuffer.coefficientsView(0)),
                    id(framebuffer.coefficientsView(1)), id(framebuffer.coefficientsView(2)),
                    id(framebuffer.coefficientsView(3)));
            case EVALUATE -> attach(target, id(framebuffer.accumulateView()));
            default -> throw new IllegalArgumentException("Not a producer pass: " + mode);
        }
    }
    #endif

    private void attach(RawOitTarget target, int color) {
        attach(target, ONE_TARGET, color, 0, 0, 0);
    }

    private void attach(RawOitTarget target, int color0, int color1) {
        attach(target, TWO_TARGETS, color0, color1, 0, 0);
    }

    private void attach(RawOitTarget target, int[] buffers, int color0, int color1, int color2, int color3) {
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_DEPTH_ATTACHMENT, 0, 0);
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_STENCIL_ATTACHMENT, 0, 0);
        GL45C.glNamedFramebufferTexture(framebufferId,
                target.stencil() < 0 ? GL30C.GL_DEPTH_ATTACHMENT : GL30C.GL_DEPTH_STENCIL_ATTACHMENT,
                id(target.depth()), 0);
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_COLOR_ATTACHMENT0, color0, 0);
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_COLOR_ATTACHMENT1, color1, 0);
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_COLOR_ATTACHMENT2, color2, 0);
        GL45C.glNamedFramebufferTexture(framebufferId, GL30C.GL_COLOR_ATTACHMENT3, color3, 0);
        GL45C.glNamedFramebufferDrawBuffers(framebufferId, buffers);
        // Native host setup binds raw GL framebuffers between producer callbacks.
        GlStateOps.writeFbo(-1);
        GlStateOps._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, framebufferId);
    }

    private void clear(int attachment, float[] color) {
        GlStateOps._disableScissorTest();
        GlStateOps._colorMask(attachment, 15);
        GL45C.glClearNamedFramebufferfv(framebufferId, GL11C.GL_COLOR, attachment, color);
    }

    private static int id(GpuTextureView texture) {
        return ((GlTextureView) texture).glId();
    }

    private static void texture(int unit, GpuTextureView texture) {
        texture(unit, texture, ((GlSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)).getId());
    }

    #if MC < 26.3
    static void bindLayer(int index, GpuTextureView color, GpuTextureView depth, int sampler) {
        int unit = RawOitShaders.LAYER_UNIT + 2 * index;
        texture(unit, color, sampler);
        texture(unit + 1, depth, sampler);
    }
    #endif

    private static void texture(int unit, GpuTextureView texture, int sampler) {
        GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id(texture));
        GL33C.glBindSampler(unit, sampler);
    }

    private static Compilation stage() {
        var compilation = new Compilation();
        compilation.version(GlslVersion.V430);
        return compilation;
    }

    private static AsyncGlProgram program(String label, Compilation fragment) {
        var vertex = stage();
        RawOitShaders.append(vertex, "internal/fullscreen.vert");
        return AsyncGlProgram.graphics("raw_oit/" + label, vertex, fragment, _ -> {
        });
    }

    private static AsyncGlProgram depthProgram() {
        var fragment = stage();
        fragment.appendComponent(new RawSource("raw OIT depth", """
                uniform sampler2D _flw_accumulate;
                uniform sampler2D _flw_depthRange;
                uniform bool _flw_rawInsert;
                uniform bool _flw_rawReverseZ;
                uniform bool _flw_rawZeroToOne;
                uniform mat4 _flw_rawProjection;
                layout(location=0) out vec4 color;
                void main() {
                    ivec2 at = ivec2(gl_FragCoord.xy);
                    float depth;
                    if (_flw_rawInsert) {
                        depth = texelFetch(_flw_accumulate, at, 0).r;
                        if (depth < 0.0) discard;
                        depth = _flw_rawReverseZ ? depth : 1.0 - depth;
                    } else {
                        if (texelFetch(_flw_accumulate, at, 0).a < 1e-5) discard;
                        float nearViewZ = texelFetch(_flw_depthRange, at, 0).r - 1e-5;
                        vec4 clip = _flw_rawProjection * vec4(0.0, 0.0, nearViewZ, 1.0);
                        depth = clip.z / clip.w;
                        if (!_flw_rawZeroToOne) depth = depth * 0.5 + 0.5;
                    }
                    gl_FragDepth = depth;
                    color = vec4(0.0);
                }
                """));
        return program("depth", fragment);
    }

    private void closePrograms() {
        if (composite != null) composite.close();
        if (compositeEmission != null) {
            compositeEmission.close();
            emissionComposite.close();
        }
        if (depthWrite != null) depthWrite.close();
        #if MC >= 26.4
        if (cull != null) cull.close();
        cull = null;
        #endif
        if (snapshotBuild != null) snapshotBuild.close();
        snapshotBuild = null;
        resolves.values().forEach(AsyncGlProgram::close);
        resolves.clear();
        emissionResolves.values().forEach(AsyncGlProgram::close);
        emissionResolves.clear();
        composite = compositeEmission = emissionComposite = depthWrite = null;
    }

    @Override
    public void close() {
        closePrograms();
        sources = null;
        if (ownsStorage) insert.delete();
        deleteScratch();
    }

    /**
     * Frees this view's storage and keeps its programs; the next frame allocates it again.
     */
    public void release() {
        if (ownsStorage) insert.release();
        deleteScratch();
    }

    private void deleteScratch() {
        if (framebufferId != 0) {
            GL30C.glDeleteFramebuffers(framebufferId);
            GL30C.glDeleteVertexArrays(vertexArray);
            framebufferId = vertexArray = 0;
        }
        if (opaqueDepth != 0) {
            GL11C.glDeleteTextures(opaqueDepth);
            FlwMemoryTracker._freeGpuMemory((long) snapshotWidth * snapshotHeight * 4);
            opaqueDepth = 0;
            snapshotWidth = snapshotHeight = 0;
        }
    }
}
