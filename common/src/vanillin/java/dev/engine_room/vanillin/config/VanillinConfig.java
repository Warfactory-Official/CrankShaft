package dev.engine_room.vanillin.config;

#if FABRIC
import dev.engine_room.vanillin.FabricVanillinConfig;
#else
import dev.engine_room.vanillin.NeoForgeVanillinConfig;
#endif

/**
 * Client-thread editing of the loader's saved visual preferences; flush once after a batch of changes.
 */
public interface VanillinConfig {
    /**
     * After {@code VanillaVisuals.init()}: NeoForge's config spec reads the registered visuals.
     */
    static VanillinConfig get() {
        return #if FABRIC FabricVanillinConfig.INSTANCE #else NeoForgeVanillinConfig.INSTANCE #endif;
    }

    boolean enabled();

    void setEnabled(boolean value);

    boolean configurable(boolean blockEntity, String key);

    VisualConfigValue visual(boolean blockEntity, String key);

    void setVisual(boolean blockEntity, String key, VisualConfigValue value);

    void saveAndApply();
}
