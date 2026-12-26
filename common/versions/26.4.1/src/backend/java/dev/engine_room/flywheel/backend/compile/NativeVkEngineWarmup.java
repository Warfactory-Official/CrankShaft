package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import net.minecraft.client.renderer.oit.OitStage;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Cold preparation of actual engine producer PSOs for the depth-bin subpasses, the insert depth-bounds
 * pass and the insert chain's emission pass. Insert producers draw in engine-owned dynamic rendering, whose pipelines need no variant.
 */
public final class NativeVkEngineWarmup {
    private NativeVkEngineWarmup() {
    }

    /**
     * One registry snapshot per loading/configuration operation; no draw path consumes this object.
     */
    static Snapshot snapshot() {
        RenderSystem.assertOnRenderThread();
        return new Snapshot();
    }

    // Mesh terrain needs no native preparation: its producers are built for their vanilla OIT subpass, and ShaderWarmup
    // warms its opaque variants.
    static final class Snapshot {
        private final VkPrograms programs = VkPrograms.get();
        private final List<Material> materials = ShaderWarmup.nativeWarmMaterials();
        private final List<InstanceType<?>> types = ShaderWarmupRegistry.types();
        private final LightSmoothness smoothness = BackendConfig.INSTANCE.lightSmoothness();
        private final boolean mesh =
                Backends.VK_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(BackendManager.currentBackend()));
        private final boolean sodium = NativeVkEngineWarmup.class.getClassLoader()
                                                                 .getResource(
                                                                         "net/caffeinemc/mods/sodium/client/SodiumClientMod.class") != null;

        void warmDepthBins() {
            for (OitStage stage : OitMode.NATIVE_STAGES) {
                OitMode mode = DepthBinOit.mode(stage);
                VkGraphicsPipeline.Subpass subpass = VkContext.subpass(DepthBinOit.subpass(stage));
                instances(subpass, mode, null, false);
                if (mode == OitMode.EVALUATE) instances(subpass, mode, null, true);
                terrain(subpass, mode);
            }
        }

        void warmInsert(OitInsertMode insert, RenderPassLayout.Subpass emission) {
            instances(VkContext.subpass(emission), OitMode.EVALUATE, insert, true);
            // Engine terrain joins the depth-bounds preparation.
            var bounds = VkContext.subpass(DepthBinOit.INSERT_BOUNDS.subpass(0));
            if (mesh && programs.usesGpuTranslucentTerrain()) programs.meshTerrain().warmInsertBounds(bounds);
            else terrain(bounds, OitMode.DEPTH_RANGE);
        }

        private void instances(VkGraphicsPipeline.Subpass subpass, OitMode mode, @Nullable OitInsertMode insert,
                               boolean additive) {
            for (Material material : materials) {
                if (!OitTransparency.orderIndependent(material) || OitTransparency.additive(material) != additive) {
                    continue;
                }
                for (int embedding = 0; embedding < 2; embedding++) {
                    boolean embedded = embedding != 0;
                    if (mesh) {
                        for (InstanceType<?> type : types) {
                            var selection = insert == null
                                    ? programs.meshVisual().oitPipeline(type, material, embedded, mode,
                                    programs.depthFormat(), true)
                                    : programs.meshVisual().mlabPipeline(type, material, embedded, insert,
                                    programs.depthFormat());
                            selection.pipeline().subpassHandle(subpass);
                        }
                    } else {
                        var selection = insert == null
                                ? programs.uber().oitProducerPipeline(material, embedded, smoothness, mode, true)
                                : programs.uber().mlabProducerPipeline(insert, material, embedded, smoothness);
                        selection.pipeline().subpassHandle(subpass);
                    }
                }
            }
        }

        private void terrain(VkGraphicsPipeline.Subpass subpass, OitMode mode) {
            if (!sodium || mesh && programs.usesGpuTranslucentTerrain()) return;
            boolean classic = !programs.usesGpuTranslucentTerrain();
            for (var pipeline : programs.terrain().translucentVariants(classic, mode, null, true)) {
                pipeline.subpassHandle(subpass);
            }
        }
    }
}
