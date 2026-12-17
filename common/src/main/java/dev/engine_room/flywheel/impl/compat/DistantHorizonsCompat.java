package dev.engine_room.flywheel.impl.compat;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthRange;
import com.seibel.distanthorizons.api.enums.config.EDhApiRenderingEngine;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiRendererMode;
import com.seibel.distanthorizons.api.interfaces.config.IDhApiConfig;
import com.seibel.distanthorizons.api.interfaces.config.client.IDhApiGraphicsConfig;
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataCache;
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataRepo;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiBlazeTextureWrapper;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiRenderProxy;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiWorldProxy;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiAfterColorDepthTextureCreatedEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiAfterRenderEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeApplyShaderRenderEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiCancelableEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiTextureCreatedParam;
import com.seibel.distanthorizons.api.objects.DhApiResult;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeVanillaFadeRenderer;
import com.seibel.distanthorizons.core.config.eventHandlers.RenderBlockCacheCsvHandler;
import dev.engine_room.flywheel.api.lod.LodSurface;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
#endif
import dev.engine_room.flywheel.impl.far.FarHost;
import dev.engine_room.flywheel.backend.engine.far.FarDepth;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.gl.GlForeignTexture;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class DistantHorizonsCompat {
    public static final boolean ACTIVE = CompatMod.DISTANT_HORIZONS.isLoaded;
    private static volatile @Nullable Boolean appliedIgnore;
    private static Runnable opaque = () -> {
    };
    private static @Nullable Supplier<GpuTextureView> apiDepth;
    // Unset beside an Iris API without a DH water host. Its signature names DH API types: no default lambda here.
    private static @Nullable ShaderpackWater shaderpackWater;
    private static @Nullable Runnable opaqueSeam;

    private DistantHorizonsCompat() {
    }

    public static void init() {
        if (ACTIVE) {
            #if MC >= 26.3
            ShaderWarmup.registerNativeResources(LodCompat::warmGpuResources);
            #endif
            DhStaticVisuals.registerNative(new DhStaticDrawProvider(), new VkDhStaticDrawProvider());
            Internals.bind();
        }
    }

    public static int distance() {
        return ACTIVE ? Internals.distance() : 0;
    }

    /**
     * DH's terrain material category for a retained block surface, including registered DH material overrides.
     */
    public static int material(BlockState state) {
        return ACTIVE ? Internals.material(state) : 0;
    }

    /**
     * DH's cached render-ignore set excludes containers while far visuals draw them under the current renderer.
     * Called by DH's cache build on any thread; the answer applied is remembered for {@link #syncStaticContainers}.
     */
    public static boolean ignoreStaticContainers() {
        boolean ignore = wantsStaticContainersIgnored();
        appliedIgnore = ignore;
        return ignore;
    }

    private static boolean wantsStaticContainersIgnored() {
        return ACTIVE && BackendManagerImpl.isBackendOn()
                && FarVisuals.drawsUnderRenderer(ShadersModHelper.isShaderPackInUse());
    }

    /**
     * Rebuilds DH's render data when its cached render-ignore set no longer matches
     * {@link #ignoreStaticContainers}: backend ON/OFF, shaderpack and pipeline changes. Render thread, once per frame
     * and after backend selection.
     */
    public static void syncStaticContainers() {
        if (!ACTIVE) return;
        Boolean applied = appliedIgnore;
        if (applied != null && applied != wantsStaticContainersIgnored()) {
            // DH's rebuild after the reset records the answer it applies.
            appliedIgnore = null;
            Internals.refreshStaticContainers();
        }
    }

    /**
     * Registers the shaderpack draw that follows the retained renderer's opaque-depth cull, on the render thread.
     */
    public static void registerOpaque(Runnable draw) {
        opaque = draw;
    }

    /**
     * Registers the shaderpack host of DH's transparent terrain pass, on the render thread.
     */
    public static void registerShaderpackWater(ShaderpackWater water) {
        shaderpackWater = water;
    }

    /**
     * Under a shaderpack, hands DH's transparent terrain pass to the registered {@link ShaderpackWater}. Render
     * thread, in place of that pass.
     */
    public static boolean replayShaderpackWater(DhApiRenderParam params, Runnable nativeWater) {
        return shaderpackWater != null && shaderpackWater.replay(params, nativeWater);
    }

    /**
     * Replays DH's transparent terrain pass under a shaderpack.
     */
    public interface ShaderpackWater {
        /**
         * {@code nativeWater} draws DH's transparent terrain pass; {@code false} leaves that pass to DH.
         */
        boolean replay(DhApiRenderParam params, Runnable nativeWater);
    }

    /**
     * Registers the LoD terrain depth of an API render definition, which owns DH's terrain textures (Iris 1.12), on
     * the render thread. Read on the render thread while that definition renders.
     */
    public static void registerApiDepth(Supplier<GpuTextureView> depth) {
        apiDepth = depth;
    }

    /**
     * DH begins its last opaque terrain pass; {@code closed} runs once from {@link #opaqueClosed}. Render thread.
     */
    public static void beginOpaque(Runnable closed) {
        opaqueSeam = closed;
    }

    /**
     * The opaque terrain of the pass begun by {@link #beginOpaque} is complete: called after DH's terrain renderer
     * returns, and earlier by an API render definition before it copies that depth for its shaderpack (Iris 1.12's
     * {@code dhDepthTex1}). Runs the pending seam, if any. Render thread.
     */
    public static void opaqueClosed() {
        Runnable seam = opaqueSeam;
        if (seam != null) {
            opaqueSeam = null;
            seam.run();
        }
    }

    /**
     * DH's opaque terrain is complete; retained surfaces, generic objects and water have not drawn.
     */
    public static void afterOpaque(DhApiRenderParam param) {
        if (!GuestTerrainGate.renderingShadow()) Internals.afterOpaque(param);
    }

    /**
     * DH's current opaque colour/depth attachments and view, borrowed by direct static geometry.
     */
    public static FarHost farHost(DhApiRenderParam param) {
        return Internals.farHost(param);
    }

    static void destroyGpuResources() {
        if (ACTIVE) {
            DhStaticVisuals.destroyGpuResources();
            Internals.destroyGpuResources();
        }
    }

    static void releaseFadeMaskView() {
        if (DistantHorizonsFade.lent()) Internals.releaseFadeMaskView();
    }

    public static CompletableFuture<LodSurface> surface(ClientLevel level, Heightmap.Types type, int minX, int minZ,
                                                        int size) {
        return Internals.surface(level, type.isOpaque(), minX, minZ, size);
    }

    private static final class Internals {
        private static final int SECTION = 64;
        // Compat with DH 3.4.1: reads run on the calling thread (DhApiTerrainDataRepoMixin), and the repository keeps a
        // connection per thread until the level closes => fixed threads.
        private static final ExecutorService READS = Executors.newFixedThreadPool(2,
                Thread.ofPlatform().daemon().name("CrankShaft LoD read ", 0).factory());

        private static @Nullable DhApiRenderParam applied;
        // DH's OPEN_GL engine owns these texture names.
        private static final GlForeignTexture GL_COLOR = new GlForeignTexture("Distant Horizons colour");
        private static final GlForeignTexture GL_DEPTH = new GlForeignTexture("Distant Horizons depth");
        // The size of DH's colour and depth textures, as it last (re)created them.
        private static int textureWidth;
        private static int textureHeight;

        static void refreshStaticContainers() {
            RenderBlockCacheCsvHandler.INSTANCE.onConfigTimeout();
        }

        static void destroyGpuResources() {
            GL_COLOR.close();
            GL_DEPTH.close();
        }

        // Compat with DH 3.4.1: its fade wrapper keeps a view and sampler of the mask it was last handed, with no
        // shutdown release; a render definition override (a shaderpack's) stops the fade, leaving the view on a mask
        // replaced since.
        static void releaseFadeMaskView() {
            var wrapper = BlazeVanillaFadeRenderer.INSTANCE.mcDepthTextureWrapper;
            wrapper.getTextureView().close();
            wrapper.getTextureSampler().close();
        }

        static void bind() {
            DhApi.events.bind(DhApiAfterColorDepthTextureCreatedEvent.class,
                    new DhApiAfterColorDepthTextureCreatedEvent() {
                        @Override
                        public void onResize(DhApiEventParam<DhApiTextureCreatedParam> event) {
                            textureWidth = event.value.newWidth;
                            textureHeight = event.value.newHeight;
                        }
                    });
            DhApi.events.bind(DhApiBeforeApplyShaderRenderEvent.class, new DhApiBeforeApplyShaderRenderEvent() {
                @Override
                public void beforeRender(DhApiCancelableEventParam<DhApiRenderParam> event) {
                    applied = event.isEventCanceled() ? null : event.value;
                }
            });
            DhApi.events.bind(DhApiAfterRenderEvent.class, new DhApiAfterRenderEvent() {
                @Override
                public void afterRender(DhApiEventParam<Void> _) {
                    DhApiRenderParam param = applied;
                    applied = null;
                    if (param != null && !ShadersModHelper.isShaderPackInUse()) {
                        write(param);
                    }
                }
            });
        }

        static int distance() {
            IDhApiConfig configs = DhApi.Delayed.configs;
            if (configs == null) {
                return 0;
            }
            IDhApiGraphicsConfig graphics = configs.graphics();
            return graphics.renderingEnabled().getValue()
                    && graphics.renderingMode().getValue() == EDhApiRendererMode.DEFAULT
                    ? graphics.chunkRenderDistance().getValue() * 16 : 0;
        }

        static int material(BlockState state) {
            var level = levelWrapper(DhApi.Delayed.worldProxy, Minecraft.getInstance().level);
            return DhApi.Delayed.wrapperFactory.getBlockStateWrapper(new Object[]{state}, level).getMaterialId();
        }

        static CompletableFuture<LodSurface> surface(ClientLevel level, Predicate<BlockState> opaque, int minX,
                                                     int minZ, int size) {
            IDhApiWorldProxy world = DhApi.Delayed.worldProxy;
            IDhApiTerrainDataRepo repo = DhApi.Delayed.terrainRepo;
            IDhApiLevelWrapper wrapper = world != null && repo != null && world.worldLoaded()
                    ? levelWrapper(world, level) : null;
            if (wrapper == null) {
                return CompletableFuture.completedFuture(new LodSurface(minX, minZ, size, null));
            }
            return CompletableFuture.supplyAsync(() -> new LodSurface(minX, minZ, size,
                    tops(repo, wrapper, opaque, minX, minZ, size)), READS);
        }

        private static @Nullable IDhApiLevelWrapper levelWrapper(IDhApiWorldProxy world, ClientLevel level) {
            String dimension = level.dimension().identifier().toString();
            IDhApiLevelWrapper named = null;
            for (IDhApiLevelWrapper wrapper : world.getAllLoadedLevelWrappers()) {
                if (wrapper.getWrappedMcObject() == level) {
                    return wrapper;
                }
                if (named == null && wrapper.getDimensionName().equals(dimension)) {
                    named = wrapper;
                }
            }
            return named;
        }

        private static int[] tops(IDhApiTerrainDataRepo repo, IDhApiLevelWrapper wrapper, Predicate<BlockState> opaque,
                                  int minX, int minZ, int size) {
            int[] tops = new int[size * size];
            Arrays.fill(tops, LodSurface.UNKNOWN);
            try (IDhApiTerrainDataCache cache = repo.createSoftCache()) {
                for (int sz = Math.floorDiv(minZ, SECTION); sz <= Math.floorDiv(minZ + size - 1, SECTION); sz++) {
                    for (int sx = Math.floorDiv(minX, SECTION); sx <= Math.floorDiv(minX + size - 1, SECTION); sx++) {
                        section(repo, wrapper, cache, opaque, tops, minX, minZ, size, sx, sz);
                    }
                }
            }
            return tops;
        }

        private static void section(IDhApiTerrainDataRepo repo, IDhApiLevelWrapper wrapper,
                                    IDhApiTerrainDataCache cache,
                                    Predicate<BlockState> opaque, int[] tops, int minX, int minZ, int size, int sx,
                                    int sz) {
            int x0 = Math.max(minX, sx * SECTION), x1 = Math.min(minX + size, (sx + 1) * SECTION);
            int z0 = Math.max(minZ, sz * SECTION), z1 = Math.min(minZ + size, (sz + 1) * SECTION);
            for (int z = z0; z < z1; z++) {
                for (int x = x0; x < x1; x++) {
                    DhApiResult<DhApiTerrainDataPoint[]> column = repo.getColumnDataAtBlockPos(wrapper, x, z, cache);
                    if (!column.success) {
                        return;
                    }
                    for (DhApiTerrainDataPoint point : column.payload) {
                        BlockState state = (BlockState) point.blockStateWrapper.getWrappedMcObject();
                        if (state != null && opaque.test(state)) {
                            tops[(z - minZ) * size + x - minX] = point.topYBlockPos;
                            break;
                        }
                    }
                }
            }
        }

        private static void write(DhApiRenderParam param) {
            IDhApiRenderProxy proxy = DhApi.Delayed.renderProxy;
            Matrix4f mcViewProjection = DistantHorizonsFade.joml(param.mcProjectionMatrix)
                                                           .mul(DistantHorizonsFade.joml(param.mcModelViewMatrix));
            LodDepthPass.draw(depthView(proxy), DistantHorizonsFade.joml(param.dhInverseMvmProjectionMatrix),
                    mcViewProjection,
                    proxy.getDepthDirection().farDepth, proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE);
        }

        private static void afterOpaque(DhApiRenderParam param) {
            var manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
            var far = manager == null ? null : manager.farVisuals();
            if (far == null || !FarVisuals.available()) return;
            IDhApiRenderProxy proxy = DhApi.Delayed.renderProxy;
            var engine = proxy.getRenderingEngine();
            GpuTextureView terrainDepth;
            if (engine == EDhApiRenderingEngine.BLAZE_3D || engine == EDhApiRenderingEngine.OPEN_GL) {
                terrainDepth = depthView(proxy);
            } else {
                // Compat with DH 3.4.1: an API render definition owns the terrain textures; without a registered
                // host, far visuals cannot draw under it.
                if (apiDepth == null) {
                    if (far.prepared()) {
                        throw new IllegalStateException(
                                "Far visuals prepared under an unhosted DH API render definition");
                    }
                    return;
                }
                terrainDepth = apiDepth.get();
            }
            RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            Matrix4f terrainProjection = DistantHorizonsFade.joml(param.dhProjectionMatrix)
                                                            .mul(DistantHorizonsFade.joml(param.dhModelViewMatrix))
                                                            .mul(DistantHorizonsFade.joml(param.mcModelViewMatrix)
                                                                                    .invert());
            far.afterOpaque(new FarDepth(terrainDepth, null,
                    main.width, main.height, terrainProjection, DistantHorizonsFade.joml(param.mcProjectionMatrix),
                    proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE,
                    proxy.getDepthDirection().farDepth < 0.5f,
                    RenderSystem.getDevice().getDeviceInfo().isZZeroToOne(), true,
                    (float) FrameUniforms.renderExtent(main.width) / main.width,
                    (float) FrameUniforms.renderExtent(main.height) / main.height));
            if (ShadersModHelper.isShaderPackInUse()) {
                opaque.run();
            } else {
                drawFarVisuals(param);
            }
        }

        private static void drawFarVisuals(DhApiRenderParam param) {
            VisualizationManagerImpl manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
            FarVisuals far = manager == null ? null : manager.farVisuals();
            if (far == null || far.size() == 0) {
                return;
            }
            var host = farHost(param);
            if (DhApi.Delayed.renderProxy.getRenderingEngine() == EDhApiRenderingEngine.OPEN_GL) {
                far.drawForeignGl(host);
            } else {
                far.draw(host);
            }
        }

        private static FarHost farHost(DhApiRenderParam param) {
            IDhApiRenderProxy proxy = DhApi.Delayed.renderProxy;
            RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            GpuTextureView colour;
            GpuTextureView depth;
            var engine = proxy.getRenderingEngine();
            if (engine == EDhApiRenderingEngine.BLAZE_3D) {
                colour = view(proxy.getDhColorTextureBlazeWrapper());
                depth = depthView(proxy);
            } else if (engine == EDhApiRenderingEngine.OPEN_GL) {
                colour = GL_COLOR.view(payload(proxy.getDhColorTextureGlId()), textureWidth, textureHeight);
                depth = depthView(proxy);
            } else {
                // An API render definition's shaderpack writes its own colour targets.
                colour = null;
                depth = Objects.requireNonNull(apiDepth, "DH API render definition without a registered host").get();
            }
            Matrix4f viewToHostClip = DistantHorizonsFade.joml(param.dhProjectionMatrix)
                                                         .mul(DistantHorizonsFade.joml(param.dhModelViewMatrix))
                                                         .mul(DistantHorizonsFade.joml(param.mcModelViewMatrix)
                                                                                 .invert());
            return new FarHost(colour, depth, main.width, main.height, viewToHostClip,
                    proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE,
                    proxy.getDepthDirection().farDepth < 0.5f, -1);
        }

        private static GpuTextureView depthView(IDhApiRenderProxy proxy) {
            if (proxy.getRenderingEngine() == EDhApiRenderingEngine.BLAZE_3D) {
                return view(proxy.getDhDepthTextureBlazeWrapper());
            }
            return GL_DEPTH.view(payload(proxy.getDhDepthTextureGlId()), textureWidth, textureHeight);
        }

        private static GpuTextureView view(DhApiResult<IDhApiBlazeTextureWrapper> wrapper) {
            return (GpuTextureView) ((Object[]) payload(wrapper).getWrappedMcObject())[1];
        }

        private static <T> T payload(DhApiResult<T> result) {
            if (!result.success) {
                throw new IllegalStateException(result.message);
            }
            return result.payload;
        }
    }
}
