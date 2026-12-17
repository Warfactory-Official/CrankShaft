package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Vanilla's shader includes, read before shaderc runs. shaderc resolves includes through a native upcall, where
 * resource I/O is unsafe (NeoForge's folder mod contents crash the JVM there), so include callbacks only look up what
 * {@link #load} read. Cached until {@link #reset}; any thread.
 */
public final class NativeIncludes {
    private static volatile @Nullable Loaded loaded;

    private NativeIncludes() {
    }

    /**
     * Reads every include on first use. Call outside shaderc, before a compilation whose callbacks use {@link #include}.
     */
    public static void load() {
        loaded();
    }

    /**
     * Every include's source text, by include id.
     */
    public static Map<Identifier, String> sources() {
        return loaded().sources;
    }

    /**
     * {@code id}'s include for a shaderc callback after {@link #load}: a lookup only; {@code null} if absent.
     */
    public static ShaderSource.@Nullable CachedIncludeSource include(Identifier id) {
        return loaded.includes.get(id);
    }

    /**
     * Resource invalidation, after every compilation resolving includes has completed. Render thread.
     */
    public static synchronized void reset() {
        if (loaded == null) return;
        loaded.includes.values().forEach(ShaderSource.CachedIncludeSource::close);
        loaded = null;
    }

    private static Loaded loaded() {
        var current = loaded;
        if (current != null) return current;
        synchronized (NativeIncludes.class) {
            if (loaded == null) loaded = read();
            return loaded;
        }
    }

    private static Loaded read() {
        Map<Identifier, String> sources = new HashMap<>();
        var resources = Minecraft.getInstance().getResourceManager();
        ShaderManager.SHADER_INCLUDE_CONVERTER.listMatchingResources(resources).forEach((location, resource) -> {
            try (var stream = resource.open()) {
                sources.put(ShaderManager.SHADER_INCLUDE_CONVERTER.fileToId(location).withSuffix(".glsl"),
                        new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException failure) {
                throw new UncheckedIOException("Could not read shader include " + location, failure);
            }
        });
        Map<Identifier, ShaderSource.CachedIncludeSource> includes = new HashMap<>();
        sources.forEach((id, source) -> includes.put(id, ShaderSource.CachedIncludeSource.create(id, source)));
        return new Loaded(Map.copyOf(sources), Map.copyOf(includes));
    }

    private record Loaded(Map<Identifier, String> sources, Map<Identifier, ShaderSource.CachedIncludeSource> includes) {
    }
}
