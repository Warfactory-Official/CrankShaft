package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.BackendConfig;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Pipelines or programs built by loading and configuration warm-ups, keyed by everything their source and state
 * depend on. Draws only look them up: a miss is a warm-up gap, built at the draw in
 * {@link ShaderCompilationMode#ON_DEMAND} mode alone.
 */
public final class WarmupCache<K, V> {
    private final Map<K, V> values = new HashMap<>();
    private final Function<? super K, ? extends V> factory;

    public WarmupCache(Function<? super K, ? extends V> factory) {
        this.factory = factory;
    }

    /**
     * Warm-up; builds the variant when absent. A failed build leaves no entry.
     */
    public synchronized V warm(K key) {
        V value = values.get(key);
        if (value == null) {
            value = factory.apply(key);
            values.put(key, value);
        }
        return value;
    }

    /**
     * Draw-time lookup.
     */
    public synchronized V get(K key) {
        V value = values.get(key);
        if (value != null) return value;
        if (BackendConfig.INSTANCE.shaderCompilation() != ShaderCompilationMode.ON_DEMAND) {
            throw new IllegalStateException("No warm-up built " + key);
        }
        return warm(key);
    }

    public synchronized void delete(Consumer<? super V> deleter) {
        values.values().forEach(deleter);
        values.clear();
    }
}
