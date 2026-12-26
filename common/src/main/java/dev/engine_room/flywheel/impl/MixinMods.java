package dev.engine_room.flywheel.impl;

#if FABRIC
import net.fabricmc.loader.api.FabricLoader;
#else
import net.neoforged.fml.loading.FMLLoader;
#endif
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * Mixin selection by optional mod for every mixin config plugin: a mixin targeting a class of a mod below is selected
 * only with that mod loaded; selected mixins are required by their configs. Called while mixin configs load.
 */
public final class MixinMods {
    // Mod ids by the package prefix of the classes mixins target.
    private static final Map<String, String> OWNERS = Map.of(
            "net.caffeinemc.mods.sodium.", "sodium",
            "net.irisshaders.", "iris",
            "com.seibel.distanthorizons.", "distanthorizons",
            "me.cortex.voxy.", "voxy",
            "me.cortex.nvidium.", "nvidium",
            "traben.entity_model_features.", "entity_model_features",
            "net.mehvahdjukaar.polytone.", "polytone",
            "dev.lambdaurora.lambdynlights.", "lambdynlights");

    private MixinMods() {
    }

    /**
     * Reads the loading mod list, so it also answers before any game class loads.
     */
    public static boolean loaded(String modId) {
        #if FABRIC
        return FabricLoader.getInstance().isModLoaded(modId);
        #else
        return FMLLoader.getCurrent().getLoadingModList().getModFileById(modId) != null;
        #endif
    }

    /**
     * Version and API probes among a loaded mod's variants; mod presence is {@link #loaded}.
     */
    public static boolean classPresent(String className) {
        return MixinMods.class.getClassLoader().getResource(className.replace('.', '/') + ".class") != null;
    }

    /**
     * Whether the optional mod owning {@code targetClassName}, if any, is loaded.
     */
    public static boolean targetLoaded(String targetClassName) {
        String owner = owner(targetClassName);
        return owner == null || loaded(owner);
    }

    private static @Nullable String owner(String className) {
        for (var entry : OWNERS.entrySet()) {
            if (className.startsWith(entry.getKey())) return entry.getValue();
        }
        return null;
    }
}
