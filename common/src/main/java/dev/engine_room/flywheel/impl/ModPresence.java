package dev.engine_room.flywheel.impl;

/**
 * The loader's mod list as mixin plugins read it, before any game class loads.
 */
public interface ModPresence {
    boolean isLoaded(String modId);
}
