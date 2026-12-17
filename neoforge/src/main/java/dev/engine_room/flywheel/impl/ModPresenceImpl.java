package dev.engine_room.flywheel.impl;

import net.neoforged.fml.loading.FMLLoader;

public final class ModPresenceImpl implements ModPresence {
    @Override
    public boolean isLoaded(String modId) {
        return FMLLoader.getCurrent().getLoadingModList().getModFileById(modId) != null;
    }
}
