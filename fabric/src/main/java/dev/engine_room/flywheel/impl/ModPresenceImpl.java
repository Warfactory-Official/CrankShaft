package dev.engine_room.flywheel.impl;

import net.fabricmc.loader.api.FabricLoader;

public final class ModPresenceImpl implements ModPresence {
    @Override
    public boolean isLoaded(String modId) {
        return FabricLoader.getInstance().isModLoaded(modId);
    }
}
