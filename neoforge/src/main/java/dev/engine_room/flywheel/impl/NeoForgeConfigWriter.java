package dev.engine_room.flywheel.impl;

import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ConfigTracker;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Lock;

/**
 * Writes a NeoForge mod config under the lock NeoForge's config file watcher holds from reading the file to installing
 * it: a {@link #set} cannot land between the two, and {@link #save} re-applies the values set since the last save, so a
 * reload installed between a set and its save cannot drop them. Registered at mod construction; any thread.
 */
public final class NeoForgeConfigWriter {
    // FML's package-private ModConfig.lock (FML 11-13, NeoForge 26.2-26.4): the per-mod lock its ConfigWatcher takes.
    private static final VarHandle MOD_CONFIG_LOCK = modConfigLock();

    private final ModConfigSpec spec;
    private final Lock lock;
    private final List<Runnable> unsaved = new ArrayList<>();

    private NeoForgeConfigWriter(ModConfigSpec spec, Lock lock) {
        this.spec = spec;
        this.lock = lock;
    }

    private static VarHandle modConfigLock() {
        try {
            return MethodHandles.privateLookupIn(ModConfig.class, MethodHandles.lookup())
                                .findVarHandle(ModConfig.class, "lock", Lock.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("NeoForge's ModConfig has no accessible 'Lock lock' field, which config "
                    + "writes take to exclude NeoForge's config file watcher", e);
        }
    }

    public static NeoForgeConfigWriter register(ModContainer container, ModConfig.Type type, ModConfigSpec spec) {
        var config = ConfigTracker.INSTANCE.registerConfig(type, spec, container);
        return new NeoForgeConfigWriter(spec, (Lock) MOD_CONFIG_LOCK.get(config));
    }

    /**
     * Runs {@code set}, which writes values of this config.
     */
    public void set(Runnable set) {
        lock.lock();
        try {
            set.run();
            unsaved.add(set);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Persists the values set since the last save, if any.
     */
    public void save() {
        lock.lock();
        try {
            if (unsaved.isEmpty()) return;
            unsaved.forEach(Runnable::run);
            unsaved.clear();
            spec.save();
        } finally {
            lock.unlock();
        }
    }
}
