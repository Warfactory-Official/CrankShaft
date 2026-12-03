package dev.engine_room.flywheel.iris;

import dev.engine_room.flywheel.api.Flywheel;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.InstancingPrograms;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.compile.ShaderCompilationMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatchers;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainPipelines;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.gl.Driver;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.impl.compat.CompatMod;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.DhStaticVisuals;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.backend.engine.far.FarMaterials;
import dev.engine_room.flywheel.iris.engine.FarMaterialIds;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.compile.FarDhProgram;
import dev.engine_room.flywheel.iris.compile.FarLayerIrisBridge;
import dev.engine_room.flywheel.iris.compile.FarStaticDhProgram;
import dev.engine_room.flywheel.iris.compile.NativeDepth;
#if MC >= 26.3
import dev.engine_room.flywheel.impl.compat.VoxyStaticVisuals;
import dev.engine_room.flywheel.iris.compile.FarStaticVoxyProgram;
#endif
import dev.engine_room.flywheel.iris.engine.GuestEngine;
import dev.engine_room.flywheel.iris.engine.GuestIndirectDrawManager;
import dev.engine_room.flywheel.iris.engine.GuestInstancedDrawManager;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.lib.backend.SimpleBackend;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.resources.Identifier;

// Self-registers via static initializers; BackendManagerImpl.init() force-loads it by FQN. Iris classes stay behind
// the CompatMod gate: this class loads without Iris.
public final class IrisBackends {
    /**
     * Just below {@link Backends#INSTANCING}, which is unsupported while a pack is active: preferring
     * {@code flywheel:instancing} falls back here.
     */
    public static final Backend IRIS_INSTANCING = IrisRuntime.EXPERIMENTAL ? experimental(
            "iris_instancing") : SimpleBackend.builder()
                                              .engineFactory(level -> new GuestEngine(level,
                                                      new GuestInstancedDrawManager(
                                                              InstancingPrograms.get())))
                                              .priority(490)
                                              .supported(() -> CompatMod.IRIS.isLoaded
                                                      && !VkContext.isVulkanHost()
                                                      && GlCompat.SUPPORTS_INSTANCING
                                                      && InstancingPrograms.allLoaded()
                                                      && IrisGate.isPackInUse())
                                              .register(Identifier.fromNamespaceAndPath(Flywheel.ID,
                                                      "iris_instancing"));

    /**
     * Just below {@code flywheel:gl_mesh_shader} (900), which with {@link Backends#INDIRECT} is unsupported while a pack
     * is active: preferring either falls back here. GPU-driven only when the terrain guest is enabled, since that flag
     * is what the engine's terrain takeover gates on.
     */
    public static final Backend IRIS_INDIRECT = IrisRuntime.EXPERIMENTAL ? experimental(
            "iris_indirect") : SimpleBackend.builder()
                                            .gpuDriven(GuestTerrainGate::enabled)
                                            .engineFactory(level -> new GuestEngine(level,
                                                    new GuestIndirectDrawManager(
                                                            IndirectPrograms.get())))
                                            .priority(() -> GlCompat.DRIVER == Driver.INTEL ? 1 : 890)
                                            .supported(() -> CompatMod.IRIS.isLoaded
                                                    && !VkContext.isVulkanHost()
                                                    && GlCompat.SUPPORTS_INDIRECT
                                                    && IndirectPrograms.allLoaded()
                                                    && IrisGate.isPackInUse())
                                            .register(Identifier.fromNamespaceAndPath(Flywheel.ID,
                                                    "iris_indirect"));

    static {
        if (CompatMod.IRIS.isLoaded) {
            OitConfig.registerShaderpackOit(IrisGate::supportsShaderpackOit, IrisGate::reload);
        }

        // Iris re-enters Sodium's terrain draw for the shadow pass; the engine must leave that one alone.
        if (CompatMod.IRIS.isLoaded && !IrisRuntime.EXPERIMENTAL) {
            FarVisuals.registerShaderpackBridge();
            FarVisuals.registerTranslucentBridge(new FarLayerIrisBridge());
            FarMaterials.register(FarMaterialIds::resolve);
            if (DistantHorizonsCompat.ACTIVE) {
                DistantHorizonsCompat.registerOpaque(FarDhProgram::afterOpaque);
                DhStaticVisuals.registerShaderpack(new FarStaticDhProgram.Provider());
            }
            #if MC >= 26.3
            if (CompatMod.VOXY.isLoaded) VoxyStaticVisuals.registerPack(new FarStaticVoxyProgram.Provider());
            #endif
            ShaderWarmup.register(IrisWarmup::warm);
            ShaderWarmup.registerGuest(IrisWarmup::selected);
            GuestTerrainGate.setShadowPass(IrisShadow::active);
            GuestTerrainGate.setPackInUse(IrisGate::isPackInUse);
            GuestTerrainGate.setShadowResolution(IrisShadow::resolution);
            GuestTerrainGate.setShadowReversed(NativeDepth::active);
            FrameUniforms.setRenderScale(IrisGate::renderScale);
        }
    }

    private IrisBackends() {
    }

    /**
     * Guest terrain warm-up of a prepared Iris pipeline, after its guest tier's ({@link GuestPipelines#warmUp}), which
     * may reselect the backend; resource loading and guest backend selection run the same one. Render thread.
     */
    public static void warmGuestTerrain() {
        BackendManagerImpl.warmWithRecovery(IrisWarmup::engine);
    }

    private static Backend experimental(String id) {
        try {
            Class.forName("dev.engine_room.flywheel.iris.experimental.ExperimentalBackends");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Experimental Iris integration is missing", e);
        }
        return Backend.REGISTRY.getOrThrow(Identifier.fromNamespaceAndPath(Flywheel.ID, id));
    }

    // Separate class: this one must load without Iris, so the Iris reference resolves only once IRIS.isLoaded
    // has gated the call.
    private static final class IrisShadow {
        static boolean active() {
            return ShadowRenderingState.areShadowsCurrentlyBeingRendered();
        }

        static int resolution() {
            return ShadowRenderer.RESOLUTION;
        }
    }

    private static final class IrisWarmup {
        static void warm() {
            if (!IrisGate.isPackInUse()) return;
            GuestPipelines.warmCurrent();
            engine();
        }

        static void selected() {
            if (!IrisGate.isPackInUse()) return;
            GuestPipelines.warmSelected();
            engine();
        }

        static void engine() {
            culling();
            terrain();
        }

        // The indirect guests' instance cull programs: the main view's three and, with a shadow pass, the light
        // frustum's.
        static void culling() {
            if (!BackendManager.isBackendOn()
                    || BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) return;
            var backend = BackendManager.currentBackend();
            if (backend != IRIS_INDIRECT
                    && !Backends.IRIS_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(backend))) return;
            var programs = IndirectPrograms.get();
            programs.warmCulling();
            if (shadowTargets()) programs.warmShadowCulling();
        }

        static boolean shadowTargets() {
            return Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline
                    && ((IrisRenderingPipelineAccessor) pipeline).flywheel$shadowTargets().get() != null;
        }

        static void terrain() {
            if (!SodiumClassLoadCheck.PRESENT || !BackendManager.isBackendOn() || !GuestTerrainGate.enabled()
                    || BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) return;
            if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline)) return;
            GuestPipelines.warmTerrain(() -> {
                TerrainOverlayPipelines.warmGuest(GuestPipelines.oitActive(pipeline, false),
                        GuestPipelines.deferredOitActive(pipeline));
                // The shadow pass re-enters a GPU-driven guest's opaque terrain draw
                // (VisualizationManagerImpl.renderShadowTerrain).
                if (!BackendConfig.INSTANCE.terrainMode().ownsOpaque() || !BackendManagerImpl.isGpuDriven()
                        || !TerrainDispatchers.isSupported() || !shadowTargets()) return;
                RenderPipelineCompiler.warm(() -> RenderPipelineCompiler.feature(
                        ProgramAvailability.Feature.OPAQUE_TERRAIN, () -> {
                            TerrainPipelines.shadow(false);
                            TerrainPipelines.shadow(true);
                        }));
                GuestPipelines.program(TerrainPipelines.shadow(false));
                GuestPipelines.program(TerrainPipelines.shadow(true));
            });
        }
    }
}
