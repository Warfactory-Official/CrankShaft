package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.Backends;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.SodiumClassLoadCheck;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.PassBuilder;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.OitPipelines;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.pipeline.RenderPipelines;

import java.util.ArrayList;
import java.util.List;

/**
 * Loading and configuration boundaries for native OIT compilation; no draw-time polling. 26.4: depth bins draw
 * vanilla's precompiled producers; insert adapts the accumulate producers and prepares vanilla's depth bounds.
 */
public final class NativeOitWarmup {
    private static final List<Runnable> DECLARATIONS = new ArrayList<>();
    private static volatile boolean initialized;
    private static volatile boolean ready;

    private NativeOitWarmup() {
    }

    /**
     * Foreign renderer class initialization; hooks re-register current declarations after resource reload.
     */
    public static void registerDeclarations(Runnable declarations) {
        DECLARATIONS.add(declarations);
    }

    /**
     * Platform client initialization; 26.4 custom clouds land in vanilla's cloud target, which every replay blits.
     */
    public static void customCloudsSupported(boolean _) {
    }

    public static boolean ready() {
        return ready;
    }

    public static void invalidate() {
        initialized = true;
        ready = false;
    }

    public static void loadingComplete() {
        ready = true;
        // A configuration reload or foreign declaration can arrive after the loading batch was collected.
        configurationChanged();
    }

    /**
     * Joins the existing loading batch after native declarations are available. Render thread only.
     */
    public static void declareSelected() {
        if (!enabled()) return;
        for (Runnable declarations : DECLARATIONS) declarations.run();
        if (BackendConfig.INSTANCE.shaderCompilation() == ShaderCompilationMode.ON_DEMAND) return;
        OitInsertMode insert = OitConfig.resolveInsertMode();
        if (VkContext.isVulkanHost()) {
            NativeVkWarmup.precompileSelected(insert);
            return;
        }
        if (insert == null) return;
        precompileInsertBounds(NativeOitPipelines.registeredPipelines());
        NativeOitPipelines.precompileSelected(insert, insertSubpass(true), emissionSubpass());
        if (SodiumClassLoadCheck.PRESENT) {
            // Engine terrain joins the depth-bounds preparation.
            OitPipelines.warmSodiumChunkProducers(OitMode.DEPTH_RANGE);
        }
    }

    /**
     * Vanilla's depth-bounds producers and cull for {@link DepthBinOit#INSERT_BOUNDS}; vanilla precompiles them only
     * for its own pass.
     */
    static void precompileInsertBounds(List<RenderPipeline> declarations) {
        var bounds = DepthBinOit.INSERT_BOUNDS.subpass(0);
        for (RenderPipeline pipeline : declarations) {
            if (NativeOitProducers.stage(pipeline.getShaderDefines()) == OitMode.DEPTH_RANGE) {
                RenderSystem.getCompiledPipeline(pipeline, bounds);
            }
        }
        var cull = DepthBinOit.INSERT_BOUNDS.subpass(1);
        RenderSystem.getCompiledPipeline(RenderPipelines.BLIT_DEPTH_BOUNDS, cull);
        RenderSystem.getCompiledPipeline(RenderPipelines.OIT_DEPTH_BOUNDS_CULL, cull);
    }

    /**
     * The insert chain's producer pass for native replays: GL keeps main color attached, Vulkan's is depth-only.
     */
    public static RenderPassLayout.Subpass insertSubpass(boolean color) {
        RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        GpuFormat depth = main.getDepthTextureView().texture().getFormat();
        return PassBuilder.layout(color ? List.of(main.getColorTextureView().texture().getFormat(), depth)
                : List.of(depth)).subpass(0);
    }

    /**
     * The Vulkan insert chain's resolve pass: main color, nearest depth and main depth.
     */
    static RenderPassLayout.Subpass resolveSubpass() {
        RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        return PassBuilder.layout(List.of(main.getColorTextureView().texture().getFormat(),
                OitFramebuffer.NEAREST_DEPTH_FORMAT, main.getDepthTextureView().texture().getFormat())).subpass(0);
    }

    /**
     * The insert chain's emission pass.
     */
    public static RenderPassLayout.Subpass emissionSubpass() {
        RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        return PassBuilder.layout(List.of(OitFramebuffer.ACCUMULATE_FORMAT,
                main.getDepthTextureView().texture().getFormat())).subpass(0);
    }

    /**
     * Keeps off-thread configuration publication and its compilation together before rendering resumes.
     */
    public static void configure(Runnable changes) {
        if (initialized && !RenderSystem.isOnRenderThread()) {
            Minecraft.getInstance().schedule(() -> configure(changes));
            return;
        }
        changes.run();
        configurationChanged();
    }

    public static void configurationChanged() {
        if (!ready) return;
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft.getInstance().schedule(NativeOitWarmup::configurationChanged);
            return;
        }
        if (enabled()) RenderPipelineCompiler.warm(NativeOitWarmup::declareSelected);
    }

    private static boolean enabled() {
        if (!BackendManager.isBackendOn()
                || ShadersModHelper.isShaderPackInUse()
                || !Minecraft.getInstance().options.improvedTransparency().get()) return false;
        return supports(BackendManager.currentBackend());
    }

    /**
     * Native Improved Transparency producer backend on the current host.
     */
    public static boolean supports(Backend backend) {
        return VkContext.isVulkanHost()
                ? backend == Backends.VK_INDIRECT
                || Backends.VK_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(backend))
                : backend == Backends.INSTANCING || backend == Backends.INDIRECT
                || Backends.GL_MESH_SHADER_ID.equals(Backend.REGISTRY.getIdOrThrow(backend));
    }
}
