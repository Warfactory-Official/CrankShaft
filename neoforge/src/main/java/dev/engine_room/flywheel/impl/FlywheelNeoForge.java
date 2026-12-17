package dev.engine_room.flywheel.impl;

import dev.engine_room.flywheel.api.Flywheel;
import dev.engine_room.flywheel.backend.compile.FlwProgramsReloader;
import dev.engine_room.flywheel.impl.event.RenderContextImpl;
import dev.engine_room.flywheel.impl.test.OitDemoRegistration;
import dev.engine_room.flywheel.impl.test.OitDemoVisual;
import dev.engine_room.flywheel.impl.visualization.VisualizationEventHandler;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.lib.model.baked.PartialModelEventHandler;
import dev.engine_room.flywheel.lib.visualization.SimpleBlockEntityVisualizer;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
#if MC >= 26.4
import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.components.debug.DebugGroup;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
#else
import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
#endif
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.gui.components.debug.DebugScreenProfile;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
#if MC < 26.4
import net.minecraft.commands.synchronization.ArgumentTypeInfos;
#endif
import net.minecraft.resources.Identifier;
#if MC >= 26.4
import net.minecraft.resources.ResourceKey;
#endif
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.event.AddClientReloadListenersEvent;
#if MC >= 26.4
import net.neoforged.neoforge.client.event.AppendDebugScreenProfilesEvent;
#else
import net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent;
#endif
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
#if MC >= 26.4
import net.neoforged.neoforge.registries.RegisterEvent;
#endif
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;

@Mod(value = Flywheel.MOD_ID, dist = Dist.CLIENT)
public final class FlywheelNeoForge {
    public FlywheelNeoForge(IEventBus modEventBus, ModContainer modContainer) {
        #if MC >= 26.3 && MC < 26.4
        FlwImplXplatImpl.registerNativeVulkanFactories();
        #endif
        NeoForgeFlwConfig.INSTANCE.registerSpecs(modContainer);
        modEventBus.addListener((ModConfigEvent.Loading _) -> NeoForgeFlwConfig.INSTANCE.syncOitToRuntime());
        // FML dispatches Reloading under the config lock its file watcher holds from reading to publishing the file; a
        // warm-up inside the dispatch delays the watcher's reload of an earlier save onto the caller's next set().
        modEventBus.addListener((ModConfigEvent.Reloading _) ->
                Minecraft.getInstance().schedule(NeoForgeFlwConfig.INSTANCE::syncOitToRuntime));
        FlwImpl.init();

        if (!FMLEnvironment.isProduction()) {
            OitDemoRegistration.register(modEventBus);
            modEventBus.addListener((FMLClientSetupEvent _) ->
                    SimpleBlockEntityVisualizer
                            .builder(OitDemoRegistration.OIT_DEMO_BE.get())
                            .factory(OitDemoVisual::new)
                            .apply());
        }

        IEventBus gameEventBus = NeoForge.EVENT_BUS;

        gameEventBus.addListener(FlwCommands::registerClientCommands);
        #if MC >= 26.4
        // 26.4: client-only argument types have no registry entry; debug entries are a client registry.
        ResourceKey<DebugScreenEntry> debugId = ResourceKey.create(ClientRegistries.DEBUG_SCREEN_ENTRY,
                Identifier.fromNamespaceAndPath(Flywheel.ID, "debug_info"));
        DebugGroup debugGroup = DebugGroup.Builder.titleless().build();
        DebugScreenEntry debugEntry = (displayer, _, _, _) -> {
            List<String> lines = new ArrayList<>();
            FlwDebugInfo.addDebugInfo(Minecraft.getInstance(), lines);
            displayer.addToGroup(debugGroup, lines);
        };
        modEventBus.addListener((RegisterEvent e) -> e.register(ClientRegistries.DEBUG_SCREEN_ENTRY,
                debugId.identifier(), () -> debugEntry));
        modEventBus.addListener((AppendDebugScreenProfilesEvent e) ->
                e.includeInProfile(debugId, DebugScreenProfile.DEFAULT, DebugScreenEntryStatus.IN_OVERLAY));
        #else
        modEventBus.addListener((FMLClientSetupEvent e) -> e.enqueueWork(() -> {
            ArgumentTypeInfos.registerByClass(BackendArgument.class, BackendArgument.INFO);
            ArgumentTypeInfos.registerByClass(DebugModeArgument.class, DebugModeArgument.INFO);
            ArgumentTypeInfos.registerByClass(LightSmoothnessArgument.class, LightSmoothnessArgument.INFO);
        }));
        modEventBus.addListener((RegisterDebugEntriesEvent e) -> {
            Identifier debugId = Identifier.fromNamespaceAndPath(Flywheel.ID, "debug_info");
            e.register(debugId, (displayer, _, _, _) -> {
                List<String> lines = new ArrayList<>();
                FlwDebugInfo.addDebugInfo(Minecraft.getInstance(), lines);
                displayer.addToGroup(debugId, lines);
            });
            e.includeInProfile(debugId, DebugScreenProfile.DEFAULT, DebugScreenEntryStatus.IN_OVERLAY);
            DebugScreenEntryList debugEntries = Minecraft.getInstance().debugEntries;
            if (debugEntries != null && debugEntries.isUsingProfile(DebugScreenProfile.DEFAULT)) {
                debugEntries.loadProfile(DebugScreenProfile.DEFAULT);
            }
        });
        #endif

        modEventBus.addListener(PartialModelEventHandler::onRegisterStandalone);
        modEventBus.addListener(PartialModelEventHandler::onBakingCompleted);

        modEventBus.addListener((AddClientReloadListenersEvent e) ->
                e.addListener(FlwProgramsReloader.ID, FlwProgramsReloader.INSTANCE));

        gameEventBus.addListener((LevelTickEvent.Post e) -> {
            // Make sure we don't tick on the server somehow.
            if (e.getLevel().isClientSide()) {
                VisualizationEventHandler.onClientTick(Minecraft.getInstance(), e.getLevel());
            }
        });
        gameEventBus.addListener((EntityJoinLevelEvent e) ->
                VisualizationEventHandler.onEntityJoinLevel(e.getLevel(), e.getEntity()));
        gameEventBus.addListener((EntityLeaveLevelEvent e) ->
                VisualizationEventHandler.onEntityLeaveLevel(e.getLevel(), e.getEntity()));
        gameEventBus.addListener((LevelEvent.Unload e) -> {
            if (e.getLevel() instanceof Level level && level.isClientSide()) {
                VisualizationEventHandler.onLevelUnload(level);
            }
        });

        // 26.3: LevelRendererSolidPassMixin -> LevelRenderPassScope.afterSolid.
        #if MC < 26.3
        gameEventBus.addListener((RenderLevelStageEvent.AfterOpaqueFeatures e) -> {
            Minecraft mc = Minecraft.getInstance();
            VisualizationManagerImpl manager = VisualizationManagerImpl.get(mc.level);
            if (manager == null) {
                return;
            }
            RenderContextImpl ctx = buildContext(e.getLevelRenderer(), e.getModelViewMatrix());
            if (ctx == null) {
                return;
            }
            manager.renderDispatcher().afterEntities(ctx);
            manager.renderDispatcher().beforeCrumbling(ctx,
                    (Long2ObjectOpenHashMap<SortedSet<BlockDestructionProgress>>) mc.level.destructionProgress());
        });
        #endif
    }

    @Nullable
    private static RenderContextImpl buildContext(LevelRenderer renderer, Matrix4fc modelViewMatrix) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!(minecraft.level instanceof ClientLevel level)) {
            return null;
        }
        return RenderContextImpl.captureCurrent(renderer, level, modelViewMatrix);
    }
}
