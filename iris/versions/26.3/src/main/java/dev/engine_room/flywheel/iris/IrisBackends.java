package dev.engine_room.flywheel.iris;

import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.engine.far.FarMaterials;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.compat.CompatMod;
import dev.engine_room.flywheel.impl.compat.DhStaticVisuals;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.compile.FarDhOit;
import dev.engine_room.flywheel.iris.compile.FarDhProgram;
import dev.engine_room.flywheel.iris.compile.FarLayerDhProgram;
import dev.engine_room.flywheel.iris.compile.FarLayerIrisBridge;
import dev.engine_room.flywheel.iris.compile.FarStaticDhProgram;
import dev.engine_room.flywheel.iris.compile.GuestOit;
import dev.engine_room.flywheel.iris.engine.GuestEngine;
import dev.engine_room.flywheel.iris.engine.FarMaterialIds;
import dev.engine_room.flywheel.iris.engine.GuestWarmup;
import dev.engine_room.flywheel.lib.backend.SimpleBackend;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.shadows.ShadowRenderingState;

// Self-registers via static initializers; BackendManagerImpl.init() force-loads it by FQN. Iris classes stay behind
// the CompatMod gate: this class loads without Iris.
public final class IrisBackends {
    public static final Backend IRIS_INSTANCING = SimpleBackend.builder()
                                                               .engineFactory(level -> new GuestEngine(level, false))
                                                               .priority(490).supported(
                    () -> available() && !VkContext.isVulkanHost() && GlCompat.SUPPORTS_INSTANCING
                            && GlCompat.MAX_GLSL_VERSION.version >= 430
                            && (GlCompat.CAPABILITIES.OpenGL46 || GlCompat.CAPABILITIES.GL_ARB_shader_draw_parameters))
                                                               .register(ResourceUtil.rl("iris_instancing"));
    public static final Backend IRIS_INDIRECT = SimpleBackend.builder()
                                                             .engineFactory(level -> new GuestEngine(level, true))
                                                             .gpuDriven(GuestTerrainGate::enabled)
                                                             .priority(890).supported(
                    () -> available() && !VkContext.isVulkanHost() && GlCompat.SUPPORTS_INDIRECT)
                                                             .register(ResourceUtil.rl("iris_indirect"));
    public static final Backend IRIS_VK_INDIRECT = SimpleBackend.builder()
                                                                .engineFactory(level -> new GuestEngine(level, true))
                                                                .gpuDriven(GuestTerrainGate::enabled)
                                                                .priority(1890).supported(
                    () -> available() && VkContext.isVulkanHost() && VkCaps.GPU_INSTANCE_CULL
                            #if MC >= 26.4
                            // 26.4: guest programs push their engine storage blocks.
                            && VkCaps.PUSH_DESCRIPTOR_NEGOTIATED
                            #endif
                            )
                                                                .register(ResourceUtil.rl("iris_vk_indirect"));

    static {
        if (CompatMod.IRIS.isLoaded) {
            IrisHooks.install();
            OitConfig.registerShaderpackOit(IrisGate::supportsShaderpackOit, IrisGate::reload);
        }
    }

    private IrisBackends() {
    }

    // Separate class: Iris references resolve only once IRIS.isLoaded has gated the call.
    private static final class IrisHooks {
        static void install() {
            GuestTerrainGate.setShadowPass(ShadowRenderingState::areShadowsCurrentlyBeingRendered);
            GuestTerrainGate.setPackInUse(Iris::isPackInUseQuick);
            GuestTerrainGate.setShadowResolution(() -> ShadowRenderer.RESOLUTION);
            GuestWarmup.register();
            FarMaterials.register(FarMaterialIds::resolve);
            if (DistantHorizonsCompat.ACTIVE) DhHooks.install();
        }
    }

    // Separate class: Iris's DH integration resolves only beside DH.
    private static final class DhHooks {
        static void install() {
            FarVisuals.registerShaderpackBridge(FarDhProgram::hosts);
            DistantHorizonsCompat.registerOpaque(FarDhProgram::afterOpaque);
            DistantHorizonsCompat.registerApiDepth(FarDhProgram::lodDepth);
            DhStaticVisuals.registerShaderpack(new FarStaticDhProgram.Provider());
            FarVisuals.registerTranslucentBridge(FarLayerIrisBridge.INSTANCE);
            GuestOit.register(GuestOit.Slot.DH, FarDhOit.PRODUCER);
            GuestOit.register(GuestOit.Slot.DH, FarLayerDhProgram.PRODUCER);
            DistantHorizonsCompat.registerShaderpackWater(FarLayerIrisBridge.INSTANCE::replayWater);
            IrisApi.getInstance().registerShadowRenderCallback((modelView, projection, _, _, _, _) ->
                    FarLayerIrisBridge.INSTANCE.drawShadow(modelView, projection));
        }
    }

    private static boolean available() {
        return CompatMod.IRIS.isLoaded && FlwPrograms.SOURCES != null && Iris.isPackInUseQuick();
    }
}
