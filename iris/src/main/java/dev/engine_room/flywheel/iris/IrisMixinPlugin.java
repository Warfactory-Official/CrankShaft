package dev.engine_room.flywheel.iris;

import dev.engine_room.flywheel.impl.MixinMods;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Every mixin of this module integrates Iris, including those targeting game or engine classes.
 */
public final class IrisMixinPlugin implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return MixinMods.loaded("iris") && MixinMods.targetLoaded(targetClassName) && selects(mixinClassName);
    }

    private static boolean selects(String mixinClassName) {
        #if MC >= 26.4
        if (mixinClassName.endsWith(".ShadowForestScopeMixin")) return MixinMods.loaded("sodium");
        #endif
        if (mixinClassName.endsWith(".IrisLodFarMixin") || mixinClassName.endsWith(".FarDhMainMixin")
                || mixinClassName.endsWith(".FarDhOitMixin") || mixinClassName.endsWith(".FarDhCompatMixin")
                || mixinClassName.endsWith(".IrisDhProgramAccessor")
                || mixinClassName.endsWith(".DHCompatAccessor")
                || mixinClassName.endsWith(".NativeDhPassProjectionMixin")
                || mixinClassName.endsWith(".NativeDhGenericProjectionMixin")) {
            return MixinMods.loaded("distanthorizons");
        }
        return true;
    }

    @Override
    public void onLoad(String _) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> _, Set<String> _) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String _, ClassNode _, String _, IMixinInfo _) {
    }

    @Override
    public void postApply(String _, ClassNode _, String _, IMixinInfo _) {
    }
}
