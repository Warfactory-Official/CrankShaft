package dev.engine_room.vanillin;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.config.ModConfigEvent;

@Mod(value = Vanillin.MOD_ID, dist = Dist.CLIENT)
public class VanillinNeoForgeClient {
    public VanillinNeoForgeClient(IEventBus modEventBus, ModContainer modContainer) {
        // VanillaVisuals.init() registers every STABLE visualizer into the Configurator; the config's apply()
        // (driven by ModConfigEvent.Loading below, fired when the spec loads at startup) flushes the enabled ones into
        // the engine's VisualizerRegistry. NeoForgeVanillinConfig.INSTANCE must be touched only AFTER init() so its
        // constructor sees the populated Configurator. 26.2: the @Mod ctor takes (IEventBus, ModContainer) and the
        // config registers against the ModContainer directly (mirrors NeoForgeFlwConfig), not ModLoadingContext.
        VanillaVisuals.init();
        NeoForgeVanillinConfig.INSTANCE.registerSpecs(modContainer);

        modEventBus.addListener((ModConfigEvent.Loading _) -> NeoForgeVanillinConfig.INSTANCE.apply());
        // FML dispatches Reloading under its config lock, from its file watcher's thread for file edits.
        modEventBus.addListener((ModConfigEvent.Reloading _) ->
                Minecraft.getInstance().schedule(NeoForgeVanillinConfig.INSTANCE::apply));
    }
}
