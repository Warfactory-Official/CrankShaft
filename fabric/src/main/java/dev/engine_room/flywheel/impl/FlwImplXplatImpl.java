package dev.engine_room.flywheel.impl;

#if MC >= 26.3
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.engine_room.flywheel.impl.mixin.fabric.LevelRendererRenderContextAccessor;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
#endif
#if MC >= 26.3 && MC < 26.4
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.backend.compile.VkNativeFrontendCompiler;
import dev.engine_room.flywheel.backend.vk.VkContext;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
#endif
import dev.engine_room.flywheel.api.event.ReloadLevelRendererCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;

#if MC >= 26.3
import java.util.List;
#endif
#if MC >= 26.3 && MC < 26.4
import java.util.function.Supplier;
#endif

public class FlwImplXplatImpl implements FlwImplXplat {
    @Override
    public boolean isModLoaded(String modId) {
        return FabricLoader.getInstance().isModLoaded(modId);
    }

    @Override
    public void dispatchReloadLevelRendererEvent(ClientLevel level) {
        ReloadLevelRendererCallback.EVENT.invoker().onReloadLevelRenderer(level);
    }

    @Override
    public FlwConfig getConfig() {
        return FabricFlwConfig.INSTANCE;
    }

    @Override
    public boolean vanillaOwnsClouds() {
        return true;
    }

    @Override
    public boolean vanillaOwnsWeather() {
        return true;
    }

    #if MC >= 26.3
    #if MC < 26.4
    static void registerNativeVulkanFactories() {
        NativeOitWarmup.customCloudsSupported(false);
        VkNativeFrontendCompiler.registerBackendFactory(
                new VkNativeFrontendCompiler.BackendFactory() {
                    @Override
                    public VulkanRenderPipeline create(
                            VulkanDevice device, long _, long depth,
                            long withoutDepth, long layout, long descriptorSetLayout,
                            LongList modules,
                            List<BindGroupLayout.UniformDescription> uniforms) {
                        return new VulkanRenderPipeline(device, depth,
                                withoutDepth, layout, descriptorSetLayout, modules, uniforms);
                    }

                    @Override
                    public void configureStencil(DepthStencilState _,
                                                 VkPipelineDepthStencilStateCreateInfo _) {
                    }
                });
    }
    #endif

    @Override
    public boolean renderCustomWeatherOit(LevelRenderState _, OitStage _, RenderPass _) {
        return false;
    }
    #if MC < 26.4

    @Override
    public boolean renderCustomCloudsOit(LevelRenderState _, CloudStatus _, OitStage _,
                                        GpuTextureView _, OitRenderPassProvider.Parameters _) {
        return false;
    }
    #endif

    @Override
    #if MC >= 26.4
    public void dispatchNativeOitStage(LevelRenderer renderer, LevelRenderState _,
                                      List<SectionRenderDispatcher.RenderSection> _,
                                      OitStage stage, RenderPass pass) {
        // 26.4: Fabric wraps each stage's terrain and feature calls inside executeOit, which insert replaces. Draws
        // within one OIT stage are order-independent, so the terrain callbacks follow the replayed terrain.
        var context = ((LevelRendererRenderContextAccessor) renderer).flywheel$renderContext();
        context.setRenderPass(pass);
        context.setOitStage(stage);
        LevelRenderEvents.BEFORE_TRANSLUCENT_TERRAIN.invoker().beforeTranslucentTerrain(context);
        LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.invoker().afterTranslucentTerrain(context);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.invoker().afterTranslucentFeatures(context);
    }
    #else
    public void dispatchNativeOitStage(LevelRenderer _, LevelRenderState _,
                                      List<SectionRenderDispatcher.RenderSection> _,
                                      OitStage _, RenderPass _) {
    }
    #endif

    @Override
    #if MC >= 26.4
    public void dispatchNativeOitComplete(LevelRenderer _) {
    }
    #else
    public void dispatchNativeOitComplete(LevelRenderer renderer) {
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.invoker().afterTranslucentFeatures(
                ((LevelRendererRenderContextAccessor) renderer).flywheel$renderContext());
    }

    @Override
    public VulkanRenderPass createNativeOitVulkanPass(
            VkCommandBuffer commandBuffer, RenderPass.RenderArea area,
            int width, int height, boolean _, Supplier<String> label) {
        var encoder = VkContext.encoder();
        return new VulkanRenderPass(
                VkContext.device(), encoder, commandBuffer,
                encoder.checkpointStorage, area, width, height, true, label);
    }
    #endif
    #endif

}
