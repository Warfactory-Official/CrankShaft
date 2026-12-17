package dev.engine_room.vanillin;

import com.electronwill.nightconfig.core.Config;
import dev.engine_room.flywheel.impl.NeoForgeConfigWriter;
import dev.engine_room.vanillin.config.*;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforgespi.language.IModInfo;

import java.util.*;

public class NeoForgeVanillinConfig implements VanillinConfig {
    public static final NeoForgeVanillinConfig INSTANCE = new NeoForgeVanillinConfig(VanillaVisuals.CONFIGURATOR);

    private final Configurator configurator;
    private final ModConfigSpec clientSpec;
    private NeoForgeConfigWriter writer;

    private final ModConfigSpec.BooleanValue enabled;
    private final ConfigSection blockEntities;
    private final ConfigSection entities;

    private NeoForgeVanillinConfig(Configurator configurator) {
        this.configurator = configurator;
        var builder = new ModConfigSpec.Builder();

        enabled = builder.comment(
                                 "Master switch for Vanillate's instanced visuals. Nothing is visualized until this is true.")
                         .define("enabled", true);

        // Seems like we need to register all field ahead of time so this constructor must run after VanillaVisuals#init
        var blockEntities = setup(builder, configurator.blockEntities.values(), "block_entities");
        var entities = setup(builder, configurator.entities.values(), "entities");
        clientSpec = builder.build();

        var modOverrides = modOverrides();

        this.blockEntities = new ConfigSection(blockEntities, modOverrides.blockEntities());
        this.entities = new ConfigSection(entities, modOverrides.entities());
    }

    private static ModOverrides modOverrides() {
        var blockEntities = new ArrayList<VisualOverride>();
        var entities = new ArrayList<VisualOverride>();

        ModList.get()
               .forEachModFile(file -> {
                   var info = file.getModFileInfo();
                   for (IModInfo mod : info.getMods()) {
                       var modId = mod.getModId();
                       var modProperties = mod.getModProperties()
                                              .get("vanillin:overrides");

                       if (modProperties == null) {
                           continue;
                       }

                       // There's no well-defined API for custom properties like in fabric.
                       // It just returns an object, but internally it's represented with nightconfig.
                       if (modProperties instanceof Config config) {
                           readSection(blockEntities, modId, config, "block_entities", "block entity");
                           readSection(entities, modId, config, "entities", "entity");
                       } else {
                           Vanillin.CONFIG_LOGGER.warn(
                                   "Mod '{}' attempted to override options with an invalid value, ignoring", modId);
                       }
                   }
               });

        return new ModOverrides(blockEntities, entities);
    }

    private static void readSection(List<VisualOverride> dst, String modId, Config config, String section,
                                    String singular) {
        if (!config.contains(section)) {
            return;
        }

        var sectionObject = config.getRaw(section);

        if (sectionObject instanceof Config sectionConfig) {
            for (var entry : sectionConfig.entrySet()) {
                var key = entry.getKey();
                var value = entry.getValue();

                if (value instanceof String valueString) {
                    var parsed = VisualOverrideValue.parse(valueString);

                    if (parsed != null) {
                        dst.add(new VisualOverride(key, modId, parsed));
                    } else {
                        Vanillin.CONFIG_LOGGER.warn(
                                "Mod '{}' attempted to override {} '{}' with an invalid value '{}', ignoring", modId,
                                singular, key, valueString);
                    }
                } else {
                    Vanillin.CONFIG_LOGGER.warn(
                            "Mod '{}' attempted to override {} '{}' with an invalid value, ignoring", modId, singular,
                            key);
                }
            }
        } else {
            Vanillin.CONFIG_LOGGER.warn("Mod '{}' attempted to override {} with an invalid value, ignoring", modId,
                    section);
        }
    }

    private static Map<String, ModConfigSpec.EnumValue<VisualConfigValue>> setup(ModConfigSpec.Builder builder,
                                                                                 Collection<? extends Configurator.ConfiguredVisual> configuredVisuals,
                                                                                 String push) {
        var out = new HashMap<String, ModConfigSpec.EnumValue<VisualConfigValue>>();
        builder.push(push);

        for (var configured : configuredVisuals) {
            var name = configured.configKey();
            var config = builder.defineEnum(name, VisualConfigValue.DEFAULT);
            out.put(name, config);
        }

        builder.pop();

        return out;
    }

    @Override
    public boolean enabled() {
        return enabled.get();
    }

    @Override
    public void setEnabled(boolean value) {
        writer.set(() -> enabled.set(value));
    }

    @Override
    public boolean configurable(boolean blockEntity, String key) {
        return (blockEntity ? blockEntities : entities).config().containsKey(key);
    }

    @Override
    public VisualConfigValue visual(boolean blockEntity, String key) {
        return (blockEntity ? blockEntities : entities).config().get(key).get();
    }

    @Override
    public void setVisual(boolean blockEntity, String key, VisualConfigValue value) {
        var entry = (blockEntity ? blockEntities : entities).config().get(key);
        writer.set(() -> entry.set(value));
    }

    @Override
    public void saveAndApply() {
        writer.save();
        apply();
    }

    public void apply() {
        boolean masterEnabled = enabled.get();

        if (!masterEnabled) {
            Vanillin.CONFIG_LOGGER.info(
                    "Vanillate is disabled. Set enabled = true in 'config/{}-client.toml' to enable it.",
                    Vanillin.MOD_ID);
        }

        blockEntities.apply(configurator.blockEntities.values(), masterEnabled);
        entities.apply(configurator.entities.values(), masterEnabled);
    }

    public void registerSpecs(ModContainer context) {
        // 26.2: register against the injected ModContainer directly (mirrors NeoForgeFlwConfig), not the removed
        // ModLoadingContext.get().getActiveContainer() path.
        writer = NeoForgeConfigWriter.register(context, ModConfig.Type.CLIENT, clientSpec);
    }

    private record ConfigSection(Map<String, ModConfigSpec.EnumValue<VisualConfigValue>> config,
                                 Map<String, List<VisualOverride>> overrides) {
        void apply(Collection<? extends Configurator.ConfiguredVisual> values, boolean masterEnabled) {
            for (var configured : values) {
                var key = configured.configKey();
                var value = config.get(key);
                if (value == null) {
                    continue;
                }

                if (masterEnabled) {
                    configured.set(value.get(), overrides.get(key));
                } else {
                    configured.set(VisualConfigValue.DISABLE, null);
                }
            }
        }
    }
}
